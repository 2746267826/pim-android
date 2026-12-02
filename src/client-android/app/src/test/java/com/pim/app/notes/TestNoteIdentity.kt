package com.pim.app.notes

import com.pim.core.network.BoundUploadSession

internal object TestNoteIdentity {
    const val SERVER = "https://test-notes.example"
    const val OWNER_ID = "11111111-1111-4111-8111-111111111111"
    const val OWNER_NAME = "Test Owner"
    val binding = BoundUploadSession(SERVER, OWNER_ID)
    val owner = NoteOwner(SERVER, OWNER_ID, OWNER_NAME)
}
