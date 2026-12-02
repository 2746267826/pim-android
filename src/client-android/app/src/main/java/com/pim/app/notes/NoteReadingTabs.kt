package com.pim.app.notes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/** A04-04 reading surfaces: the source draft plus the server-owned summary and overview. */
internal enum class NoteReadingTab(val label: String) {
    Document("原文"),
    Summary("总结"),
    Overview("概览"),
}

/**
 * L257/L258 require summary/overview hits to open their real tab, while title and tag hits
 * open the summary surface and mark the header. Body and transcript keep the source tab.
 */
internal fun noteReadingTabForSearchField(field: String?): NoteReadingTab = when (field) {
    "title", "tags", "summary" -> NoteReadingTab.Summary
    "overview" -> NoteReadingTab.Overview
    else -> NoteReadingTab.Document
}

@Composable
internal fun NoteReadingTabs(
    selected: NoteReadingTab,
    onSelected: (NoteReadingTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    TabRow(
        selectedTabIndex = selected.ordinal,
        modifier = modifier.fillMaxWidth().testTag("note-reading-tabs"),
    ) {
        NoteReadingTab.entries.forEach { tab ->
            Tab(
                selected = tab == selected,
                onClick = { onSelected(tab) },
                modifier = Modifier.testTag("note-reading-tab-${tab.name.lowercase()}"),
                text = { Text(tab.label) },
            )
        }
    }
}
