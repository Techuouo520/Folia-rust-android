// Isolated crash report screen and JVM/native crash capture into shareable logs.
package io.github.techuouo520.folia

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object CrashReporter {
    const val EXTRA_REPORT_PATH = "crash_report_path"
    const val EXTRA_CRASH_KIND = "crash_kind"
    private const val PREFS = "crash_reporter"
    private const val KEY_LAST_EXIT_TS = "last_exit_ts"
    private const val KEY_JVM_HANDLED_TS = "jvm_handled_ts"
    private const val KEY_PREFER_GLES_LYRICS = "prefer_gles_lyrics"

    fun shouldPreferGlesLyrics(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_PREFER_GLES_LYRICS)) {
            return prefs.getBoolean(KEY_PREFER_GLES_LYRICS, false)
        }
        // MediaTek Dimensity 9000 (mt6983 / Mali-G710) Vulkan driver SIGSEGVs on first wgpu frame.
        return Build.HARDWARE.equals("mt6983", ignoreCase = true)
    }

    fun isCrashProcess(context: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) {
            Application.getProcessName()
        } else {
            val pid = Process.myPid()
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
        }
        return name?.endsWith(":crash") == true
    }

    fun installJvmCrashHandler(app: FoliaApp) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val now = System.currentTimeMillis()
            val trace = Log.getStackTraceString(throwable)
            runCatching {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putLong(KEY_JVM_HANDLED_TS, now).commit()
            }
            runCatching { app.bridge.recordCrash("thread=${thread.name}\n$trace") }
            val report = buildReport(
                context = app,
                kind = "JVM 异常 (${throwable.javaClass.simpleName})",
                summary = "thread=${thread.name}\n$trace",
            )
            val file = writeCrashFile(app, report)
            if (file != null) {
                launchCrashScreen(app, file, "JVM 异常 (${throwable.javaClass.simpleName})")
                Process.killProcess(Process.myPid())
                System.exit(10)
            } else {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    fun checkPendingNativeCrash(app: FoliaApp) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val exits = am.getHistoricalProcessExitReasons(app.packageName, 0, 5)
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val lastSeen = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
            val jvmHandled = prefs.getLong(KEY_JVM_HANDLED_TS, 0L)
            val latest = exits.firstOrNull { info ->
                !info.processName.endsWith(":crash") &&
                    info.timestamp > lastSeen &&
                    (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        info.reason == ApplicationExitInfo.REASON_CRASH ||
                        info.reason == ApplicationExitInfo.REASON_ANR)
            } ?: return
            prefs.edit().putLong(KEY_LAST_EXIT_TS, latest.timestamp).apply()
            // Skip duplicate report if our JVM handler already presented this crash.
            if (latest.reason == ApplicationExitInfo.REASON_CRASH && kotlin.math.abs(latest.timestamp - jvmHandled) < 5000L) {
                return
            }
            val reasonLabel = when (latest.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生信号崩溃 (status=${latest.status})"
                ApplicationExitInfo.REASON_ANR -> "应用无响应 (ANR)"
                else -> "进程异常退出 (reason=${latest.reason}, status=${latest.status})"
            }
            val traceText = extractExitTrace(latest)
            val recentLog = readRecentDiagnostics(app, 30)
            if (latest.reason == ApplicationExitInfo.REASON_CRASH_NATIVE &&
                (recentLog.contains("wgpu engine") || recentLog.contains("wgpu surface") || traceText.contains("mali", ignoreCase = true))
            ) {
                prefs.edit().putBoolean(KEY_PREFER_GLES_LYRICS, true).apply()
                runCatching { app.bridge.setPreferGlesLyrics(true) }
            }
            val summary = buildString {
                appendLine("reason=$reasonLabel")
                appendLine("process=${latest.processName} pid=${latest.pid}")
                appendLine("time=${formatTime(latest.timestamp)}")
                appendLine("description=${latest.description.orEmpty()}")
                appendLine("pss_kb=${latest.pss} rss_kb=${latest.rss}")
                if (traceText.isNotBlank()) {
                    appendLine("\n--- Native / System Trace ---")
                    appendLine(traceText)
                }
            }
            runCatching { app.bridge.recordCrash(summary.take(2400)) }
            val report = buildReport(app, reasonLabel, summary)
            val file = writeCrashFile(app, report) ?: return
            launchCrashScreen(app, file, reasonLabel)
        }.onFailure {
            Log.w("FoliaCrash", "failed checking historical exit reasons", it)
        }
    }

    private fun extractExitTrace(info: ApplicationExitInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        val bytes = runCatching {
            info.traceInputStream?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (total < 192 * 1024) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                out.toByteArray()
            }
        }.getOrNull() ?: return ""
        if (bytes.isEmpty()) return ""
        // Plain-text traces (ANR or text tombstones) have mostly printable ASCII/UTF-8.
        val sample = bytes.take(512)
        val nonText = sample.count { b ->
            val u = b.toInt() and 0xFF
            u < 9 || (u in 14..31)
        }
        if (nonText < sample.size / 8) {
            return bytes.toString(Charsets.UTF_8).lines().take(80).joinToString("\n")
        }
        // Android 12+ native tombstones are protobuf; prioritize non-idle crash frames over parked threads.
        val tokens = ArrayList<String>(240)
        val cur = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 32..126) {
                cur.append(c.toChar())
            } else {
                if (cur.length >= 6) {
                    val s = cur.toString().trim()
                    if (s.any { it.isLetter() } && !s.startsWith("http")) {
                        tokens.add(s)
                    }
                }
                cur.setLength(0)
            }
        }
        val noise = listOf("ParkWithOwner", "pthread_cond_wait", "nativePollOnce", "sigwait64",
            "ProfileSaver", "ThreadPoolExecutor", "TimedWait", "Monitor::Wait", "CommonPool",
            "egl_cache_t", "SignalCatcher", "CreateCallback")
        val interesting = tokens.distinct().filter { s ->
            noise.none { s.contains(it) } && (
                s.contains("SIG") || s.contains("Folia Monet") || s.contains("libfolia_bridge") ||
                    s.contains("libGLES_mali") || s.contains("vulkan") || s.contains("mali") ||
                    s.contains("adreno") || s.contains("wgpu") || s.contains("aaudio") ||
                    s.contains("skia") || s.contains("abort") || s.contains("fault") ||
                    s.contains("iced") || s.contains("monet") || s.contains("nebbia") ||
                    s.contains(".so")
                )
        }.take(60)
        val chosen = if (interesting.isNotEmpty()) interesting else tokens.distinct().take(40)
        return chosen.joinToString("\n")
    }

    private fun buildReport(context: Context, kind: String, summary: String): String {
        val pkg = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val versionName = pkg?.versionName ?: BuildConfig.VERSION_NAME
        val versionCode = if (Build.VERSION.SDK_INT >= 28) pkg?.longVersionCode ?: BuildConfig.VERSION_CODE.toLong()
            else BuildConfig.VERSION_CODE.toLong()
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        val recentLog = readRecentDiagnostics(context, 45)
        return buildString {
            appendLine("=== Folia-rust-android Crash Report ===")
            appendLine("kind=$kind")
            appendLine("app=Folia-rust-android v$versionName ($versionCode)")
            appendLine("abi=$abi android=${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})")
            appendLine("captured_at=${formatTime(System.currentTimeMillis())}")
            appendLine("========================================")
            appendLine()
            appendLine(summary.trim())
            if (recentLog.isNotBlank()) {
                appendLine()
                appendLine("=== Recent Diagnostic Log ===")
                appendLine(recentLog)
            }
        }
    }

    private fun readRecentDiagnostics(context: Context, maxLines: Int): String {
        val logFile = File(context.cacheDir, "logs/folia-diagnostics.log")
        if (!logFile.isFile) return ""
        return runCatching {
            val lines = logFile.readLines(Charsets.UTF_8)
            lines.takeLast(maxLines).joinToString("\n")
        }.getOrDefault("")
    }

    private fun writeCrashFile(context: Context, content: String): File? = runCatching {
        val dir = File(context.cacheDir, "logs")
        dir.mkdirs()
        dir.listFiles()?.filter { it.name.startsWith("folia-crash-") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(3)
            ?.forEach { it.delete() }
        val file = File(dir, "folia-crash-${System.currentTimeMillis() / 1000L}.txt")
        file.writeText(content, Charsets.UTF_8)
        file
    }.getOrNull()

    private fun launchCrashScreen(context: Context, file: File, kind: String) {
        val intent = Intent(context, CrashActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(EXTRA_REPORT_PATH, file.absolutePath)
            putExtra(EXTRA_CRASH_KIND, kind)
        }
        context.startActivity(intent)
    }

    private fun formatTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))
}

class CrashActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val path = intent.getStringExtra(CrashReporter.EXTRA_REPORT_PATH).orEmpty()
        val kind = intent.getStringExtra(CrashReporter.EXTRA_CRASH_KIND).orEmpty().ifBlank { "未知崩溃" }
        val file = path.takeIf { it.isNotEmpty() }?.let(::File)
        val report = runCatching { file?.takeIf(File::isFile)?.readText(Charsets.UTF_8) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "未读取到崩溃日志详情。"

        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = scheme) {
                CrashReportScreen(
                    kind = kind,
                    report = report,
                    dark = dark,
                    onCopy = { copyReport(report) },
                    onShare = { shareReport(file, report) },
                    onRestart = { restartApp() },
                )
            }
        }
    }

    private fun copyReport(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Folia Crash Log", text))
    }

    private fun shareReport(file: File?, report: String) {
        val shareIntent = if (file != null && file.isFile) {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Folia 崩溃日志")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, report)
                putExtra(Intent.EXTRA_SUBJECT, "Folia 崩溃日志")
            }
        }
        startActivity(Intent.createChooser(shareIntent, "分享崩溃日志"))
    }

    private fun restartApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(intent)
        finish()
        Process.killProcess(Process.myPid())
    }
}

@Composable
private fun CrashReportScreen(
    kind: String,
    report: String,
    dark: Boolean,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onRestart: () -> Unit,
) {
    val bg = if (dark) Color(0xFF0E1015) else Color(0xFFF6F4F0)
    val cardBg = if (dark) Color(0xFF171B24) else Color(0xFFFFFFFF)
    val ink = if (dark) Color(0xFFF3F4F6) else Color(0xFF1C1917)
    val muted = ink.copy(alpha = 0.58f)
    val accent = if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800L)
            copied = false
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(bg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "杂鱼悠悠写崩溃了呢",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = ink,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFFEF4444).copy(alpha = if (dark) 0.22f else 0.12f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = kind,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (dark) Color(0xFFFCA5A5) else Color(0xFFDC2626),
                    )
                }
                Text(
                    text = "请复制或分享下方日志反馈修复",
                    fontSize = 12.sp,
                    color = muted,
                )
            }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(cardBg)
                .padding(14.dp),
        ) {
            SelectionContainer {
                Text(
                    text = report,
                    fontSize = 11.5.sp,
                    lineHeight = 17.sp,
                    fontFamily = FontFamily.Monospace,
                    color = ink.copy(alpha = 0.88f),
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                )
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CrashActionButton(
                label = if (copied) "已复制" else "复制",
                bg = ink.copy(alpha = 0.08f),
                fg = ink,
                modifier = Modifier.weight(1f),
                onClick = { onCopy(); copied = true },
            )
            CrashActionButton(
                label = "分享",
                bg = accent,
                fg = Color.White,
                modifier = Modifier.weight(1f),
                onClick = onShare,
            )
            CrashActionButton(
                label = "重启",
                bg = ink.copy(alpha = 0.08f),
                fg = ink,
                modifier = Modifier.weight(0.8f),
                onClick = onRestart,
            )
        }
    }
}

@Composable
private fun CrashActionButton(
    label: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .height(46.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = fg)
    }
}
