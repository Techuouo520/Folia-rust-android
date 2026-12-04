package io.github.techuouo520.folia

import android.content.Context
import androidx.compose.runtime.*

/** Shared by live and cached scenes; opt-in only, persisted across process restarts. */
internal class DisplaySettings(context: Context) {
    private val store=context.getSharedPreferences("display",Context.MODE_PRIVATE)
    var themeMode by mutableStateOf(store.getString("theme-mode","system")?:"system")
        private set
    fun dark(system: Boolean)=when(themeMode) {"dark"->true;"light"->false;else->system}
    fun setTheme(mode: String) {
        require(mode in setOf("system","light","dark"))
        themeMode=mode;store.edit().putString("theme-mode",mode).apply()
    }
    var hdrEnabled by mutableStateOf(store.getBoolean("hdr-enabled",false))
        private set
    fun setHdr(enabled: Boolean) {
        if(hdrEnabled==enabled) return
        hdrEnabled=enabled
        store.edit().putBoolean("hdr-enabled",enabled).apply()
    }
    var centerMusicBarEnabled by mutableStateOf(store.getBoolean("center-music-bar",false))
        private set
    fun setCenterMusicBar(enabled: Boolean) {
        if(centerMusicBarEnabled==enabled) return
        centerMusicBarEnabled=enabled
        store.edit().putBoolean("center-music-bar",enabled).apply()
    }
    var lyricsTapToHideEnabled by mutableStateOf(store.getBoolean("lyrics-tap-to-hide",true))
        private set
    fun setLyricsTapToHide(enabled: Boolean) {
        if(lyricsTapToHideEnabled==enabled) return
        lyricsTapToHideEnabled=enabled
        store.edit().putBoolean("lyrics-tap-to-hide",enabled).apply()
    }
    var lyricsAutoHideEnabled by mutableStateOf(store.getBoolean("lyrics-auto-hide",true))
        private set
    fun setLyricsAutoHide(enabled: Boolean) {
        if(lyricsAutoHideEnabled==enabled) return
        lyricsAutoHideEnabled=enabled
        store.edit().putBoolean("lyrics-auto-hide",enabled).apply()
    }
    var lyricsAutoHideSeconds by mutableIntStateOf(store.getInt("lyrics-auto-hide-sec",4).coerceIn(2,15))
        private set
    fun setLyricsAutoHideDelay(seconds: Int) {
        val clamped=seconds.coerceIn(2,15)
        if(lyricsAutoHideSeconds==clamped) return
        lyricsAutoHideSeconds=clamped
        store.edit().putInt("lyrics-auto-hide-sec",clamped).apply()
    }
}
