package com.pim.app.notes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.pim.app.ui.theme.PimTheme

@Composable
internal fun NoteLibraryStatusSummary(noteId: String, status: NoteLibraryStatus) {
    Column(
        Modifier.fillMaxWidth()
            .testTag("note-library-status-$noteId")
            .semantics(mergeDescendants = true) { contentDescription = status.accessibleSummary },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        NoteLibraryStatusLine("上传", status.upload.label, "note-upload-status-$noteId", status.upload)
        NoteLibraryStatusLine("转写", status.transcription.label, "note-asr-status-$noteId", status.transcription)
        NoteLibraryStatusLine("整理", status.organization.label, "note-derived-status-$noteId", status.organization)
        status.localTranscriptionLabel?.let {
            Text(
                "本机转写：$it",
                Modifier.testTag("note-local-asr-status-$noteId"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        status.localOrganizationLabel?.let {
            Text(
                "本机整理：$it",
                Modifier.testTag("note-local-derived-status-$noteId"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun NoteLibraryStatusLine(
    label: String,
    value: String,
    tag: String,
    upload: NoteLibraryUploadState,
) {
    Text(
        "$label：$value",
        Modifier.testTag(tag),
        style = MaterialTheme.typography.labelMedium,
        color = uploadColor(upload),
        maxLines = 1,
    )
}

@Composable
private fun NoteLibraryStatusLine(
    label: String,
    value: String,
    tag: String,
    processing: NoteLibraryProcessingState,
) {
    Text(
        "$label：$value",
        Modifier.testTag(tag),
        style = MaterialTheme.typography.labelMedium,
        color = processingColor(processing),
        maxLines = 1,
    )
}

@Composable
private fun uploadColor(state: NoteLibraryUploadState): Color = when (state) {
    NoteLibraryUploadState.Failed, NoteLibraryUploadState.Conflict -> MaterialTheme.colorScheme.error
    NoteLibraryUploadState.NeedsLogin, NoteLibraryUploadState.OtherOwner,
    NoteLibraryUploadState.Paused, NoteLibraryUploadState.NeedsNetwork ->
        PimTheme.statusColors.onWarningContainer
    NoteLibraryUploadState.Cancelled -> MaterialTheme.colorScheme.onSurfaceVariant
    NoteLibraryUploadState.Uploaded -> PimTheme.statusColors.onSuccessContainer
    NoteLibraryUploadState.Uploading, NoteLibraryUploadState.Waiting -> MaterialTheme.colorScheme.primary
    NoteLibraryUploadState.NotStarted -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun processingColor(state: NoteLibraryProcessingState): Color = when (state) {
    NoteLibraryProcessingState.NeedsAttention, NoteLibraryProcessingState.Unread,
    NoteLibraryProcessingState.Stopped -> MaterialTheme.colorScheme.error
    NoteLibraryProcessingState.NeedsLogin, NoteLibraryProcessingState.NeedsOriginalOwner ->
        PimTheme.statusColors.onWarningContainer
    NoteLibraryProcessingState.Succeeded -> PimTheme.statusColors.onSuccessContainer
    NoteLibraryProcessingState.Loading, NoteLibraryProcessingState.Running,
    NoteLibraryProcessingState.Queued, NoteLibraryProcessingState.WaitingAsr,
    NoteLibraryProcessingState.WaitingMaterial -> MaterialTheme.colorScheme.primary
    NoteLibraryProcessingState.NotStarted -> MaterialTheme.colorScheme.onSurfaceVariant
}
