package com.pim.app.notes

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NoteDocumentTest {
    @Test fun markdownAndOpaqueExtensionRoundTripWithoutFlatteningOrDroppingFields() {
        val markdown = "# 标题\n\n- [x] task\n\n```kotlin\nval a = 1\n```\n\n| A | B |\n|---|---|\n|1|2|\n"
        val unknown = buildJsonObject { put("id", newNoteId()); put("kind", "future-diagram"); put("privatePayload", buildJsonObject { put("x", 7) }) }
        val original = NoteDocument.create().withBlocks(listOf(markdownBlock(markdown), unknown))
        val note = original.copy(source = JsonObject(original.source + ("futureRootField" to JsonPrimitive("keep"))))
        val reopened = NoteDocument.decode(note.withTitle("修改标题").nextRevision().source.toString())
        assertEquals(markdown, reopened.blocks[0].string("text"))
        assertEquals(unknown, reopened.blocks[1])
        assertEquals("keep", reopened.source.string("futureRootField"))
    }

    @Test fun insertionAtCaretPreservesBothTextHalvesAndExistingBlockIdentity() {
        val original = markdownBlock("before\n\nafter")
        val material = inkBlock(320f)
        val note = NoteDocument.create().withBlocks(listOf(original)).insert(NoteInsertion(original.string("id"), 8), material)
        assertEquals(listOf("markdown", "ink", "markdown"), note.blocks.map { it.string("kind") })
        assertEquals("before\n\n", note.blocks[0].string("text"))
        assertEquals("after", note.blocks[2].string("text"))
        assertEquals(original.string("id"), note.blocks[0].string("id"))
        assertEquals(material, note.blocks[1])
    }

    @Test fun failedInsertionDoesNotSilentlyAppendToAnotherDocumentPosition() {
        val note = NoteDocument.create()
        assertThrows(IllegalArgumentException::class.java) { note.insert(NoteInsertion(newNoteId(), 0), inkBlock(320f)) }
        assertEquals(1, note.blocks.size)
    }

    @Test fun continuousDocumentEditsOnlyReplaceMarkdownAndKeepMaterialIdentity() {
        val first = JsonObject(markdownBlock("before") + ("future" to JsonPrimitive("keep")))
        val material = inkBlock(320f)
        val last = markdownBlock("after")
        val note = NoteDocument.create().withBlocks(listOf(first, material, last))
        val changed = note.withDocumentBlocks(listOf(
            JsonObject(buildJsonObject {
                put("id", first.string("id")); put("kind", "markdown"); put("text", "before edited")
            }),
            JsonObject(buildJsonObject {
                put("id", material.string("id")); put("kind", "ink"); put("ignored", true)
            }),
            JsonObject(buildJsonObject {
                put("id", last.string("id")); put("kind", "markdown"); put("text", "after edited")
            }),
        ))
        assertEquals("only Markdown text may change; material bodies stay result-owned",
            listOf("before edited", "after edited"),
            changed.blocks.filter { it.string("kind") == "markdown" }.map { it.string("text") })
        assertEquals("opaque Markdown fields must survive a continuous edit", "keep", changed.blocks[0].string("future"))
        assertEquals("ink material must remain byte-identical at its original index", material, changed.blocks[1])
        assertEquals("the first Markdown block identity must not be regenerated", first.string("id"), changed.blocks[0].string("id"))
    }

    @Test fun crossMaterialSnapshotWithoutReplacementMetadataIsRejected() {
        val first = markdownBlock("前段")
        val ink = inkBlock(320f)
        val last = markdownBlock("后段")
        val note = NoteDocument.create().withBlocks(listOf(first, ink, last))
        assertThrows(IllegalArgumentException::class.java) {
            note.withDocumentBlocks(listOf(buildJsonObject {
                put("id", first.string("id")); put("kind", "markdown"); put("text", "替换后")
            }))
        }
    }

    @Test fun editorStructureChangeWireUsesNamedBlockObjects() {
        val ink = inkBlock(320f)
        val last = markdownBlock("后段")
        val replace = DocumentStructureChange.fromWire(buildJsonObject {
            put("type", "replace")
            putJsonArray("removed") {
                addJsonObject { put("id", ink.string("id")); put("kind", "ink") }
                addJsonObject { put("id", last.string("id")); put("kind", "markdown") }
            }
        })
        assertEquals(listOf(ink.string("id"), last.string("id")), replace?.removedIds)
        assertTrue(replace?.restoredIds.isNullOrEmpty())

        val restore = DocumentStructureChange.fromWire(buildJsonObject {
            put("type", "restore")
            putJsonArray("restored") {
                addJsonObject { put("id", ink.string("id")); put("kind", "ink") }
            }
        })
        assertEquals(listOf(ink.string("id")), restore?.restoredIds)
    }

    @Test fun crossMaterialReplacementRetiresBytesAndUndoRestoresTheSameFourMaterialsInOrder() {
        val first = markdownBlock("前段")
        val materials = listOf(
            inkBlock(320f),
            buildJsonObject {
                put("id", newNoteId()); put("kind", "photo"); put("assetId", newNoteId())
                put("mimeType", "image/png"); put("sha256", "a".repeat(64))
            },
            inkBlock(480f),
            withInk(inkBlock(320f), InkData(strokes = listOf(InkStroke(listOf(InkPoint(20f, 30f)))))),
        )
        val last = markdownBlock("后段")
        val note = NoteDocument.create().withBlocks(listOf(first) + materials + last)
        val removedIds = (materials + last).map { it.string("id") }
        val replaced = note.applyDocumentBlocks(
            listOf(buildJsonObject {
                put("id", first.string("id")); put("kind", "markdown"); put("text", "替换后")
            }),
            DocumentStructureChange("replace", removedIds = removedIds),
        )

        assertEquals(listOf(first.string("id")), replaced.document.blocks.map { it.string("id") })
        assertEquals("替换后", replaced.document.blocks.single().string("text"))
        assertEquals("every retired material keeps its exact original bytes",
            removedIds.associateWith { id -> (materials + last).first { it.string("id") == id } },
            replaced.displaced.blocks)

        val restored = replaced.document.applyDocumentBlocks(
            listOf(buildJsonObject {
                put("id", first.string("id")); put("kind", "markdown"); put("text", "前段")
            }) + materials.map { block ->
                buildJsonObject { put("id", block.string("id")); put("kind", block.string("kind")) }
            } + buildJsonObject {
                put("id", last.string("id")); put("kind", "markdown"); put("text", "后段")
            },
            DocumentStructureChange("restore", restoredIds = removedIds),
            replaced.displaced,
        )

        assertEquals("undo restores the original order and all four material identities",
            note.blocks, restored.document.blocks)
        assertEquals(note.blocks.filter { it.string("kind") != "markdown" },
            restored.document.blocks.filter { it.string("kind") != "markdown" })
        assertTrue(restored.displaced.isEmpty)
    }

    @Test fun crossMaterialRestoreCannotInventBlocksOrUseAnotherCardsBytes() {
        val first = markdownBlock("前段")
        val ink = inkBlock(320f)
        val last = markdownBlock("后段")
        val note = NoteDocument.create().withBlocks(listOf(first, ink, last))
        val replaced = note.applyDocumentBlocks(
            listOf(buildJsonObject {
                put("id", first.string("id")); put("kind", "markdown"); put("text", "替换后")
            }),
            DocumentStructureChange("replace", removedIds = listOf(ink.string("id"), last.string("id"))),
        )
        assertThrows(IllegalArgumentException::class.java) {
            replaced.document.applyDocumentBlocks(
                listOf(
                    buildJsonObject { put("id", first.string("id")); put("kind", "markdown"); put("text", "替换后") },
                    buildJsonObject { put("id", newNoteId()); put("kind", "ink") },
                ),
                DocumentStructureChange("restore", restoredIds = listOf(newNoteId())),
                replaced.displaced,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            replaced.document.applyDocumentBlocks(
                listOf(
                    buildJsonObject { put("id", last.string("id")); put("kind", "markdown"); put("text", "后段") },
                    buildJsonObject { put("id", first.string("id")); put("kind", "markdown"); put("text", "替换后") },
                ),
                DocumentStructureChange("restore", restoredIds = listOf(last.string("id"))),
                replaced.displaced,
            )
        }
    }

    @Test fun recoverableDecodeKeepsOneDamagedInkCardAndStillEditsOtherMarkdown() {
        val first = markdownBlock("可编辑正文")
        val damaged = buildJsonObject { put("id", newNoteId()); put("kind", "ink"); put("ink", JsonPrimitive("broken")) }
        val last = markdownBlock("仍在正文")
        val note = NoteDocument.create().withBlocks(listOf(first, damaged, last))
        note.validateForSave()
        assertThrows(IllegalArgumentException::class.java) { note.validate() }
        assertThrows(IllegalArgumentException::class.java) { NoteDocument.decode(note.source.toString()) }

        val recovered = NoteDocument.decodeRecoverable(note.source.toString())
        assertEquals(damaged, recovered.blocks[1])
        val edited = recovered.replaceBlock(first.string("id")) { JsonObject(it + ("text" to JsonPrimitive("已保存"))) }
        edited.validateForSave()
        assertEquals("已保存", edited.blocks[0].string("text"))
        assertEquals(damaged, edited.blocks[1])
    }

    @Test fun completeDocumentRoundTripKeepsPhotoAndInkIdentityBetweenMarkdownRegions() {
        val first = JsonObject(markdownBlock("前段") + ("future" to JsonPrimitive("keep")))
        val photo = buildJsonObject {
            put("id", newNoteId()); put("kind", "photo"); put("assetId", newNoteId())
            put("mimeType", "image/png"); put("sha256", "a".repeat(64))
        }
        val ink = inkBlock(320f)
        val last = markdownBlock("后段")
        val note = NoteDocument.create().withBlocks(listOf(first, photo, ink, last))
        val edited = note.withDocumentBlocks(listOf(
            buildJsonObject {
                put("id", first.string("id")); put("kind", "markdown"); put("text", "前段已改")
            },
            buildJsonObject { put("id", photo.string("id")); put("kind", "photo") },
            buildJsonObject { put("id", ink.string("id")); put("kind", "ink") },
            buildJsonObject {
                put("id", last.string("id")); put("kind", "markdown"); put("text", "后段已改")
            },
        ))

        assertEquals("full document order must stay Markdown, photo, ink, Markdown",
            listOf("markdown", "photo", "ink", "markdown"), edited.blocks.map { it.string("kind") })
        assertEquals("photo and ink must keep their exact positions and identities",
            listOf(first, photo, ink, last).map { it.string("id") }, edited.blocks.map { it.string("id") })
        assertEquals("front Markdown text", "前段已改", edited.blocks[0].string("text"))
        assertEquals("photo payload must remain byte-identical at index 1", photo, edited.blocks[1])
        assertEquals("ink payload must remain byte-identical at index 2", ink, edited.blocks[2])
        assertEquals("back Markdown text", "后段已改", edited.blocks[3].string("text"))
        assertEquals("opaque front Markdown fields must survive", "keep", edited.blocks[0].string("future"))
        assertEquals(edited, NoteDocument.decode(edited.source.toString()))
    }

    @Test fun continuousDocumentEditorCannotMoveOrDeleteMaterialBlocks() {
        val text = markdownBlock("text")
        val material = inkBlock(320f)
        val note = NoteDocument.create().withBlocks(listOf(text, material))
        assertThrows(IllegalArgumentException::class.java) {
            note.withDocumentBlocks(listOf(JsonObject(buildJsonObject {
                put("id", text.string("id")); put("kind", "markdown"); put("text", "text")
            })))
        }
        assertThrows(IllegalArgumentException::class.java) {
            note.withDocumentBlocks(listOf(
                JsonObject(buildJsonObject {
                    put("id", material.string("id")); put("kind", "ink")
                }),
                JsonObject(buildJsonObject {
                    put("id", text.string("id")); put("kind", "markdown"); put("text", "text")
                }),
            ))
        }
    }

    @Test fun richCaretUsesCompleteMarkdownFragmentsAndKeepsOpaqueFields() {
        val block = JsonObject(markdownBlock("**beforeafter**") + ("future" to JsonPrimitive("keep")))
        val anchor = NoteInsertion(block.string("id"), 0, "**beforeafter**", "**before**", "**after**")
        val note = NoteDocument.create().withBlocks(listOf(block)).insert(anchor, inkBlock(320f))
        assertEquals("**before**", note.blocks[0].string("text"))
        assertEquals("**after**", note.blocks[2].string("text"))
        assertEquals(block.string("id"), note.blocks[0].string("id"))
        assertEquals("keep", note.blocks[0].string("future"))
    }

    @Test fun cancelledOrStaleRichCaretCannotRewriteNewerOriginalText() {
        val original = markdownBlock("**beforeafter**")
        val anchor = NoteInsertion(original.string("id"), 0, "**beforeafter**", "**before**", "**after**")
        val note = NoteDocument.create().withBlocks(listOf(original))
        assertEquals("**beforeafter**", note.blocks.single().string("text"))
        val changed = note.replaceBlock(original.string("id")) { JsonObject(it + ("text" to JsonPrimitive("newer"))) }
        assertThrows(IllegalArgumentException::class.java) { changed.insert(anchor, inkBlock(320f)) }
        assertEquals("newer", changed.blocks.single().string("text"))
        assertThrows(IllegalArgumentException::class.java) { NoteInsertion(original.string("id"), 0, expectedText = "partial").validate() }
    }

    @Test fun growingAndShrinkingNeverStretchOrDiscardPoints() {
        val strokes = listOf(InkStroke(listOf(InkPoint(200f, 150f, 0.4f), InkPoint(220f, 170f))))
        val ink = InkData(strokes = strokes)
        val grown = ink.resized(400f, 500f, 600f)
        assertEquals(strokes, grown.strokes)
        assertEquals(400f, grown.width)
        val shrunk = grown.resized(1f, 1f, 300f)
        assertEquals(232f, shrunk.width)
        assertEquals(182f, shrunk.height)
        assertEquals(strokes, shrunk.strokes)
        val narrowerDevice = ink.resized(100f, 100f, 160f)
        assertEquals(232f, narrowerDevice.width)
        narrowerDevice.validate()
    }

    @Test fun resizingAtMaximumCoordinateDoesNotInvertBounds() {
        InkData(2048f, 4096f, listOf(InkStroke(listOf(InkPoint(2048f, 4096f)))))
            .resized(1f, 1f, 320f).validate()
    }

    @Test fun partialEraserHitsStrokeSegmentsNotOnlyStoredVerticesAndKeepsBothSides() {
        val crossed = InkStroke(listOf(InkPoint(20f, 100f), InkPoint(300f, 100f)))
        val other = InkStroke(listOf(InkPoint(20f, 200f), InkPoint(300f, 200f)))
        val ink = InkData(strokes = listOf(crossed, other))
        val erased = ink.erasedBy(listOf(InkPoint(150f, 90f), InkPoint(150f, 110f)))
        assertEquals(3, erased.strokes.size)
        assertTrue(erased.strokes[0].points.last().x < 150f)
        assertTrue(erased.strokes[1].points.first().x > 150f)
        assertEquals(other, erased.strokes[2])
    }

    @Test fun rejectsTraversalDuplicateIdentityAndUnsupportedVersion() {
        val note = NoteDocument.create()
        assertThrows(IllegalArgumentException::class.java) { note.copy(source = JsonObject(note.source + ("id" to JsonPrimitive("../recordings")))).validate() }
        assertThrows(IllegalArgumentException::class.java) { note.withBlocks(note.blocks + note.blocks).validate() }
        assertThrows(IllegalArgumentException::class.java) { NoteDocument.decode(JsonObject(note.source + ("schemaVersion" to JsonPrimitive(2))).toString()) }
    }

    @Test fun invalidInkCoordinatesAreNotSavedAsValidMaterial() {
        assertThrows(IllegalArgumentException::class.java) { InkData(width = Float.NaN).validate() }
        assertThrows(IllegalArgumentException::class.java) { InkData(strokes = listOf(InkStroke(listOf(InkPoint(400f, 1f))))).validate() }
    }
}
