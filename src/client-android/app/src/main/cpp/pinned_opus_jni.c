#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>

typedef struct OpusEncoder OpusEncoder;

typedef OpusEncoder *(*OpusEncoderCreate)(int32_t sample_rate, int channels, int application, int *error);
typedef int (*OpusEncoderControl)(OpusEncoder *encoder, int request, ...);
typedef int (*OpusEncode)(OpusEncoder *encoder, const int16_t *pcm, int frame_size, unsigned char *data,
                          int32_t max_data_bytes);
typedef void (*OpusEncoderDestroy)(OpusEncoder *encoder);
typedef const char *(*OpusGetVersionString)(void);

typedef struct {
    void *library;
    OpusEncoderCreate encoder_create;
    OpusEncoderControl encoder_control;
    OpusEncode encode;
    OpusEncoderDestroy encoder_destroy;
    OpusGetVersionString get_version_string;
} OpusApi;

typedef struct {
    OpusEncoder *encoder;
    OpusEncoderControl encoder_control;
    OpusEncode encode;
    OpusEncoderDestroy encoder_destroy;
} PinnedEncoder;

static OpusApi g_opus_api;
static pthread_mutex_t g_opus_api_lock = PTHREAD_MUTEX_INITIALIZER;

enum {
    OPUS_APPLICATION_AUDIO = 2049,
    OPUS_SET_BITRATE_REQUEST = 4002,
    OPUS_GET_LOOKAHEAD_REQUEST = 4027,
    OPUS_FRAME_SAMPLES = 320,
    OPUS_MAX_PACKET_BYTES = 4000,
};

static int throw_illegal_state(JNIEnv *env, const char *message) {
    jclass exception = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (exception != NULL) {
        (*env)->ThrowNew(env, exception, message);
    }
    return 0;
}

static int load_opus_api(JNIEnv *env) {
    pthread_mutex_lock(&g_opus_api_lock);
    if (g_opus_api.library != NULL) {
        pthread_mutex_unlock(&g_opus_api_lock);
        return 1;
    }

    void *library = dlopen("libopus.so", RTLD_NOW | RTLD_LOCAL);
    if (library == NULL) {
        pthread_mutex_unlock(&g_opus_api_lock);
        return throw_illegal_state(env, "Pinned libopus.so is not available");
    }

    g_opus_api.encoder_create = (OpusEncoderCreate)dlsym(library, "opus_encoder_create");
    g_opus_api.encoder_control = (OpusEncoderControl)dlsym(library, "opus_encoder_ctl");
    g_opus_api.encode = (OpusEncode)dlsym(library, "opus_encode");
    g_opus_api.encoder_destroy = (OpusEncoderDestroy)dlsym(library, "opus_encoder_destroy");
    g_opus_api.get_version_string = (OpusGetVersionString)dlsym(library, "opus_get_version_string");
    if (g_opus_api.encoder_create == NULL || g_opus_api.encoder_control == NULL || g_opus_api.encode == NULL ||
        g_opus_api.encoder_destroy == NULL || g_opus_api.get_version_string == NULL) {
        dlclose(library);
        pthread_mutex_unlock(&g_opus_api_lock);
        return throw_illegal_state(env, "Pinned libopus.so is missing required Opus symbols");
    }

    g_opus_api.library = library;
    pthread_mutex_unlock(&g_opus_api_lock);
    return 1;
}

static jlong native_create(JNIEnv *env, jclass type) {
    (void)type;
    if (!load_opus_api(env)) return 0;

    int error = 0;
    OpusEncoder *encoder = g_opus_api.encoder_create(16000, 1, OPUS_APPLICATION_AUDIO, &error);
    if (encoder == NULL || error != 0) {
        if (encoder != NULL) g_opus_api.encoder_destroy(encoder);
        throw_illegal_state(env, "Pinned libopus encoder creation failed");
        return 0;
    }

    if (g_opus_api.encoder_control(encoder, OPUS_SET_BITRATE_REQUEST, 24000) != 0) {
        g_opus_api.encoder_destroy(encoder);
        throw_illegal_state(env, "Pinned libopus rejected the fixed bitrate");
        return 0;
    }

    PinnedEncoder *handle = (PinnedEncoder *)calloc(1, sizeof(PinnedEncoder));
    if (handle == NULL) {
        g_opus_api.encoder_destroy(encoder);
        throw_illegal_state(env, "Pinned libopus encoder allocation failed");
        return 0;
    }
    handle->encoder = encoder;
    handle->encoder_control = g_opus_api.encoder_control;
    handle->encode = g_opus_api.encode;
    handle->encoder_destroy = g_opus_api.encoder_destroy;
    return (jlong)(intptr_t)handle;
}

static jint native_lookahead(JNIEnv *env, jclass type, jlong raw_handle) {
    (void)type;
    PinnedEncoder *handle = (PinnedEncoder *)(intptr_t)raw_handle;
    if (handle == NULL || handle->encoder == NULL) {
        throw_illegal_state(env, "Pinned libopus encoder handle is invalid");
        return 0;
    }
    int lookahead = 0;
    if (handle->encoder_control(handle->encoder, OPUS_GET_LOOKAHEAD_REQUEST, &lookahead) != 0 || lookahead <= 0) {
        throw_illegal_state(env, "Pinned libopus lookahead query failed");
        return 0;
    }
    return lookahead;
}

static jstring native_version(JNIEnv *env, jclass type) {
    (void)type;
    if (!load_opus_api(env)) return NULL;
    const char *version = g_opus_api.get_version_string();
    if (version == NULL) {
        throw_illegal_state(env, "Pinned libopus did not report a version");
        return NULL;
    }
    return (*env)->NewStringUTF(env, version);
}

static jbyteArray native_encode(JNIEnv *env, jclass type, jlong raw_handle, jshortArray raw_frame) {
    (void)type;
    PinnedEncoder *handle = (PinnedEncoder *)(intptr_t)raw_handle;
    if (handle == NULL || handle->encoder == NULL || raw_frame == NULL ||
        (*env)->GetArrayLength(env, raw_frame) != OPUS_FRAME_SAMPLES) {
        throw_illegal_state(env, "Pinned libopus requires one 20 ms mono PCM frame");
        return NULL;
    }

    jshort *pcm = (*env)->GetShortArrayElements(env, raw_frame, NULL);
    if (pcm == NULL) return NULL;
    unsigned char packet[OPUS_MAX_PACKET_BYTES];
    int packet_size = handle->encode(handle->encoder, (const int16_t *)pcm, OPUS_FRAME_SAMPLES, packet,
                                     OPUS_MAX_PACKET_BYTES);
    (*env)->ReleaseShortArrayElements(env, raw_frame, pcm, JNI_ABORT);
    if (packet_size <= 0 || packet_size > OPUS_MAX_PACKET_BYTES) {
        throw_illegal_state(env, "Pinned libopus packet encoding failed");
        return NULL;
    }

    jbyteArray result = (*env)->NewByteArray(env, packet_size);
    if (result == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, result, 0, packet_size, (const jbyte *)packet);
    return result;
}

static void native_destroy(JNIEnv *env, jclass type, jlong raw_handle) {
    (void)env;
    (void)type;
    PinnedEncoder *handle = (PinnedEncoder *)(intptr_t)raw_handle;
    if (handle == NULL) return;
    if (handle->encoder != NULL) handle->encoder_destroy(handle->encoder);
    free(handle);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;

    jclass native_class = (*env)->FindClass(env, "com/pim/app/recording/PinnedOpusNative");
    if (native_class == NULL) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"create", "()J", (void *)native_create},
        {"lookahead", "(J)I", (void *)native_lookahead},
        {"version", "()Ljava/lang/String;", (void *)native_version},
        {"encode", "(J[S)[B", (void *)native_encode},
        {"destroy", "(J)V", (void *)native_destroy},
    };
    if ((*env)->RegisterNatives(env, native_class, methods, sizeof(methods) / sizeof(methods[0])) != JNI_OK) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
