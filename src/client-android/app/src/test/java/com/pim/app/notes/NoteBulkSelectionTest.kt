package com.pim.app.notes

import com.pim.core.contract.NativeNoteBulkItem
import com.pim.core.contract.NativeNoteBulkReceiptDto
import com.pim.core.contract.NativeNoteBulkReceiptStatus
import com.pim.core.contract.NativeNoteBulkResultDto
import com.pim.core.contract.NativeNoteBulkResultStatus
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
    fun completedReceiptRemovesOnlySuccessfulAndUnchangedRoots() {
        val selection = listOf(
            NativeNoteBulkItem(id = "note-a", kind = "note"),
            NativeNoteBulkItem(id = "folder-b", kind = "folder"),
            NativeNoteBulkItem(id = "note-c", kind = "note"),
        )
        val receipt = receipt(
            NativeNoteBulkReceiptStatus.COMPLETED,
            listOf(
                result("note-a", "note", NativeNoteBulkResultStatus.SUCCEEDED),
                result("folder-b", "folder", NativeNoteBulkResultStatus.UNCHANGED),
                result("note-c", "note", NativeNoteBulkResultStatus.FAILED),
            ),
        )

        assertEquals(listOf(selection.last()), remainingBulkSelection(selection, receipt))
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
    fun bulkSearchFieldsUseTheSameOrderedCommaDelimitedContractAsSearch() {
        val scopes = setOf(NoteSearchScope.Tags, NoteSearchScope.Title, NoteSearchScope.Summary)

        assertEquals("title,summary,tags", noteSearchFields(scopes))
        assertEquals("", noteSearchFields(emptySet()))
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

    private fun completedReceipt(attemptId: String) = NativeNoteBulkReceiptDto(
        attemptId = attemptId,
        items = emptyList(),
        operationId = "operation-1",
        recordedAt = "2026-12-27T00:00:00Z",
        status = NativeNoteBulkReceiptStatus.COMPLETED,
    )
}
