package com.pim.app.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.pim.app.notes.A04IsolatedSearchTestBase.SeedBlock
import java.util.UUID
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A04-08/A04-09 已发布服务的同笔记更新与阅读返回取证。
 *
 * 旧版与新版都由隔离 Test API 的正式材料上传发布；冻结包按各自 versionId
 * 读回并核对输入/清单摘要。阅读页只消费服务 `/current` 的完整固定包，本类
 * 保留用户可见断言，不把“返回后刷新”冒充“阅读期间实时更新”。
 */
class A04SearchReadingUpdateIsolatedAcceptanceTest : A04IsolatedSearchTestBase() {
    @Test
    fun sameNoteNewVersionKeepsIdentityAndUpdatesTheReadingBlock() {
        val token = newToken("A04更新")
        val createdAt = at("2026-11-25T08:00:00Z")
        val oldTitle = "A04更新 旧版标题"
        val oldBlocks = listOf(
            SeedBlock(UUID.randomUUID().toString(), "开头段落。"),
            SeedBlock(UUID.randomUUID().toString(), "旧版正文包含 $token。"),
            SeedBlock(UUID.randomUUID().toString(), "结尾段落。"),
        )
        val oldBody = oldBlocks.joinToString("\n\n") { it.text }
        val hitBlockId = oldBlocks[1].id
        val old = seed(
            "notes-qa-carol", token, "body", "旧版", createdAt, createdAt + 60_000L,
            title = oldTitle, body = oldBody, blocks = oldBlocks,
        )

        login("notes-qa-carol")
        openSearch()
        val before = searchCalls().size
        submit(token)
        val first = awaitSearch(before, "同笔记旧版没有返回真实结果") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        awaitResults(setOf(old.noteId))
        assertTrue("旧版搜索必须真实认证", first.optBoolean("authenticated"))
        assertEquals("旧版正文来源", listOf("正文"), first.item(old.noteId)!!.matchedFields())

        val editor = openResult(old.noteId)
        awaitTag("note-search-hit-block-$hitBlockId")
        assertEquals("阅读页必须先显示服务旧版标题", oldTitle,
            editor.model.notes.state.value.documents.getValue(old.noteId).title)
        assertEquals("阅读页必须先显示服务旧版正文", oldBody,
            editor.model.notes.state.value.documents.getValue(old.noteId).blocks
                .joinToString("\n\n") { it.getValue("text").jsonPrimitive.content })
        enterPreview()
        compose.onNodeWithTag("note-document")
            .performScrollToNode(hasTestTag("note-search-hit-block-$hitBlockId"))
        compose.onNodeWithTag("note-search-hit-block-$hitBlockId").assertIsDisplayed()

        val newTitle = "A04更新 新版标题"
        val newBlocks = listOf(
            SeedBlock(oldBlocks[0].id, "开头段落仍然保留。"),
            SeedBlock(hitBlockId, "新版段落仍包含 $token，并补充了新内容。"),
            SeedBlock(oldBlocks[2].id, "结尾段落仍然保留。"),
        )
        val newBody = newBlocks.joinToString("\n\n") { it.text }
        val updated = seed(
            "notes-qa-carol", token, "none", "新版", createdAt, createdAt + 120_000L,
            noteId = old.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = old.versionId,
            revision = 2L,
            title = newTitle,
            body = newBody,
            blocks = newBlocks,
        )
        assertNotEquals("同笔记更新必须使用新的材料版本", old.versionId, updated.versionId)
        assertEquals("同笔记更新必须递增修订", 2L, updated.revision)
        assertFrozenVersion(old, 1L, false, oldTitle, oldBody)
        assertFrozenVersion(updated, 2L, true, newTitle, newBody, expectedBaseVersionId = old.versionId)

        // A04-09：同一阅读模型直接采用服务 /current 的新版本，仍匹配的正文块继续高亮。
        awaitReadingDocument(editor, old.noteId, newTitle, newBlocks)
        compose.waitUntil(60_000) {
            textsUnderTag("note-search-hit-block-$hitBlockId").any { it.contains("新版段落仍包含 $token") }
        }
        assertEquals("新版同一笔记必须保持同一 noteId", old.noteId,
            editor.model.notes.state.value.documents.getValue(old.noteId).id)
        assertFalse("旧版正文不得继续显示在命中块中",
            textsUnderTag("note-search-hit-block-$hitBlockId").any { it.contains("旧版正文包含 $token") })
        assertEquals("仍匹配时只保留原块高亮",
            setOf("note-search-hit-block-$hitBlockId"), tagsWithPrefix("note-search-hit-block-").toSet())
        assertTrue("阅读页签必须保持预览模式", compose.onAllNodes(hasContentDescription("编辑笔记"))
            .fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithTag("note-search-hit-block-$hitBlockId").assertIsDisplayed()

        val beforeReturn = searchCalls().size
        backToSearch()
        val refreshed = awaitSearch(beforeReturn, "返回后没有重新读取同笔记最新版本") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        compose.waitUntil(30_000) {
            resultTexts(old.noteId).any { it.contains("新版标题") }
        }
        awaitResults(setOf(old.noteId))
        assertTrue("返回后结果卡必须显示新版标题", resultTexts(old.noteId).any { it.contains("新版标题") })
        assertFalse("返回后结果卡不得继续显示旧版标题", resultTexts(old.noteId).any { it.contains("旧版标题") })
        assertEquals("同一笔记更新后仍只保留一个结果身份",
            listOf(old.noteId), resultIds())
        assertEquals("返回后的服务结果必须仍命中正文", listOf("正文"),
            refreshed.item(old.noteId)!!.matchedFields())
        assertTrue("同笔记更新后结果行必须仍可见",
            compose.onAllNodes(hasTestTag("note-fulltext-result-${old.noteId}") and hasClickAction())
                .fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun readingHighlightIsWithdrawnWhenThePublishedRevisionStopsMatching() {
        val token = newToken("A04撤销")
        val createdAt = at("2026-11-26T08:00:00Z")
        val blocks = listOf(
            SeedBlock(UUID.randomUUID().toString(), "撤销前开头。"),
            SeedBlock(UUID.randomUUID().toString(), "旧版正文包含 $token。"),
            SeedBlock(UUID.randomUUID().toString(), "撤销前结尾。"),
        )
        val hitBlockId = blocks[1].id
        val old = seed(
            "notes-qa-carol", token, "body", "撤销旧版", createdAt, createdAt,
            title = "A04撤销 旧版标题", body = blocks.joinToString("\n\n") { it.text },
            blocks = blocks,
        )

        login("notes-qa-carol")
        openSearch()
        submit(token)
        awaitResults(setOf(old.noteId))
        val editor = openResult(old.noteId)
        awaitTag("note-search-hit-block-$hitBlockId")
        assertTrue("打开旧版后应先存在正文命中高亮",
            tagsWithPrefix("note-search-hit-block-").isNotEmpty())
        enterPreview()

        val newTitle = "A04撤销 新版标题"
        val newBlocks = listOf(
            SeedBlock(blocks[0].id, "撤销后开头。"),
            SeedBlock(hitBlockId, "新版正文已经移除目标词。"),
            SeedBlock(blocks[2].id, "撤销后结尾。"),
        )
        val newBody = newBlocks.joinToString("\n\n") { it.text }
        val updated = seed(
            "notes-qa-carol", token, "none", "撤销新版", createdAt, createdAt + 120_000L,
            noteId = old.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = old.versionId,
            revision = 2L,
            title = newTitle,
            body = newBody,
            blocks = newBlocks,
        )
        assertFrozenVersion(old, 1L, false, old.title, old.body)
        assertFrozenVersion(updated, 2L, true, newTitle, newBody, expectedBaseVersionId = old.versionId)
        awaitServiceTotal(token, 0)

        awaitReadingDocument(editor, old.noteId, newTitle, newBlocks)
        try {
            compose.waitUntil(60_000) { tagsWithPrefix("note-search-hit-block-").isEmpty() }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(
                "服务端新版已撤销命中，阅读页仍保留过期高亮；${readingDiagnostics(editor, old.noteId)}",
                error,
            )
        }
        val stillReading = awaitResumedActivity(NativeNotesActivity::class.java)
        val document = stillReading.model.notes.state.value.documents[old.noteId]
        assertNotNull("阅读页必须仍打开同一笔记才能判断实时高亮", document)
        assertTrue(
            "服务端新版已撤销命中，阅读页应在阅读期间撤销旧高亮；" +
                "实际高亮=${tagsWithPrefix("note-search-hit-block-")}，阅读标题=${document?.title}，正文=${document?.blocks}",
            tagsWithPrefix("note-search-hit-block-").isEmpty(),
        )
        compose.onNodeWithTag("note-document")
            .performScrollToNode(hasTestTag("note-search-context-$hitBlockId"))
        compose.onNodeWithTag("note-search-context-$hitBlockId").assertIsDisplayed()
        assertTrue("原段仍在但不匹配时应显示该处已更新",
            textsUnderTag("note-search-context-$hitBlockId").any { it == "该处已更新" })
        assertTrue("撤销命中后阅读页签必须保持预览模式",
            compose.onAllNodes(hasContentDescription("编辑笔记")).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun currentVersionIdAloneDistinguishesAPackageWithTheSameDocumentRevision() {
        val token = newToken("A04同修订")
        val createdAt = at("2026-11-29T08:00:00Z")
        val blocks = listOf(
            SeedBlock(UUID.randomUUID().toString(), "同修订开头。"),
            SeedBlock(UUID.randomUUID().toString(), "同修订旧正文包含 $token。"),
            SeedBlock(UUID.randomUUID().toString(), "同修订结尾。"),
        )
        val hitBlockId = blocks[1].id
        val old = seed(
            "notes-qa-carol", token, "body", "同修订旧版", createdAt, createdAt,
            title = "A04同修订 旧版标题", body = blocks.joinToString("\n\n") { it.text },
            blocks = blocks,
        )

        login("notes-qa-carol")
        openSearch()
        submit(token)
        awaitResults(setOf(old.noteId))
        val editor = openResult(old.noteId)
        awaitTag("note-search-hit-block-$hitBlockId")
        enterPreview()

        val newTitle = "A04同修订 新版标题"
        val newBlocks = listOf(
            SeedBlock(blocks[0].id, "同修订开头仍然保留。"),
            SeedBlock(hitBlockId, "同修订新版仍包含 $token，但正文已经替换。"),
            SeedBlock(blocks[2].id, "同修订结尾仍然保留。"),
        )
        val newBody = newBlocks.joinToString("\n\n") { it.text }
        val updated = seed(
            "notes-qa-carol", token, "none", "同修订新版", createdAt, createdAt + 60_000L,
            noteId = old.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = old.versionId,
            revision = old.revision,
            title = newTitle,
            body = newBody,
            blocks = newBlocks,
        )
        assertEquals("该用例必须保持文档修订不变", old.revision, updated.revision)
        assertNotEquals("同修订也必须是另一份固定材料版本", old.versionId, updated.versionId)
        assertFrozenVersion(old, old.revision, false, old.title, old.body)
        assertFrozenVersion(updated, old.revision, true, newTitle, newBody,
            expectedBaseVersionId = old.versionId)

        awaitReadingDocument(editor, old.noteId, newTitle, newBlocks)
        compose.waitUntil(60_000) {
            textsUnderTag("note-search-hit-block-$hitBlockId").any {
                it.contains("同修订新版仍包含 $token")
            }
        }
        assertEquals("同修订更新必须保持同一 noteId", old.noteId,
            editor.model.notes.state.value.documents.getValue(old.noteId).id)
        assertFalse("同修订旧正文不得继续显示",
            textsUnderTag("note-search-hit-block-$hitBlockId").any { it.contains("同修订旧正文包含") })
        assertEquals("同修订更新仍匹配时只保留原块高亮",
            setOf("note-search-hit-block-$hitBlockId"), tagsWithPrefix("note-search-hit-block-").toSet())
        assertTrue("同修订更新后阅读页签必须仍为预览",
            compose.onAllNodes(hasContentDescription("编辑笔记")).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithTag("note-search-hit-block-$hitBlockId").assertIsDisplayed()
    }

    @Test
    fun deletedBlockKeepsNeighbouringContextAndTheReadingTab() {
        val token = newToken("A04删除")
        val createdAt = at("2026-11-27T08:00:00Z")
        val blocks = listOf(
            SeedBlock(UUID.randomUUID().toString(), "删除前开头。"),
            SeedBlock(UUID.randomUUID().toString(), "待删除段落包含 $token。"),
            SeedBlock(UUID.randomUUID().toString(), "删除后邻近段落。"),
        )
        val hitBlockId = blocks[1].id
        val neighbourId = blocks[2].id
        val old = seed(
            "notes-qa-carol", token, "body", "删除旧版", createdAt, createdAt,
            title = "A04删除 旧版标题", body = blocks.joinToString("\n\n") { it.text },
            blocks = blocks,
        )

        login("notes-qa-carol")
        openSearch()
        submit(token)
        awaitResults(setOf(old.noteId))
        val editor = openResult(old.noteId)
        awaitTag("note-search-hit-block-$hitBlockId")
        enterPreview()

        val newTitle = "A04删除 新版标题"
        val newBlocks = listOf(
            SeedBlock(blocks[0].id, "删除后开头。"),
            SeedBlock(neighbourId, "删除后邻近段落保留。"),
        )
        val newBody = newBlocks.joinToString("\n\n") { it.text }
        val updated = seed(
            "notes-qa-carol", token, "none", "删除新版", createdAt, createdAt + 120_000L,
            noteId = old.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = old.versionId,
            revision = 2L,
            title = newTitle,
            body = newBody,
            blocks = newBlocks,
        )
        assertFrozenVersion(old, 1L, false, old.title, old.body)
        assertFrozenVersion(updated, 2L, true, newTitle, newBody, expectedBaseVersionId = old.versionId)

        awaitReadingDocument(editor, old.noteId, newTitle, newBlocks)
        compose.waitForIdle()
        try {
            compose.waitUntil(45_000) {
                compose.onAllNodes(hasTestTag("note-search-context-$neighbourId"), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(
                "删除段落并读回新版后，邻近段落没有承接原命中位置；${readingDiagnostics(editor, old.noteId)}",
                error,
            )
        }
        compose.onNodeWithTag("note-document")
            .performScrollToNode(hasTestTag("note-search-context-$neighbourId"))
        compose.onNodeWithTag("note-search-context-$neighbourId").assertIsDisplayed()
        assertTrue("原段删除后应在邻近段落显示该段已删除",
            textsUnderTag("note-search-context-$neighbourId").any { it == "该段已删除" })
        if (placedTagsWithPrefix("note-search-hit-block-").isNotEmpty()) {
            try {
                compose.waitUntil(20_000) {
                    placedTagsWithPrefix("note-search-hit-block-").isEmpty()
                }
            } catch (error: ComposeTimeoutException) {
                throw AssertionError(
                    "原段删除后旧块高亮仍被绘制，实际可绘制高亮=" +
                        "${placedTagsWithPrefix("note-search-hit-block-")}；" +
                        readingDiagnostics(editor, old.noteId, tagsWithPrefix("note-search-hit-block-")),
                    error,
                )
            }
        }
        val settledResidualHits = tagsWithPrefix("note-search-hit-block-")
        val settledPlacedHits = placedTagsWithPrefix("note-search-hit-block-")
        assertTrue(
            "原段删除后旧块高亮必须退出，实际可绘制高亮=$settledPlacedHits，语义缓存=$settledResidualHits；" +
                readingDiagnostics(editor, old.noteId, settledResidualHits),
            settledPlacedHits.isEmpty(),
        )
        assertFalse("原段删除后不得继续高亮旧块",
            settledPlacedHits.contains("note-search-hit-block-$hitBlockId"))
        assertTrue("删除更新后阅读页签必须保持预览模式",
            compose.onAllNodes(hasContentDescription("编辑笔记")).fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun localEditIsNotOverwrittenByThePublishedRevision() {
        val token = newToken("A04本机")
        val createdAt = at("2026-11-28T08:00:00Z")
        val old = seed(
            "notes-qa-carol", token, "body", "本机旧版", createdAt, createdAt,
            title = "A04本机 旧版标题", body = "旧版正文包含 $token。",
        )

        login("notes-qa-carol")
        openSearch()
        submit(token)
        awaitResults(setOf(old.noteId))
        val editor = openResult(old.noteId)
        awaitTag("note-search-hit-block-${old.blockId}")

        val localTitle = "A04本机 待同步标题"
        compose.runOnUiThread {
            editor.model.notes.update(old.noteId) { it.withTitle(localTitle) }
        }
        compose.waitUntil(20_000) {
            val notes = editor.model.notes.state.value
            val document = notes.documents[old.noteId]
            document != null && notes.savedRevisions[old.noteId] == document.revision
        }
        val localRevision = editor.model.notes.state.value.documents.getValue(old.noteId).revision
        assertTrue("本机修改必须产生新修订", localRevision > 1L)

        val intermediateTitle = "A04本机 服务中间标题"
        val intermediateBody = "服务中间正文不包含目标词。"
        val intermediate = seed(
            "notes-qa-carol", token, "none", "本机中间版", createdAt, createdAt + 90_000L,
            noteId = old.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = old.versionId,
            revision = 2L,
            title = intermediateTitle,
            body = intermediateBody,
        )
        val newTitle = "A04本机 服务新版标题"
        val newBody = "服务新版正文包含 $token。"
        val updated = seed(
            "notes-qa-carol", token, "none", "本机新版", createdAt, createdAt + 120_000L,
            noteId = old.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = intermediate.versionId,
            revision = 3L,
            title = newTitle,
            body = newBody,
        )
        assertFrozenVersion(old, 1L, false, old.title, old.body)
        assertFrozenVersion(intermediate, 2L, false, intermediateTitle, intermediateBody,
            expectedBaseVersionId = old.versionId)
        assertFrozenVersion(updated, 3L, true, newTitle, newBody,
            expectedBaseVersionId = intermediate.versionId)

        Thread.sleep(8_000)
        val document = editor.model.notes.state.value.documents.getValue(old.noteId)
        assertEquals("本机有待同步修改时不得采用服务正文", localTitle, document.title)
        assertEquals("本机待同步修订不得被服务版本覆盖", localRevision, document.revision)
    }

    @Test
    fun returningAfterPublishedChangeRefreshesBothLoadedPagesAndDropsTheOldHit() {
        val token = newToken("A04分页")
        val fillerBase = at("2026-02-01T08:00:00Z")
        val fillers = (1..20).map { index ->
            seed(
                "notes-qa-carol", token, "body", "分页$index",
                fillerBase + index.toLong() * 86_400_000L, fillerBase + index.toLong() * 86_400_000L,
            )
        }
        val oldHit = seed(
            "notes-qa-carol", token, "body", "旧命中",
            at("2026-01-01T08:00:00Z"), at("2026-01-01T08:00:00Z"),
            title = "A04分页 旧命中标题", body = "旧分页正文包含 $token。",
        )

        login("notes-qa-carol")
        openSearch()
        submit(token, sortTag = "note-fulltext-sort-RecentCreated")
        val firstPage = fillers.reversed().map { it.noteId }
        awaitResults(firstPage)
        click("note-fulltext-search-more")
        awaitResults(firstPage + oldHit.noteId)

        openResult(oldHit.noteId)
        awaitTag("note-search-hit-block-${oldHit.blockId}")

        seed(
            "notes-qa-carol", token, "none", "旧命中新版",
            at("2026-01-01T08:00:00Z"), at("2026-01-01T08:00:00Z") + 120_000L,
            noteId = oldHit.noteId,
            versionId = UUID.randomUUID().toString(),
            baseVersionId = oldHit.versionId,
            revision = 2L,
            title = "A04分页 旧命中新版标题",
            body = "新版正文已经移除目标词。",
        )
        val newHit = seed(
            "notes-qa-carol", token, "body", "新命中",
            at("2026-03-01T08:00:00Z"), at("2026-03-01T08:00:00Z"),
            title = "A04分页 新命中标题", body = "新分页正文包含 $token。",
        )

        val beforeReturn = searchCalls().size
        backToSearch()
        awaitSearch(beforeReturn, "返回后没有读回两页最新结果") {
            it.optString("q") == token && it.optInt("status") == 200
        }
        val expected = listOf(newHit.noteId) + fillers.reversed().map { it.noteId }
        awaitResults(expected)
        assertEquals("返回后必须保留两页并换入新命中", expected, resultIds())
        assertFalse("旧命中退出后不得残留", resultIds().contains(oldHit.noteId))
        assertEquals("新命中只能出现一次", 1, resultIds().count { it == newHit.noteId })
        assertEquals("分页结果身份不得重复或丢失", 20,
            fillers.count { resultIds().contains(it.noteId) })
        compose.waitUntil(20_000) { focusedQueryMatches(token) }
        assertTrue("原命中退出后应聚焦仍保留的查询词", focusedQueryMatches(token))

        val returnedPages = searchCalls().drop(beforeReturn)
            .filter { it.optString("q") == token }
            .map { it.optString("page") }
            .toSet()
        assertEquals("返回后必须重读已加载的两页", setOf("1", "2"), returnedPages)
    }

    private fun awaitServiceTotal(token: String, expected: Int) {
        val deadline = System.currentTimeMillis() + 30_000
        var actual = -1
        while (System.currentTimeMillis() < deadline) {
            val data = apiGet(
                "search",
                mapOf(
                    "q" to token,
                    "scope" to "note",
                    "match" to "all",
                    "sort" to "relevance",
                    "page" to "1",
                    "pageSize" to "20",
                ),
            )
            actual = data.optInt("totalCount", -1)
            if (actual == expected) return
            Thread.sleep(250)
        }
        throw AssertionError("服务端搜索总数未变为 $expected，实际 $actual；$token")
    }

    private fun awaitReadingDocument(
        editor: NativeNotesActivity,
        noteId: String,
        expectedTitle: String,
        expectedBlocks: List<SeedBlock>,
    ) {
        compose.waitUntil(60_000) {
            val document = editor.model.notes.state.value.documents[noteId]
            document != null && document.title == expectedTitle &&
                document.blocks.map { it.string("id") to it.string("text") } ==
                expectedBlocks.map { it.id to it.text }
        }
    }

    private fun enterPreview() {
        compose.onNodeWithTag("note-preview").performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasContentDescription("编辑笔记")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * A timeout must identify the actual residual highlight and the visible document instead
     * of only saying that a condition stayed false for a minute.
     */
    private fun readingDiagnostics(
        editor: NativeNotesActivity,
        noteId: String,
        residual: List<String> = tagsWithPrefix("note-search-hit-block-"),
    ): String {
        val document = editor.model.notes.state.value.documents[noteId]
        val blocks = document?.blocks?.map { block ->
            block.getValue("id").jsonPrimitive.content to block["kind"]?.jsonPrimitive?.content
        }
        val residualDetails = residual.associateWith { tag -> textsUnderTag(tag) }
        val preview = compose.onAllNodes(hasContentDescription("编辑笔记"))
            .fetchSemanticsNodes().isNotEmpty()
        val savedRevision = editor.model.notes.state.value.savedRevisions[noteId]
        return "残余高亮=$residual，残余文本=$residualDetails，当前标题=${document?.title}，" +
            "当前修订=${document?.revision}/$savedRevision，当前块=$blocks，" +
            "搜索目标=${editor.model.searchTarget.value}，预览页签=$preview，" +
            "选中笔记=${editor.model.selectedId.value}"
    }
}
