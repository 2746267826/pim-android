package com.pim.app.ui.settings

import com.pim.app.files.FilesFailure
import com.pim.app.files.FilesListPage
import com.pim.app.files.FilesLoader
import com.pim.app.files.FilesRequestException
import com.pim.app.files.testProvider
import com.pim.core.contract.FileItemDto
import com.pim.core.contract.FileProviderDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DataSourcesViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `provider load failure can be retried without network`() = runTest(dispatcher) {
        val providers = listOf(
            testProvider(name = "maria@example.com"),
            testProvider(id = "google-account", name = "Drive account", provider = "google", isDefault = false),
        )
        val loader = OneFailureThenSuccessLoader(providers)
        val viewModel = DataSourcesViewModel(loader)
        viewModel.refresh()

        advanceUntilIdle()
        assertFalse(viewModel.state.value.isLoading)
        assertEquals("服务暂不可用", viewModel.state.value.failure?.message)
        assertEquals(1, loader.providerCalls)

        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(providers, viewModel.state.value.providers)
        assertNull(viewModel.state.value.failure)
        assertFalse(viewModel.state.value.isLoading)
        assertEquals(2, loader.providerCalls)
    }

    @Test
    fun `account or server scope change discards a late provider response`() = runTest(dispatcher) {
        val response = CompletableDeferred<List<FileProviderDto>>()
        val loader = BlockingProviderLoader(response)
        var scope = DataSourcesSessionScope("server-a", 1, "owner-a", "session-a", 1)
        val viewModel = DataSourcesViewModel(loader) { scope }

        viewModel.refresh()
        dispatcher.scheduler.runCurrent()
        scope = DataSourcesSessionScope("server-b", 2, "owner-b", "session-b", 2)
        response.complete(listOf(testProvider(name = "new-account@example.com")))
        advanceUntilIdle()

        assertEquals(emptyList<FileProviderDto>(), viewModel.state.value.providers)
        assertEquals("账号或服务器已切换，请刷新数据来源", viewModel.state.value.failure?.message)
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `scope change followed by refresh failure clears previously loaded providers`() = runTest(dispatcher) {
        val existingProviders = listOf(testProvider(name = "previous-account@example.com"))
        val loader = SecondRequestFailureLoader(existingProviders, "切换后的账号服务暂不可用")
        var scope = DataSourcesSessionScope("server-a", 1, "owner-a", "session-a", 1)
        val viewModel = DataSourcesViewModel(loader) { scope }

        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(existingProviders, viewModel.state.value.providers)

        scope = DataSourcesSessionScope("server-b", 2, "owner-b", "session-b", 2)
        viewModel.refresh()
        assertTrue(viewModel.state.value.isLoading)
        assertEquals(emptyList<FileProviderDto>(), viewModel.state.value.providers)
        advanceUntilIdle()

        assertEquals(emptyList<FileProviderDto>(), viewModel.state.value.providers)
        assertEquals("切换后的账号服务暂不可用", viewModel.state.value.failure?.message)
        assertFalse(viewModel.state.value.isLoading)
        assertEquals(2, loader.providerCalls)
    }

    @Test
    fun `refresh before queued session change handles failed scope transition without stale providers`() =
        runTest(dispatcher) {
            val existingProviders = listOf(testProvider(name = "previous-account@example.com"))
            val loader = SecondRequestFailureLoader(existingProviders, "切换后的账号服务暂不可用")
            val sessionChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            var scope = DataSourcesSessionScope("server-a", 1, "owner-a", "session-a", 1)
            val viewModel = DataSourcesViewModel(loader, { scope }, sessionChanges)

            viewModel.refresh()
            advanceUntilIdle()
            assertEquals(existingProviders, viewModel.state.value.providers)

            scope = DataSourcesSessionScope("server-b", 2, "owner-b", "session-b", 2)
            assertTrue(sessionChanges.tryEmit(Unit))
            viewModel.refresh()

            assertTrue(viewModel.state.value.isLoading)
            assertEquals(emptyList<FileProviderDto>(), viewModel.state.value.providers)
            advanceUntilIdle()

            assertEquals(emptyList<FileProviderDto>(), viewModel.state.value.providers)
            assertEquals("切换后的账号服务暂不可用", viewModel.state.value.failure?.message)
            assertFalse(viewModel.state.value.isLoading)
            assertEquals(2, loader.providerCalls)
        }

    @Test
    fun `same scope refresh failure retains previously loaded providers`() = runTest(dispatcher) {
        val existingProviders = listOf(testProvider(name = "current-account@example.com"))
        val loader = SecondRequestFailureLoader(existingProviders, "当前账号服务暂不可用")
        val scope = DataSourcesSessionScope("server-a", 1, "owner-a", "session-a", 1)
        val viewModel = DataSourcesViewModel(loader) { scope }

        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(existingProviders, viewModel.state.value.providers)

        viewModel.refresh()
        assertTrue(viewModel.state.value.isLoading)
        assertEquals(existingProviders, viewModel.state.value.providers)
        advanceUntilIdle()

        assertEquals(existingProviders, viewModel.state.value.providers)
        assertEquals("当前账号服务暂不可用", viewModel.state.value.failure?.message)
        assertFalse(viewModel.state.value.isLoading)
        assertEquals(2, loader.providerCalls)
    }

    @Test
    fun `providers are not queried without a server-bound authenticated account`() = runTest(dispatcher) {
        val loader = OneFailureThenSuccessLoader(emptyList())
        val viewModel = DataSourcesViewModel(loader) { null }

        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(0, loader.providerCalls)
        assertEquals("请先登录当前服务器，再查看数据来源", viewModel.state.value.failure?.message)
        assertFalse(viewModel.state.value.isLoading)
    }

    private class OneFailureThenSuccessLoader(
        private val providers: List<FileProviderDto>,
    ) : FilesLoader {
        var providerCalls: Int = 0
            private set

        override suspend fun providers(): List<FileProviderDto> {
            providerCalls++
            if (providerCalls == 1) {
                throw FilesRequestException(FilesFailure("服务暂不可用", httpStatus = 503))
            }
            return providers
        }

        override suspend fun list(
            providerId: String?,
            path: String,
            folderId: String?,
            page: Int,
            pageSize: Int,
        ): FilesListPage = error("The settings view model only reads provider metadata")

        override suspend fun search(
            query: String,
            providerId: String?,
            page: Int,
            pageSize: Int,
        ): List<FileItemDto> = error("The settings view model only reads provider metadata")

        override suspend fun item(id: String): FileItemDto =
            error("The settings view model only reads provider metadata")

        override suspend fun downloadUrl(id: String): String =
            error("The settings view model only reads provider metadata")

        override suspend fun text(id: String): Pair<String, Boolean> =
            error("The settings view model only reads provider metadata")
    }

    private class BlockingProviderLoader(
        private val response: CompletableDeferred<List<FileProviderDto>>,
    ) : FilesLoader {
        override suspend fun providers(): List<FileProviderDto> = response.await()

        override suspend fun list(
            providerId: String?, path: String, folderId: String?, page: Int, pageSize: Int,
        ): FilesListPage = error("The settings view model only reads provider metadata")

        override suspend fun search(
            query: String, providerId: String?, page: Int, pageSize: Int,
        ): List<FileItemDto> = error("The settings view model only reads provider metadata")

        override suspend fun item(id: String): FileItemDto = error("The settings view model only reads provider metadata")
        override suspend fun downloadUrl(id: String): String = error("The settings view model only reads provider metadata")
        override suspend fun text(id: String): Pair<String, Boolean> = error("The settings view model only reads provider metadata")
    }

    private class SecondRequestFailureLoader(
        private val initialProviders: List<FileProviderDto>,
        private val failureMessage: String,
    ) : FilesLoader {
        var providerCalls: Int = 0
            private set

        override suspend fun providers(): List<FileProviderDto> {
            providerCalls++
            if (providerCalls == 1) return initialProviders
            throw FilesRequestException(FilesFailure(failureMessage, httpStatus = 503))
        }

        override suspend fun list(
            providerId: String?, path: String, folderId: String?, page: Int, pageSize: Int,
        ): FilesListPage = error("The settings view model only reads provider metadata")

        override suspend fun search(
            query: String, providerId: String?, page: Int, pageSize: Int,
        ): List<FileItemDto> = error("The settings view model only reads provider metadata")

        override suspend fun item(id: String): FileItemDto = error("The settings view model only reads provider metadata")
        override suspend fun downloadUrl(id: String): String = error("The settings view model only reads provider metadata")
        override suspend fun text(id: String): Pair<String, Boolean> = error("The settings view model only reads provider metadata")
    }
}
