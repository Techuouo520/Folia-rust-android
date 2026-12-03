// Signed update preferences, 24h background auto-check, startup cleanup, and FileProvider APK install.
package io.github.techuouo520.folia

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import io.github.techuouo520.folia.bridge.DiagnosticLogStats
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.bridge.UpdateChannel
import io.github.techuouo520.folia.bridge.UpdatePhase
import io.github.techuouo520.folia.bridge.UpdateSnapshot
import io.github.techuouo520.folia.bridge.UpdateSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

private const val UPDATE_PREFS = "folia-update"
private const val KEY_SOURCE = "source"
private const val KEY_CHANNEL = "channel"
private const val KEY_AUTO_CHECK = "auto_check"
private const val KEY_LAST_CHECK_SECS = "last_check_secs"
private const val KEY_SKIPPED_VERSION = "skipped_version"
private const val AUTO_CHECK_INTERVAL_SECS = 24L * 60L * 60L

internal class UpdateManager(private val appContext: Context, private val bridge: FoliaBridge) {
    private val prefs = appContext.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var source by mutableStateOf(loadSource())
        private set

    var channel by mutableStateOf(loadChannel())
        private set

    var autoCheckEnabled by mutableStateOf(prefs.getBoolean(KEY_AUTO_CHECK, true))
        private set

    var skippedVersion by mutableStateOf(prefs.getString(KEY_SKIPPED_VERSION, "").orEmpty())
        private set

    var lastCheckManual by mutableStateOf(false)
        private set

    var installNotice by mutableStateOf<String?>(null)
        private set

    val currentVersion: String get() = BuildConfig.VERSION_NAME

    val primaryAbi: String
        get() = Build.SUPPORTED_ABIS.firstOrNull()?.ifBlank { "arm64-v8a" } ?: "arm64-v8a"

    val platformTargetLabel: String
        get() = when (primaryAbi.lowercase(Locale.ROOT)) {
            "arm64-v8a" -> "android-arm64"
            "armeabi-v7a" -> "android-armv7"
            "x86_64" -> "android-x86_64"
            "x86" -> "android-x86"
            else -> "android-universal"
        }

    fun setUpdateSource(next: UpdateSource) {
        if (source == next) return
        source = next
        prefs.edit().putString(KEY_SOURCE, if (next == UpdateSource.GITHUB) "github" else "official").apply()
    }

    fun setUpdateChannel(next: UpdateChannel) {
        if (channel == next) return
        channel = next
        installNotice = null
        prefs.edit().putString(KEY_CHANNEL, if (next == UpdateChannel.BETA) "beta" else "stable").apply()
        bridge.resetUpdateState()
    }

    fun setAutoCheck(enabled: Boolean) {
        if (autoCheckEnabled == enabled) return
        autoCheckEnabled = enabled
        prefs.edit().putBoolean(KEY_AUTO_CHECK, enabled).apply()
    }

    fun skipVersion(version: String) {
        if (version.isBlank()) return
        skippedVersion = version
        lastCheckManual = false
        prefs.edit().putString(KEY_SKIPPED_VERSION, version).apply()
    }

    fun isSkippedForCurrentView(snapshot: UpdateSnapshot): Boolean {
        if (lastCheckManual) return false
        return snapshot.phase == UpdatePhase.AVAILABLE &&
            snapshot.version.isNotBlank() &&
            snapshot.version == skippedVersion
    }

    fun cleanupOnStartup() {
        scope.launch {
            runCatching { bridge.cleanupOldUpdates(currentVersion) }
        }
    }

    fun maybeAutoCheckOnStartup() {
        if (!autoCheckEnabled) return
        val nowSecs = System.currentTimeMillis() / 1000L
        val lastSecs = prefs.getLong(KEY_LAST_CHECK_SECS, 0L)
        if (nowSecs - lastSecs < AUTO_CHECK_INTERVAL_SECS) return
        prefs.edit().putLong(KEY_LAST_CHECK_SECS, nowSecs).apply()
        checkNow(manual = false)
    }

    fun checkNow(manual: Boolean) {
        lastCheckManual = manual
        installNotice = null
        val locale = Locale.getDefault().toLanguageTag()
        if (manual) {
            prefs.edit().putLong(KEY_LAST_CHECK_SECS, System.currentTimeMillis() / 1000L).apply()
        }
        bridge.beginUpdateCheck(source, channel, currentVersion, primaryAbi, locale)
    }

    fun downloadNow() {
        installNotice = null
        bridge.beginUpdateDownload()
    }

    fun snapshot(): UpdateSnapshot = bridge.updateSnapshot()

    fun installApk(context: Context, apkPath: String) {
        val file = File(apkPath)
        if (!file.isFile) {
            installNotice = "安装包文件不存在，请重新下载"
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            installNotice = "请先授予「安装未知应用」权限，授权后返回点击立即安装"
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(permIntent) }
            return
        }
        installNotice = null
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            installNotice = "无法启动系统安装器"
        }
    }

    fun openExternalUrl(context: Context, url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun diagnosticLogStats(): DiagnosticLogStats = bridge.diagnosticLogStats()

    fun setDiagnosticLogging(enabled: Boolean) {
        bridge.setDiagnosticLogging(enabled)
    }

    fun clearDiagnosticLog() {
        bridge.clearDiagnosticLog()
    }

    fun exportDiagnosticLog(context: Context): String? {
        val header = buildString {
            appendLine("app=Folia-rust-android v$currentVersion (${BuildConfig.VERSION_CODE})")
            appendLine("abi=$primaryAbi target=$platformTargetLabel")
            appendLine("android=${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("update_channel=$channel update_source=$source")
        }
        val path = runCatching { bridge.exportDiagnosticLog(header) }.getOrElse {
            return "导出日志失败: ${it.message ?: "未知错误"}"
        }
        val file = File(path)
        if (!file.isFile) {
            return "导出文件生成失败"
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Folia-rust-android 诊断日志")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(share, "导出诊断日志").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(chooser)
            null
        }.getOrElse { "无法打开系统分享面板" }
    }

    private fun loadSource(): UpdateSource =
        if (prefs.getString(KEY_SOURCE, "official") == "github") UpdateSource.GITHUB else UpdateSource.OFFICIAL

    private fun loadChannel(): UpdateChannel =
        if (prefs.getString(KEY_CHANNEL, "stable") == "beta") UpdateChannel.BETA else UpdateChannel.STABLE
}
