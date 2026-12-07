package dev.shinsou.kmp

import android.content.Context
import dev.shinsou.kmp.app.ShinsouComposition
import dev.shinsou.kmp.network.createPlatformHttpClient
import dev.shinsou.kmp.network.installConfiguredImageLoader
import dev.shinsou.kmp.plugin.browser.AndroidBrowserUserAgentProvider
import dev.shinsou.kmp.plugin.browser.AndroidPluginBrowserSessionTransport
import dev.shinsou.kmp.plugin.trust.SandboxOnlyScriptPluginRuntimeFactory
import dev.shinsou.kmp.plugin.sandbox.androidSandboxRuntimeFactory
import dev.shinsou.kmp.sync.v3.SyncDeviceInfo
import dev.shinsou.kmp.tts.AndroidTextToSpeechEngine
import dev.shinsou.kmp.ui.i18n.ShinsouStrings
import dev.shinsou.kmp.ui.i18n.shinsouStringsFor
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The app core for the whole process, not one activity. It used to be built in
 * MainActivity.onCreate and closed in onDestroy, so backing out of the app or swiping it away
 * shut the sources down mid-download. Now downloads keep running (under the download service)
 * until they finish, and a new activity reattaches to the same core.
 */
internal class AndroidAppRuntime private constructor(context: Context) {
    private val applicationContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)
    private val progressPublished = AtomicBoolean(false)

    val sharedState = AndroidSharedState.get(applicationContext)
    val repository = sharedState.repository

    /** Idle stops and LRU of the plugin sandboxes; lives as long as the process. */
    private val sandboxScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val composition: ShinsouComposition = run {
        // Coil creates its own Ktor client by default. On the Android emulator that client
        // inherits the system's stale 10.0.2.2 proxy, while the app's source client explicitly
        // bypasses it. Reuse the same configured client for images so covers follow the exact
        // networking policy used by source requests.
        val httpClient = createPlatformHttpClient()
        installConfiguredImageLoader(httpClient) {
            add(dev.shinsou.kmp.network.AndroidAvifDecoder.Factory())
        }
        val pluginStore = AndroidPluginKeyValueStore(applicationContext)
        val syncSecrets = AndroidSyncSecretStore(pluginStore)
        ShinsouComposition(
            repository = repository,
            httpClient = httpClient,
            pluginKeyValueStore = pluginStore,
            syncSecrets = syncSecrets,
            syncRefreshHttpClient = dev.shinsou.kmp.network.createRefreshHttpClient(),
            // Counts the time the device is asleep too (System.nanoTime does not on Android).
            syncMonotonicMillis = { android.os.SystemClock.elapsedRealtime() },
            fileSystem = sharedState.fileSystem,
            // ADR-0002 §10.1: every package runs in an isolated process
            // of its own (S2).
            runtimeFactory = SandboxOnlyScriptPluginRuntimeFactory(
                androidSandboxRuntimeFactory(applicationContext, sandboxScope),
            ),
            autoBackupService = sharedState.autoBackups,
            contentInfrastructure = sharedState.contentInfrastructure,
            syncPasskeyAuthenticator = AndroidPasskeyAuthenticator,
            // Outside Auto Backup and device transfer (ADR-0015 §11.14.6): two restored devices never share an id.
            syncInstallationIds = dev.shinsou.kmp.sync.v3.SyncInstallationStore(syncSecrets, AndroidLegacyInstallationSource(syncSecrets, applicationContext.noBackupFilesDir)),
            platformTextToSpeechEngine = AndroidTextToSpeechEngine(applicationContext),
            offlineTranslation = dev.shinsou.kmp.translation.OfflineTranslationPlatform(
                engine = dev.shinsou.kmp.translation.AndroidOfflineTranslationEngine(),
                // Outside Android's backup: models are large and can be downloaded again.
                modelDirectory = java.io.File(applicationContext.noBackupFilesDir, "translation-models").absolutePath,
                memory = dev.shinsou.kmp.translation.AndroidTranslationMemoryGuard(applicationContext),
            ),
            mangaPlatform = dev.shinsou.kmp.manga.AndroidMangaPlatform.create(applicationContext),
            shuYueMigrationSecretStore = AndroidShuYueMigrationSecretStore(applicationContext),
            pluginBrowserSessionTransport = AndroidPluginBrowserSessionTransport(applicationContext),
            platformBrowserUserAgentProvider = AndroidBrowserUserAgentProvider(applicationContext),
            syncDeviceInfo = SyncDeviceInfo(
                defaultName = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android",
                platform = "android",
                appVersion = ANDROID_APP_VERSION,
            ),
        )
    }

    fun strings(): ShinsouStrings {
        val preference = repository.snapshot.value.settings.general.languagePreference
        val tag = preference
            ?.takeUnless { it.equals("system", ignoreCase = true) }
            ?: Locale.getDefault().toLanguageTag()
        return shinsouStringsFor(tag)
    }

    /** Starts the core once per process; later activities only reattach. */
    suspend fun start() {
        if (progressPublished.compareAndSet(false, true)) {
            AndroidBackgroundDownloads.systemStop = {
                val stoppedRun = AndroidBackgroundDownloads.currentRun()
                scope.launch {
                    composition.backgroundDownloads.suspendForSystem(
                        stillApplies = { AndroidBackgroundDownloads.currentRun() == stoppedRun },
                    )
                }
            }
            scope.launch {
                composition.backgroundDownloads.status
                    .collect { progress -> AndroidBackgroundDownloads.publish(applicationContext, progress, strings()) }
            }
            AndroidLocalWork.attach(applicationContext, scope) { strings() }
        }
        if (!started.compareAndSet(false, true)) return
        try {
            composition.start()
        } catch (error: Throwable) {
            // Let the next activity try again instead of leaving the core unstarted for good.
            started.set(false)
            throw error
        }
    }

    companion object {
        @Volatile
        private var instance: AndroidAppRuntime? = null

        fun get(context: Context): AndroidAppRuntime = instance ?: synchronized(this) {
            instance ?: AndroidAppRuntime(context).also { instance = it }
        }
    }
}
