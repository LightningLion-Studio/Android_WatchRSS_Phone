package com.lightningstudio.watchrss.phone.viewmodel

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.account.AccountEnvironment
import com.lightningstudio.watchrss.phone.account.EncryptedAccountSessionStore
import com.lightningstudio.watchrss.phone.account.LicenseDeviceIdentity
import com.lightningstudio.watchrss.phone.account.PhoneAccountClient
import com.lightningstudio.watchrss.phone.account.PhoneAccountRepository
import com.lightningstudio.watchrss.phone.account.PhoneInstallationIdentity
import com.lightningstudio.watchrss.phone.connection.bluetooth.PhoneBluetoothSyncManager
import com.lightningstudio.watchrss.phone.data.backup.WatchRssBackupService
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneLlmTokenUsageRepository
import com.lightningstudio.watchrss.phone.data.importer.ImportedRssItem
import com.lightningstudio.watchrss.phone.data.importer.ImportedRssSource
import com.lightningstudio.watchrss.phone.data.importer.ImportedWebArticle
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetRepository
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import com.lightningstudio.watchrss.phone.data.telemetry.PhoneUsageTelemetry
import com.lightningstudio.watchrss.phone.tips.TipEventBackend
import com.lightningstudio.watchrss.phone.tips.TipId
import com.lightningstudio.watchrss.phone.tips.TipManager
import com.lightningstudio.watchrss.phone.tips.TipState
import com.lightningstudio.watchrss.phone.tips.TipStateBackend
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelImportCloudSyncTest {
    private lateinit var context: Context
    private lateinit var database: PhoneCompanionDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var bookDir: File
    private lateinit var syncTriggers: AtomicInteger
    private lateinit var viewModel: MainViewModel
    private lateinit var uiCollector: Job

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        context = ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        database = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java)
            .addCallback(PhoneCompanionDatabase.ARTICLE_PROVENANCE_CALLBACK)
            .allowMainThreadQueries()
            .build()
        bookDir = File(context.cacheDir, "vm-import-sync-test-${System.nanoTime()}").apply { mkdirs() }
        val contentStore = FileArticleContentStore(context)
        val bookStore = ImportedBookStore(database, bookDir, contentStore, "phone-test")
        val repository = PhoneCompanionRepository(
            savedItemDao = database.phoneSavedItemDao(),
            articleDao = database.phoneArticleDao(),
            rssSourceDao = database.phoneRssSourceDao(),
            deviceId = "phone-test",
            syncChangeLogDao = database.syncChangeLogDao(),
            syncPeerStateDao = database.syncPeerStateDao(),
            webArticleImporter = { url ->
                ImportedWebArticle(
                    articleId = "web-article-1",
                    url = url,
                    title = "测试网页文章",
                    siteName = "example.com",
                    excerpt = "测试摘要",
                    contentHtml = "<p>这是一篇通过链接导入的测试文章正文内容。</p>",
                    contentText = "这是一篇通过链接导入的测试文章正文内容。",
                    imageUrl = null,
                    contentHash = "hash-web-1"
                )
            },
            rssSourceImporter = { url ->
                ImportedRssSource(
                    url = url,
                    title = "测试订阅源",
                    description = "测试描述",
                    siteUrl = url,
                    imageUrl = null,
                    items = listOf(
                        ImportedRssItem(
                            url = "$url/item-1",
                            title = "订阅文章一",
                            excerpt = "摘要",
                            contentHtml = null,
                            contentText = "这是订阅源文章的正文内容。",
                            imageUrl = null,
                            guid = "$url/item-1"
                        )
                    )
                )
            },
            articleContentStore = contentStore,
            appMetaDao = database.appMetaDao(),
            books = bookStore
        )
        val noteRepository = NoteRepository(database.noteDao(), "phone-test")
        val readerPresetRepository = ReaderPresetRepository(context, database, database.readerPresetDao(), "phone-test", scope)
        val llmRepo = PhoneLlmTokenUsageRepository(database.llmTokenUsageDao())
        val bluetoothSyncManager = PhoneBluetoothSyncManager(
            context = context,
            repository = repository,
            noteRepository = noteRepository,
            readerPresetRepository = readerPresetRepository,
            llmTokenUsageRepository = llmRepo,
            deviceId = "phone-test",
            debugLog = BluetoothDebugLog(context)
        )
        val environment = AccountEnvironment()
        val installationIdentity = PhoneInstallationIdentity(context)
        val licenseDeviceIdentity = LicenseDeviceIdentity(context)
        val accountRepository = PhoneAccountRepository(
            environment = environment,
            sessionStore = EncryptedAccountSessionStore(context, prefsName = "test_account_session_${System.nanoTime()}"),
            installationIdentity = installationIdentity,
            accountClient = PhoneAccountClient(environment, licenseDeviceIdentity),
            phoneDeviceId = "phone-test"
        )
        val telemetry = PhoneUsageTelemetry(
            context = context,
            environment = environment,
            installationIdentity = installationIdentity,
            deviceId = "phone-test",
            accountRepository = accountRepository,
            appScope = scope
        )
        val backupService = WatchRssBackupService(context, database, repository, readerPresetRepository, "phone-test")
        val tipManager = TipManager(
            catalog = emptyList(),
            stateBackend = object : TipStateBackend {
                override fun loadAll(): Map<TipId, TipState> = emptyMap()
                override fun save(tipId: TipId, state: TipState) = Unit
                override fun clear() = Unit
                override fun loadDebugShowAll(): Boolean = false
                override fun saveDebugShowAll(enabled: Boolean) = Unit
            },
            eventBackend = object : TipEventBackend {
                override fun snapshot(): Map<String, Long> = emptyMap()
                override fun increment(event: String) = Unit
                override fun clear() = Unit
            }
        )
        syncTriggers = AtomicInteger(0)
        viewModel = MainViewModel(
            repository = repository,
            bluetoothSyncManager = bluetoothSyncManager,
            llmTokenUsageRepository = llmRepo,
            usageTelemetry = telemetry,
            backupService = backupService,
            tipManager = tipManager,
            onLocalContentChanged = { syncTriggers.incrementAndGet() }
        )
        uiCollector = scope.launch { viewModel.uiState.collect {} }
    }

    @After
    fun tearDown() {
        uiCollector.cancel()
        scope.cancel()
        database.close()
        bookDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private suspend fun awaitCondition(predicate: () -> Boolean) {
        withTimeout(5_000L) {
            while (!predicate()) {
                delay(20L)
            }
        }
    }

    @Test
    fun chapteredTxtNovelImportTriggersImmediateCloudSyncAfterConfirm() = runBlocking {
        val novelText = buildString {
            appendLine("第一章 初入江湖")
            appendLine("山风吹过青石阶，少年背起行囊踏上远行的道路，心中怀着未知的期待与坚定。")
            appendLine()
            appendLine("第二章 客栈夜话")
            appendLine("灯火昏黄的客栈里，几位旅人围坐火炉旁谈论着近日流传的奇闻异事与江湖传闻。")
            appendLine()
            appendLine("第三章 破晓启程")
            appendLine("晨雾尚未散去，远山已泛起微光，一行人整装待发继续向北方的古城前行。")
        }

        viewModel.importLocalContent("测试小说.txt", "text/plain", novelText.toByteArray(Charsets.UTF_8))
        awaitCondition { viewModel.uiState.value.txtChapterPrompt != null }
        assertNotNull(viewModel.uiState.value.txtChapterPrompt)
        assertEquals(0, syncTriggers.get())

        viewModel.chooseTxtChapterImport(splitIntoChapters = true)
        awaitCondition { !viewModel.uiState.value.isBusy && syncTriggers.get() >= 1 }

        assertEquals(1, syncTriggers.get())
        assertTrue(viewModel.uiState.value.message.orEmpty().contains("已导入 TXT 频道"))
    }

    @Test
    fun singleArticleTxtImportTriggersImmediateCloudSync() = runBlocking {
        val plainTxt = "这是一篇普通的单篇本地导入文本内容，没有章节标题，应直接作为单篇文章导入并立即触发云同步。"

        viewModel.importLocalContent("单篇文章.txt", "text/plain", plainTxt.toByteArray(Charsets.UTF_8))
        awaitCondition { !viewModel.uiState.value.isBusy && syncTriggers.get() >= 1 }

        assertEquals(1, syncTriggers.get())
        assertTrue(viewModel.uiState.value.message.orEmpty().contains("已导入 TXT 到导入内容"))
    }

    @Test
    fun webArticleRssSourceAndOpmlImportsTriggerImmediateCloudSync() = runBlocking {
        viewModel.updateUrlInput("https://example.com/article-1")
        viewModel.importIndependentArticle()
        awaitCondition { !viewModel.uiState.value.isBusy && syncTriggers.get() >= 1 }
        assertEquals(1, syncTriggers.get())

        viewModel.updateUrlInput("https://example.com/feed.xml")
        viewModel.addRssSource()
        awaitCondition { !viewModel.uiState.value.isBusy && syncTriggers.get() >= 2 }
        assertEquals(2, syncTriggers.get())

        val opml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <opml version="2.0">
              <body>
                <outline text="OPML Feed" title="OPML Feed" type="rss" xmlUrl="https://example.com/opml-feed.xml"/>
              </body>
            </opml>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        viewModel.importOpml(opml)
        awaitCondition { !viewModel.uiState.value.isBusy && syncTriggers.get() >= 3 }
        assertEquals(3, syncTriggers.get())
    }
}
