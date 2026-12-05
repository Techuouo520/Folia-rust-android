// Process entry: Android context first, then the Rust bridge kept for the process lifetime.
package io.github.techuouo520.folia

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.compose.runtime.*
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.bridge.PrefetchMode
import java.util.Locale

class FoliaApp : Application() {
    lateinit var bridge: FoliaBridge
        private set

    internal var appearanceVersion by mutableIntStateOf(0)

    internal var homeTab by mutableStateOf("playlists")
        private set

    internal var localScanSheetOpen by mutableStateOf(false)

    internal var libraryRevision by mutableIntStateOf(0)

    internal var renamingTrack by mutableStateOf<io.github.techuouo520.folia.bridge.LibraryTrack?>(null)

    internal var downloadingTrack by mutableStateOf<io.github.techuouo520.folia.bridge.LibraryTrack?>(null)

    internal var downloadVersion by mutableIntStateOf(0)

    @Volatile
    internal var inForeground: Boolean = true

    internal var floatingLyrics: FloatingLyricsController? = null

    internal fun selectHomeTab(tab: String) {
        if (homeTab != tab) {
            homeTab = tab
        }
        if (::bridge.isInitialized) {
            runCatching { bridge.setHomeTab(tab) }
        }
    }

    internal lateinit var displaySettings: DisplaySettings
        private set

    internal lateinit var audioEffects: io.github.techuouo520.folia.audio.AudioEffects
        private set

    internal lateinit var updateManager: UpdateManager
        private set

    private var lastPrefetchMode: PrefetchMode? = null

    override fun onCreate() {
        super.onCreate()
        if (CrashReporter.isCrashProcess(this)) return
        displaySettings=DisplaySettings(this)
        AndroidContext.nativeInit(this)
        bridge = FoliaBridge.initialize(filesDir.absolutePath, cacheDir.absolutePath)
        bridge.setPreferGlesLyrics(CrashReporter.shouldPreferGlesLyrics(this))
        CrashReporter.installJvmCrashHandler(this)
        CrashReporter.checkPendingNativeCrash(this)
        homeTab = runCatching { bridge.homeTab() }.getOrDefault("playlists")
        bridge.setSystemLocale(Locale.getDefault().toLanguageTag())
        audioEffects=io.github.techuouo520.folia.audio.AudioEffects(this,bridge) {appearanceVersion++}
        updateManager = UpdateManager(this, bridge).apply {
            cleanupOnStartup()
            maybeAutoCheckOnStartup()
        }
        observeNetworkPrefetch()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::bridge.isInitialized && shouldTrimSceneMemory(level)) {
            bridge.trimMemory()
            io.github.techuouo520.folia.spatial.DailySpatialCovers.trimShared()
        }
    }

    private fun observeNetworkPrefetch() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        fun publish(capabilities: NetworkCapabilities?) {
            val mode = when {
                manager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED ->
                    PrefetchMode.OFF
                capabilities == null || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ->
                    PrefetchMode.FULL
                else -> PrefetchMode.METERED
            }
            if (mode != lastPrefetchMode) {
                lastPrefetchMode = mode
                bridge.setPrefetchMode(mode)
            }
        }
        runCatching {
            publish(manager.getNetworkCapabilities(manager.activeNetwork))
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    publish(capabilities)
                }

                override fun onLost(network: Network) {
                    publish(manager.getNetworkCapabilities(manager.activeNetwork))
                }
            })
        }.onFailure { Log.w("Folia", "network prefetch observer unavailable", it) }
    }

    companion object {
        fun from(context: Context): FoliaApp = context.applicationContext as FoliaApp
    }
}

fun FoliaBridge.t(key: String): String = label(key)
