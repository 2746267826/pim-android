package com.pim.app.notes

import com.pim.core.contract.NativeNoteBulkItem
import com.pim.core.contract.NativeNoteBulkMemberDto
import com.pim.core.contract.NativeNoteBulkPreviewDto
import com.pim.core.contract.NativeNoteBulkPreviewItemDto
import com.pim.core.contract.NativeNoteBulkPreviewStatus
import com.pim.core.contract.NativeNoteBulkReceiptDto
import com.pim.core.contract.NativeNoteBulkReceiptStatus
import com.pim.core.contract.NativeNoteBulkResultDto
import com.pim.core.contract.NativeNoteBulkResultStatus
import com.pim.core.contract.NativeNoteBulkScopeRequest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteBulkSelectionTest {
    @Test
    fun currentDirectoryBulkScopeIgnoresAPreviouslyBrowsedTag() {
        assertEquals("directory", currentOrganizationBulkScope(showingFavorites = false))
        assertEquals("favorites", currentOrganizationBulkScope(showingFavorites = true))
    }

    @Test
    fun attemptWithoutMatchingReceiptRemainsReconciliationOnly() {
        val pending = NoteBulkState(operationId = "operation-1", attemptId = "attempt-1")
        val completed = pending.copy(receipt = completedReceipt("attempt-1"))
        val mismatched = pending.copy(receipt = completedReceipt("attempt-2"))

        assertTrue(hasUnresolvedBulkAttempt(pending))
        assertFalse(hasUnresolvedBulkAttempt(completed))
        assertTrue(hasUnresolvedBulkAttempt(mismatched))
    }

    @Test
    fun mergingScopeDeduplicatesByKindAndStableId() {
        val note = NativeNoteBulkItem(id = "note-a", kind = "note")
        val folder = NativeNoteBulkItem(id = "same-id", kind = "folder")
        val noteWithSameId = NativeNoteBulkItem(id = "same-id", kind = "note")

        val merged = mergeBulkSelection(
            current = listOf(note, folder),
            additions = listOf(note, noteWithSameId),
        )

        assertEquals(listOf(note, folder, noteWithSameId), merged)
    }

    @Test
    fun completedReceiptRemovesSuccessfulRootsAndTheirNormalizedMembers() {
        val selection = listOf(
            NativeNoteBulkItem(id = "folder-a", kind = "folder"),
            NativeNoteBulkItem(id = "nested-folder", kind = "folder"),
            NativeNoteBulkItem(id = "nested-note", kind = "note"),
            NativeNoteBulkItem(id = "note-c", kind = "note"),
        )
        val receipt = receipt(
            NativeNoteBulkReceiptStatus.COMPLETED,
            listOf(
                result("folder-a", "folder", NativeNoteBulkResultStatus.SUCCEEDED),
                result("note-c", "note", NativeNoteBulkResultStatus.FAILED),
            ),
        )
        val preview = preview(
            NativeNoteBulkPreviewItemDto(
                folderCount = 1,
                id = "folder-a",
                kind = "folder",
                members = listOf(
                    NativeNoteBulkMemberDto("nested-folder", "folder", "Nested", emptyList()),
                    NativeNoteBulkMemberDto("nested-note", "note", "Nested note", emptyList()),
                ),
                name = "Folder",
                noteCount = 1,
                path = emptyList(),
                status = NativeNoteBulkPreviewStatus.READY,
            ),
            NativeNoteBulkPreviewItemDto(
                folderCount = 0,
                id = "note-c",
                kind = "note",
                members = emptyList(),
                name = "Note C",
                noteCount = 1,
                path = emptyList(),
                status = NativeNoteBulkPreviewStatus.READY,
            ),
        )

        assertEquals(
            listOf(selection.last()),
            remainingBulkSelection(selection, receipt, preview),
        )
        assertEquals(listOf(selection.last()), explicitlyFailedBulkSelection(selection, receipt))
    }

    @Test
    fun previewNormalizesParentAndChildSelectionsToServerRoots() {
        val preview = preview(
            NativeNoteBulkPreviewItemDto(
                folderCount = 1,
                id = "parent-folder",
                kind = "folder",
                members = listOf(NativeNoteBulkMemberDto("child-folder", "folder", "Child", emptyList())),
                name = "Parent",
                noteCount = 0,
                path = emptyList(),
                status = NativeNoteBulkPreviewStatus.READY,
            ),
        )

        assertEquals(
            listOf(NativeNoteBulkItem(id = "parent-folder", kind = "folder")),
            normalizedBulkSelection(preview),
        )
    }

    @Test
    fun nonterminalReceiptRetainsEverySelectedRoot() {
        val selection = listOf(NativeNoteBulkItem(id = "note-a", kind = "note"))

        assertEquals(
            selection,
            remainingBulkSelection(
                selection,
                receipt(NativeNoteBulkReceiptStatus.CLOSED, listOf(result("note-a", "note", NativeNoteBulkResultStatus.SUCCEEDED))),
            ),
        )
    }

    @Test
    fun searchBulkScopeUsesTheExactServerQueryAndLetsTheServerChooseFields() {
        val search = NoteSearchUiState(
            hasSearched = true,
            query = "project roadmap",
            match = NoteSearchMatch.Any,
        )

        assertEquals(
            NativeNoteBulkScopeRequest(
                scope = "search",
                q = "project roadmap",
                match = "any",
                noteFields = null,
            ),
            searchBulkScopeRequest(search),
        )
    }

    @Test
    fun cacheOnlySearchCannotCreateServerBulkScope() {
        val search = NoteSearchUiState(
            hasSearched = true,
            query = "roadmap",
            cacheOnly = true,
        )

        assertEquals(null, searchBulkScopeRequest(search))
    }

    @Test
    fun failedSearchCannotCreateServerBulkScope() {
        val search = NoteSearchUiState(
            hasSearched = true,
            query = "roadmap",
            error = NoteSearchFailure("服务器搜索失败"),
        )

        assertEquals(null, searchBulkScopeRequest(search))
    }

    private fun receipt(
        status: NativeNoteBulkReceiptStatus,
        items: List<NativeNoteBulkResultDto>,
    ) = NativeNoteBulkReceiptDto(
        attemptId = "attempt-1",
        items = items,
        operationId = "operation-1",
        recordedAt = "2026-12-27T00:00:00Z",
        status = status,
    )

    private fun result(id: String, kind: String, status: NativeNoteBulkResultStatus) =
        NativeNoteBulkResultDto(id = id, kind = kind, status = status)

    private fun preview(vararg items: NativeNoteBulkPreviewItemDto) = NativeNoteBulkPreviewDto(
        canSubmit = true,
        folderCount = items.sumOf { it.folderCount },
        items = items.toList(),
        noteCount = items.sumOf { it.noteCount },
        previewToken = "preview-token",
        targetPath = emptyList(),
    )

    private fun completedReceipt(attemptId: String) = NativeNoteBulkReceiptDto(
        attemptId = attemptId,
        items = emptyList(),
        operationId = "operation-1",
        recordedAt = "2026-12-27T00:00:00Z",
        status = NativeNoteBulkReceiptStatus.COMPLETED,
    )
}
