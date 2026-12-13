package com.pim.app.search

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.contract.SearchResult
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.ServerSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GlobalSearchViewModelStaleResetTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `failed first page reset clears visible window in view model`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val viewModel = createViewModel(context)
        val revision = "a".repeat(64)
        val conditions = GlobalSearchConditions("季度 计划")
        val oldResult = SearchResult(
            id = "n1",
            moduleName = "notes",
            snippet = "摘要 n1",
            title = "标题 n1",
            type = "note",
            url = "/native-notes?note=n1",
            domain = "note",
        )
        val oldGroup = GlobalSearchGroupState(
            domain = "note",
            label = "笔记",
            totalCount = 2,
            items = listOf(oldResult),
        )
        setState(
            viewModel,
            GlobalSearchUiState(
                query = "季度 计划",
                submittedQuery = "季度 计划",
                hasSearched = true,
                groups = listOf(oldGroup),
                items = listOf(oldResult),
                totalCount = 2,
                page = 1,
                pageSize = 20,
                totalPages = 2,
                resultSetRevision = revision,
                canLoadMore = true,
            ),
        )
        val failure = GlobalSearchFailure(
            message = "首页重查失败",
            code = "4001",
            retryable = true,
        )
        val cleared = GlobalSearchPageState(
            conditions = conditions,
            groups = emptyList(),
            items = emptyList(),
            page = 0,
            pageSize = 20,
            totalPages = 0,
            resultSetRevision = null,
        )

        invokeApply(viewModel, GlobalSearchPagerEvent.Failed(cleared, failure, page = 1))

        val state = viewModel.state.value
        assertTrue(state.groups.isEmpty())
        assertTrue(state.items.isEmpty())
        assertNull(state.resultSetRevision)
        assertFalse(state.canLoadMore)
        assertEquals(0, state.page)
        assertEquals("季度 计划", state.submittedQuery)
        assertEquals(failure, state.error)
    }

    private fun createViewModel(context: Context): GlobalSearchViewModel {
        val prefs = context.getSharedPreferences("q08-vm-auth", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val tokens = TokenManager(
            object : SecurePreferencesFactory {
                override fun open(): SharedPreferences = prefs
            },
        )
        val json = Json { ignoreUnknownKeys = true }
        val settings = ServerSettingsStore(context, tokens)
        val repository = GlobalSearchRepository(
            clients = ApiClientProvider(OkHttpClient(), json, settings),
            sessions = tokens,
            settings = settings,
            json = json,
        )
        return GlobalSearchViewModel(repository, tokens)
    }

    @Suppress("UNCHECKED_CAST")
    private fun setState(viewModel: GlobalSearchViewModel, state: GlobalSearchUiState) {
        val field = GlobalSearchViewModel::class.java.getDeclaredField("mutableState")
        field.isAccessible = true
        (field.get(viewModel) as MutableStateFlow<GlobalSearchUiState>).value = state
    }

    private fun invokeApply(viewModel: GlobalSearchViewModel, event: GlobalSearchPagerEvent) {
        val method = GlobalSearchViewModel::class.java.getDeclaredMethod(
            "apply",
            GlobalSearchPagerEvent::class.java,
        )
        method.isAccessible = true
        method.invoke(viewModel, event)
    }
}
