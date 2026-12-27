package com.pim.app.notes

import android.content.Context
import android.content.SharedPreferences
import com.pim.core.network.BoundUploadSession
import java.security.MessageDigest

internal enum class NoteWorkspaceSidebarMode {
    Notes,
    Materials,
}

internal data class NoteWorkspacePreference(
    val sidebarExpanded: Boolean = true,
    val sidebarWidthDp: Float = NoteWorkspaceLayoutPolicy.DEFAULT_WIDTH_DP,
    val sidebarMode: NoteWorkspaceSidebarMode = NoteWorkspaceSidebarMode.Notes,
    val lastNoteId: String? = null,
    val lastFolderId: String? = null,
)

internal object NoteWorkspaceLayoutPolicy {
    const val MIN_WIDTH_DP = 240f
    const val DEFAULT_WIDTH_DP = 300f
    const val MAX_WIDTH_DP = 480f
    const val MIN_EDITOR_WIDTH_DP = 520f

    fun effectiveWidth(preferredWidthDp: Float, availableWidthDp: Float): Float {
        val maximum = minOf(MAX_WIDTH_DP, availableWidthDp * 0.45f, availableWidthDp - MIN_EDITOR_WIDTH_DP)
        if (maximum < MIN_WIDTH_DP) return maximum.coerceAtLeast(0f)
        return preferredWidthDp.coerceIn(MIN_WIDTH_DP, maximum)
    }
}

internal class NoteWorkspacePreferenceStore(private val preferences: SharedPreferences) {
    fun load(binding: BoundUploadSession?, deviceId: String): NoteWorkspacePreference {
        val key = preferenceKey(binding, deviceId)
        val mode = runCatching { preferences.getString(key + SIDEBAR_MODE, null) }
            .getOrNull()
            ?.let { value -> NoteWorkspaceSidebarMode.entries.firstOrNull { it.name == value } }
            ?: NoteWorkspaceSidebarMode.Notes
        return NoteWorkspacePreference(
            sidebarExpanded = runCatching { preferences.getBoolean(key + SIDEBAR_EXPANDED, true) }
                .getOrDefault(true),
            sidebarWidthDp = runCatching { preferences.getFloat(key + SIDEBAR_WIDTH, Float.NaN) }
                .getOrDefault(Float.NaN)
                .takeIf { it.isFinite() && it in NoteWorkspaceLayoutPolicy.MIN_WIDTH_DP..NoteWorkspaceLayoutPolicy.MAX_WIDTH_DP }
                ?: NoteWorkspaceLayoutPolicy.DEFAULT_WIDTH_DP,
            sidebarMode = mode,
            lastNoteId = runCatching { preferences.getString(key + LAST_NOTE_ID, null) }
                .getOrNull()
                ?.takeIf(String::isNotBlank),
            lastFolderId = runCatching { preferences.getString(key + LAST_FOLDER_ID, null) }
                .getOrNull()
                ?.takeIf(String::isNotBlank),
        )
    }

    fun save(binding: BoundUploadSession?, deviceId: String, preference: NoteWorkspacePreference) {
        require(deviceId.isNotBlank())
        require(preference.sidebarWidthDp.isFinite())
        require(preference.sidebarWidthDp in NoteWorkspaceLayoutPolicy.MIN_WIDTH_DP..NoteWorkspaceLayoutPolicy.MAX_WIDTH_DP)
        val key = preferenceKey(binding, deviceId)
        preferences.edit()
            .putBoolean(key + SIDEBAR_EXPANDED, preference.sidebarExpanded)
            .putFloat(key + SIDEBAR_WIDTH, preference.sidebarWidthDp)
            .putString(key + SIDEBAR_MODE, preference.sidebarMode.name)
            .putString(key + LAST_NOTE_ID, preference.lastNoteId)
            .putString(key + LAST_FOLDER_ID, preference.lastFolderId)
            .apply()
    }

    private fun preferenceKey(binding: BoundUploadSession?, deviceId: String): String {
        require(deviceId.isNotBlank())
        val scope = listOf(
            binding?.serverIdentity.orEmpty(),
            binding?.ownerId.orEmpty(),
            deviceId,
        ).joinToString(separator = "\u0000")
        val digest = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8))
        val encoded = digest.joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
        return "$KEY_PREFIX$encoded"
    }

    companion object {
        const val PREFERENCES = "native_note_workspace_preferences"
        private const val KEY_PREFIX = "workspace_"
        private const val SIDEBAR_EXPANDED = "_sidebar_expanded"
        private const val SIDEBAR_WIDTH = "_sidebar_width_dp"
        private const val SIDEBAR_MODE = "_sidebar_mode"
        private const val LAST_NOTE_ID = "_last_note_id"
        private const val LAST_FOLDER_ID = "_last_folder_id"

        fun at(context: Context): NoteWorkspacePreferenceStore =
            NoteWorkspacePreferenceStore(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE))
    }
}
