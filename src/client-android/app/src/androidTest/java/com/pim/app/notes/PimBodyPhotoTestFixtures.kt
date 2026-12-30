package com.pim.app.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil.ImageLoader
import coil.request.ImageRequest
import com.pim.app.files.PimBodyPhotoCacheIdentity
import com.pim.app.files.PimBodyPhotoSource
import com.pim.app.ui.theme.PimMotionSettings
import com.pim.core.settings.ServerBindingSnapshot
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val nextTestPimBodyPhotoAccount = AtomicLong()

private val testPimBodyPhotoImageLoader by lazy {
    ImageLoader.Builder(ApplicationProvider.getApplicationContext<Context>()).build()
}

internal class TestPimBodyPhotoSource(
    private val remoteUrl: suspend (String, PimBodyPhotoCacheIdentity) -> String,
) : PimBodyPhotoSource {
    private val testAccountIdentity = "android-ui-test-${nextTestPimBodyPhotoAccount.incrementAndGet()}"
    private val sessionChanges = MutableStateFlow(0L)
    private val serverChanges = MutableStateFlow<ServerBindingSnapshot?>(null)

    override val imageLoader = testPimBodyPhotoImageLoader
    override val sessionIdentityChanges: StateFlow<Long> = sessionChanges
    override val serverBindingChanges: StateFlow<ServerBindingSnapshot?> = serverChanges

    fun changeSession() { sessionChanges.value += 1 }
    fun changeServer(snapshot: ServerBindingSnapshot) { serverChanges.value = snapshot }

    override fun cacheIdentity(
        contentIdentity: String,
        displayPurpose: String,
    ) = PimBodyPhotoCacheIdentity(
        environment = serverChanges.value?.identity ?: "https://pim-test.invalid",
        account = "$testAccountIdentity-${sessionChanges.value}",
        contentIdentity = contentIdentity,
        displayPurpose = displayPurpose,
    )

    override suspend fun resolveRemoteUrl(
        fileId: String,
        expectedIdentity: PimBodyPhotoCacheIdentity,
    ): String = remoteUrl(fileId, expectedIdentity)

    override fun request(
        context: Context,
        source: Any,
        identity: PimBodyPhotoCacheIdentity,
        motion: PimMotionSettings,
    ): ImageRequest = ImageRequest.Builder(context)
        .data(source)
        .memoryCacheKey(identity.cacheKey())
        .diskCacheKey(identity.cacheKey())
        .build()
}

internal fun testPimBodyPhotoSource(
    remoteUrl: suspend (String, PimBodyPhotoCacheIdentity) -> String = { _, _ ->
        error("Recording UI tests do not load remote body photos")
    },
): TestPimBodyPhotoSource = TestPimBodyPhotoSource(remoteUrl)
