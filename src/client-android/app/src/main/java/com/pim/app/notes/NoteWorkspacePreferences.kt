package com.pim.app.notes

import android.content.Context
import com.pim.core.network.BoundUploadSession
import java.util.UUID

internal class NativeNoteWorkspacePreferences(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun isSidebarExpanded(identity: BoundUploadSession?): Boolean =
        preferences.getBoolean(key(identity, SIDEBAR_EXPANDED), true)

    fun setSidebarExpanded(identity: BoundUploadSession?, expanded: Boolean) {
        preferences.edit().putBoolean(key(identity, SIDEBAR_EXPANDED), expanded).apply()
    }

    fun sidebarSection(identity: BoundUploadSession?): NoteWorkspaceSection =
        preferences.getString(key(identity, SIDEBAR_SECTION), null)
            ?.let { saved -> NoteWorkspaceSection.entries.firstOrNull { it.name == saved } }
            ?: NoteWorkspaceSection.Notes

    fun setSidebarSection(identity: BoundUploadSession?, section: NoteWorkspaceSection) {
        preferences.edit().putString(key(identity, SIDEBAR_SECTION), section.name).apply()
    }

    fun sidebarFraction(identity: BoundUploadSession?): Float =
        preferences.getFloat(key(identity, SIDEBAR_FRACTION), DEFAULT_SIDEBAR_FRACTION)
            .coerceIn(MINIMUM_SIDEBAR_FRACTION, MAXIMUM_SIDEBAR_FRACTION)

    fun setSidebarFraction(identity: BoundUploadSession?, fraction: Float) {
        preferences.edit()
            .putFloat(key(identity, SIDEBAR_FRACTION), fraction.coerceIn(MINIMUM_SIDEBAR_FRACTION, MAXIMUM_SIDEBAR_FRACTION))
            .apply()
    }

    private fun key(identity: BoundUploadSession?, setting: String): String {
        val owner = identity?.let { UUID.nameUUIDFromBytes("${it.serverIdentity.length}:${it.serverIdentity}${it.ownerId.length}:${it.ownerId}".toByteArray()) }
            ?: ANONYMOUS_IDENTITY
        return "$owner.$setting"
    }

    companion object {
        const val DEFAULT_SIDEBAR_FRACTION = 0.28f
        const val MINIMUM_SIDEBAR_FRACTION = 0.20f
        const val MAXIMUM_SIDEBAR_FRACTION = 0.45f
        const val MINIMUM_SIDEBAR_WIDTH_DP = 240f
        const val MAXIMUM_SIDEBAR_WIDTH_DP = 420f
        const val MINIMUM_EDITOR_WIDTH_DP = 360f

        private const val PREFERENCES = "native_note_workspace_preferences"
        private const val SIDEBAR_EXPANDED = "sidebar_expanded"
        private const val SIDEBAR_FRACTION = "sidebar_fraction"
        private const val SIDEBAR_SECTION = "sidebar_section"
        private val ANONYMOUS_IDENTITY = UUID.nameUUIDFromBytes("device-local-native-notes".toByteArray())
    }
}

internal fun noteWorkspaceSidebarWidth(workspaceWidthDp: Float, fraction: Float): Float {
    val maximumWidth = minOf(
        NativeNoteWorkspacePreferences.MAXIMUM_SIDEBAR_WIDTH_DP,
        workspaceWidthDp - NativeNoteWorkspacePreferences.MINIMUM_EDITOR_WIDTH_DP,
    )
    if (maximumWidth <= 0f) return 0f
    val minimumWidth = minOf(NativeNoteWorkspacePreferences.MINIMUM_SIDEBAR_WIDTH_DP, maximumWidth)
    val requestedWidth = workspaceWidthDp * fraction.coerceIn(
        NativeNoteWorkspacePreferences.MINIMUM_SIDEBAR_FRACTION,
        NativeNoteWorkspacePreferences.MAXIMUM_SIDEBAR_FRACTION,
    )
    return requestedWidth.coerceIn(minimumWidth, maximumWidth)
}
