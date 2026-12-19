package com.whale.ailock

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

// ═══════════════════════════════════════════════════════════
// 画质档位
// ═══════════════════════════════════════════════════════════

enum class QualityPreset(val label: String) {
    LOW("低画质"),
    HIGH("高画质")
}

data class Thresholds(
    val confThres: Float,
    val diffThreshold: Int,
    val minBlocks: Int,
    val maxAreaRatio: Float,
    val aiInterval: Int,
    val yEndRatio: Float
)

object QualityProfiles {
    val LOW = Thresholds(
        confThres = 0.22f,
        diffThreshold = 24,
        minBlocks = 8,
        maxAreaRatio = 0.20f,
        aiInterval = 2,
        yEndRatio = 0.78f
    )
    val HIGH = Thresholds(
        confThres = 0.40f,
        diffThreshold = 42,
        minBlocks = 28,
        maxAreaRatio = 0.12f,
        aiInterval = 3,
        yEndRatio = 0.75f
    )

    fun of(p: QualityPreset): Thresholds = when (p) {
        QualityPreset.LOW -> LOW
        QualityPreset.HIGH -> HIGH
    }
}

object QualityStore {
    private const val PREF = "ailock_quality"
    private const val KEY = "preset"

    fun save(ctx: Context, p: QualityPreset) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY, p.name).apply()
    }

    fun load(ctx: Context): QualityPreset? {
        val s = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return null
        return try { QualityPreset.valueOf(s) } catch (_: Exception) { null }
    }
}

// ═══════════════════════════════════════════════════════════
// Config
// ═══════════════════════════════════════════════════════════

data class Config(
    val modelPath: String = "enemy.onnx",
    val inputSize: Int = 640,
    val iouThres: Float = 0.45f,
    val targetClasses: IntArray = intArrayOf(0),

    val quality: QualityPreset = QualityPreset.LOW,
    val confThres: Float = QualityProfiles.LOW.confThres,

    val maxAge: Int = 15,
    val minHits: Int = 2,
    val trackIouThres: Float = 0.3f,
    val latencyMs: Int = 45,
    val smoothing: Float = 0.35f,
    val maxStepPx: Float = 60f,

    // 设计初衷：只显示，不自动点击。Root 仅用于辅助稳定检测与隐藏特征。
    val aimEnabled: Boolean = false,

    val showOverlay: Boolean = true,
    val injectMode: InjectMode = InjectMode.ROOT_EVDEV,
    val touchDevice: String = "",
    val forceEmulator: Boolean = false,

    val downSample: Int = 4,
    val diffThreshold: Int = QualityProfiles.LOW.diffThreshold,
    val minBlocks: Int = QualityProfiles.LOW.minBlocks,
    val maxAreaRatio: Float = QualityProfiles.LOW.maxAreaRatio,
    val yEndRatio: Float = QualityProfiles.LOW.yEndRatio,

    val useAI: Boolean = true,
    val aiInterval: Int = QualityProfiles.LOW.aiInterval
) {
    enum class InjectMode { ROOT_EVDEV, ROOT_INPUT_CMD, NONE }

    fun withQuality(p: QualityPreset): Config {
        val t = QualityProfiles.of(p)
        return copy(
            quality = p,
            confThres = t.confThres,
            diffThreshold = t.diffThreshold,
            minBlocks = t.minBlocks,
            maxAreaRatio = t.maxAreaRatio,
            yEndRatio = t.yEndRatio,
            aiInterval = t.aiInterval
        )
    }
}

// ═══════════════════════════════════════════════════════════
// LiabilityStore
// ═══════════════════════════════════════════════════════════

object LiabilityStore {
    private const val PREF = "ailock_liability"
    private const val KEY = "agreed"

    const val TEXT = "本人已自动同意并承担起封号风险，如果有任何财产损失由本人承担"

    fun hasAgreed(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY, false)

    fun setAgreed(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY, true).apply()
    }
}

// ═══════════════════════════════════════════════════════════
// AntiBan & AppScanner
// ═══════════════════════════════════════════════════════════

object AntiBan {
    fun isEmulator(): Boolean {
        val s = listOf(Build.BRAND, Build.MODEL, Build.HARDWARE, Build.PRODUCT)
            .joinToString(" ").lowercase()
        val suspects = listOf(
            "generic", "sdk", "google_sdk", "emulator", "vbox",
            "genymotion", "nox", "bluestacks", "ldplayer", "mumu", "qemu"
        )
        return suspects.any { s.contains(it) }
    }

    fun randomizedStep(base: Float, jitterRatio: Float = 0.25f): Float {
        val j = base * jitterRatio
        return base + Random.nextDouble(-j.toDouble(), j.toDouble()).toFloat()
    }

    fun foregroundPackage(ctx: Context): String? = try {
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 60_000, now)
            ?.maxByOrNull { it.lastTimeUsed }?.packageName
    } catch (e: Exception) { null }

    fun hasUsageAccess(ctx: Context): Boolean = try {
        val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        appOps.checkOpNoThrow(
            "android:get_usage_stats", Process.myUid(), ctx.packageName
        ) == AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) { false }
}

data class AppEntry(
    val pkg: String,
    val label: String,
    val icon: Drawable?,
    val system: Boolean
)

object AppScanner {
    fun list(ctx: Context): List<AppEntry> {
        val pm = ctx.packageManager
        val self = ctx.packageName
        return pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .asSequence().filter { it.packageName != self }
            .map {
                val sys = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                AppEntry(
                    it.packageName,
                    pm.getApplicationLabel(it).toString(),
                    try { pm.getApplicationIcon(it) } catch (e: Exception) { null },
                    sys
                )
            }
            .sortedWith(compareBy<AppEntry> { it.system }.thenBy { it.label })
            .toList()
    }
}

// ═══════════════════════════════════════════════════════════
// RootHardener
// ═══════════════════════════════════════════════════════════

object RootHardener {
    data class Result(val success: Boolean, val log: List<String>)

    private fun shell(cmd: String): Pair<Int, String> {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText().trim()
            val code = p.waitFor()
            code to out
        } catch (e: Exception) {
            -1 to (e.message ?: "unknown")
        }
    }

    fun hasRoot(): Boolean {
        val (code, _) = shell("id")
        return code == 0
    }

    fun harden(selfPkg: String, targetPkg: String?): Result {
        val log = ArrayList<String>()
        if (!hasRoot()) {
            log.add("未检测到 Root 权限，加固未执行")
            return Result(false, log)
        }

        log.add("magisk deny add $selfPkg -> " +
                shell("magisk --denylist add $selfPkg").second.ifBlank { "ok" })

        if (!targetPkg.isNullOrBlank()) {
            log.add("magisk deny add $targetPkg -> " +
                    shell("magisk --denylist add $targetPkg").second.ifBlank { "ok" })
        }

        shell("magisk --denylist enable")
        shell("logcat -c")
        shell("settings put global adb_enabled 0")
        shell("echo 0 > /proc/sys/kernel/yama/ptrace_scope")
        shell("settings put secure immersive_mode_confirmations confirmed")
        shell("settings put global app_usage_stats_enabled 0")

        log.add("加固完成（建议重启目标应用后生效）")
        return Result(true, log)
    }

    // 自动写入无障碍开启状态（需要 Root）。无 Root 时只能走手动设置。
    fun enableAccessibility(ctx: Context): Result {
        val log = ArrayList<String>()
        if (!hasRoot()) {
            log.add("未检测到 Root 权限，无法自动开启")
            return Result(false, log)
        }

        val comp = "${ctx.packageName}/com.whale.ailock.AILockAccessibilityService"
        val curRaw = shell("settings get secure enabled_accessibility_services").second.trim()
        val cur = if (curRaw == "null") "" else curRaw

        val newList = when {
            cur.isBlank() -> comp
            cur.split(':').any { it == comp } -> cur
            else -> "$cur:$comp"
        }

        val put1 = shell("settings put secure enabled_accessibility_services '$newList'")
        log.add("enabled_accessibility_services = $newList")
        if (put1.first != 0) log.add("写入失败：${put1.second}")

        val put2 = shell("settings put secure accessibility_enabled 1")
        if (put2.first != 0) log.add("accessibility_enabled 写入失败：${put2.second}")

        log.add("已尝试开启，请返回无障碍设置确认状态")
        return Result(true, log)
    }
}

// ═══════════════════════════════════════════════════════════
// AccessibilityService
// ═══════════════════════════════════════════════════════════

class AILockAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var foregroundPackage: String? = null
        @Volatile var connected: Boolean = false

        fun isEnabled(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val hit = enabled.split(':').any {
                it.contains(ctx.packageName) && it.contains("AILockAccessibilityService")
            }
            if (hit) return true
            return try {
                val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
                am.getEnabledAccessibilityServiceList(-1).any {
                    it.resolveInfo?.serviceInfo?.packageName == ctx.packageName
                }
            } catch (e: Exception) { false }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrBlank()) foregroundPackage = pkg
        }
    }

    override fun onInterrupt() { connected = false }

    override fun onDestroy() {
        connected = false
        foregroundPackage = null
        super.onDestroy()
    }
}

// ═══════════════════════════════════════════════════════════
// Detection
// ═══════════════════════════════════════════════════════════

data class Detection(
    val x1: Float, val y1: Float, val x2: Float, val y2: Float,
    val conf: Float, val cls: Int
)

// ═══════════════════════════════════════════════════════════
// YoloDetector
// ═══════════════════════════════════════════════════════════

class YoloDetector(
    assets: AssetManager,
    modelPath: String,
    private val inputSize: Int,
    private val confThres: Float,
    private val iouThres: Float,
    private val classFilter: IntArray?
) {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var inputName: String = ""

    val available: Boolean get() = session != null

    init {
        val modelBytes = try {
            assets.open(modelPath).readBytes()
        } catch (e: Exception) {
            Log.e("YoloDetector", "模型文件读取失败", e)
            null
        }

        if (modelBytes != null) {
            try {
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(4)
                    try { addNnapi() } catch (_: Throwable) {}
                }
                session = env.createSession(modelBytes, opts)
            } catch (e: Exception) {
                Log.e("YoloDetector", "NNAPI 初始化失败，回退 CPU", e)
                try {
                    val cpuOpts = OrtSession.SessionOptions().apply {
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        setIntraOpNumThreads(4)
                    }
                    session = env.createSession(modelBytes, cpuOpts)
                } catch (e2: Exception) {
                    Log.e("YoloDetector", "CPU 初始化也失败", e2)
                    session = null
                }
            }
        }

        inputName = try {
            session?.inputNames?.iterator()?.next() ?: ""
        } catch (e: Exception) { "" }
    }

    fun detect(bmp: Bitmap): List<Detection> {
        val s = session ?: return emptyList()
        return try {
            val scale = inputSize.toFloat() / maxOf(bmp.width, bmp.height)
            val nw = (bmp.width * scale).toInt().coerceAtLeast(1)
            val nh = (bmp.height * scale).toInt().coerceAtLeast(1)
            val dx = (inputSize - nw) / 2f
            val dy = (inputSize - nh) / 2f

            val needScale = nw != bmp.width || nh != bmp.height
            val scaled = if (needScale) Bitmap.createScaledBitmap(bmp, nw, nh, true) else bmp

            val buf = FloatArray(3 * inputSize * inputSize)
            val px = IntArray(nw * nh)
            scaled.getPixels(px, 0, nw, 0, 0, nw, nh)
            if (needScale) scaled.recycle()

            val padVal = 114f / 255f
            java.util.Arrays.fill(buf, padVal)
            val idxG = inputSize * inputSize
            val idxB = 2 * inputSize * inputSize
            val offX = dx.toInt()
            val offY = dy.toInt()
            for (y in 0 until nh) {
                var dst = (offY + y) * inputSize + offX
                var src = y * nw
                for (x in 0 until nw) {
                    val c = px[src + x]
                    buf[dst] = ((c shr 16) and 0xFF) / 255f
                    buf[idxG + dst] = ((c shr 8) and 0xFF) / 255f
                    buf[idxB + dst] = (c and 0xFF) / 255f
                    dst++
                }
            }

            val tensor = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(buf),
                longArrayOf(1, 3, inputSize.toLong(), inputSize.toLong())
            )
            val result = s.run(mapOf(inputName to tensor))
            val raw = (result[0].value as Array<*>)[0] as Array<FloatArray>
            val out = if (raw.size > 84 && raw[0].size <= 84) {
                val n = raw.size
                val rows = raw[0].size
                val t = Array(rows) { FloatArray(n) }
                for (i in 0 until n) for (j in 0 until rows) t[j][i] = raw[i][j]
                t
            } else raw

            val dets = postprocess(out, scale, dx, dy, bmp.width, bmp.height)
            tensor.close()
            result.close()
            dets
        } catch (e: Exception) {
            Log.e("YoloDetector", "推理失败", e)
            emptyList()
        }
    }

    private fun postprocess(
        out: Array<FloatArray>, scale: Float, dx: Float, dy: Float,
        W: Int, H: Int
    ): List<Detection> {
        val nc = out.size - 4
        val n = out[0].size
        val boxes = ArrayList<Detection>(n)
        for (i in 0 until n) {
            var best = -1f
            var bestCls = 0
            for (c in 0 until nc) {
                val v = out[4 + c][i]
                if (v > best) { best = v; bestCls = c }
            }
            if (best < confThres) continue
            if (classFilter != null && classFilter.none { it == bestCls }) continue
            val cx = out[0][i]; val cy = out[1][i]
            val w = out[2][i]; val h = out[3][i]
            val x1 = (cx - w / 2 - dx) / scale
            val y1 = (cy - h / 2 - dy) / scale
            val x2 = (cx + w / 2 - dx) / scale
            val y2 = (cy + h / 2 - dy) / scale
            if (x2 < 0 || y2 < 0 || x1 > W || y1 > H) continue
            boxes.add(Detection(x1, y1, x2, y2, best, bestCls))
        }
        return nms(boxes, iouThres)
    }

    private fun nms(boxes: List<Detection>, thr: Float): List<Detection> {
        val sorted = boxes.sortedByDescending { it.conf }.toMutableList()
        val keep = ArrayList<Detection>()
        while (sorted.isNotEmpty()) {
            val a = sorted.removeAt(0)
            keep.add(a)
            sorted.removeAll { b -> b.cls == a.cls && iou(a, b) > thr }
        }
        return keep
    }

    private fun iou(a: Detection, b: Detection): Float {
        val xx1 = maxOf(a.x1, b.x1); val yy1 = maxOf(a.y1, b.y1)
        val xx2 = minOf(a.x2, b.x2); val yy2 = minOf(a.y2, b.y2)
        val w = maxOf(0f, xx2 - xx1); val h = maxOf(0f, yy2 - yy1)
        val inter = w * h
        val ua = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (ua <= 0) 0f else inter / ua
    }
}

// ═══════════════════════════════════════════════════════════
// FrameDiffDetector
// ═══════════════════════════════════════════════════════════

class FrameDiffDetector(
    private val downSample: Int = 4,
    private val diffThreshold: Int = 28,
    private val minBlocks: Int = 10,
    private val maxAreaRatio: Float = 0.25f,
    private val yStartRatio: Float = 0.10f,
    private val yEndRatio: Float = 0.78f
) {
    private var prevGray: IntArray? = null
    private var prevGray2: IntArray? = null
    private var gridW = 0
    private var gridH = 0

    fun reset() {
        prevGray = null; prevGray2 = null
        gridW = 0; gridH = 0
    }

    fun detect(bmp: Bitmap): List<Detection> {
        val w = bmp.width / downSample
        val h = bmp.height / downSample
        if (w <= 0 || h <= 0) return emptyList()

        if (gridW != w || gridH != h) {
            gridW = w; gridH = h
            prevGray = null; prevGray2 = null
        }

        val needScale = (w != bmp.width || h != bmp.height)
        val small = if (needScale) Bitmap.createScaledBitmap(bmp, w, h, false) else bmp
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (needScale) small.recycle()

        val gray = IntArray(w * h)
        for (i in 0 until w * h) {
            val c = pixels[i]
            gray[i] = (((c shr 16) and 0xFF) * 77 +
                    ((c shr 8) and 0xFF) * 150 +
                    (c and 0xFF) * 29) shr 8
        }

        val prev = prevGray
        if (prev == null) {
            prevGray = gray
            return emptyList()
        }
        val prev2 = prevGray2

        val mask = BooleanArray(w * h)
        val yStart = (h * yStartRatio).toInt().coerceAtLeast(1)
        val yEnd = (h * yEndRatio).toInt().coerceAtMost(h - 1)
        for (y in yStart until yEnd) {
            val row = y * w
            for (x in 0 until w) {
                val i = row + x
                val d1 = abs(gray[i] - prev[i])
                val d2 = if (prev2 != null) abs(gray[i] - prev2[i]) else 0
                if (d1 > diffThreshold || d2 > diffThreshold + 10) mask[i] = true
            }
        }

        val dilated = BooleanArray(w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                if (mask[i]) {
                    dilated[i] = true
                    dilated[i - 1] = true
                    dilated[i + 1] = true
                    dilated[i - w] = true
                    dilated[i + w] = true
                }
            }
        }

        val visited = BooleanArray(w * h)
        val queue = IntArray(w * h)
        val dets = ArrayList<Detection>()
        val maxBlocks = (w * h * maxAreaRatio).toInt()

        for (start in 0 until w * h) {
            if (!dilated[start] || visited[start]) continue

            var head = 0; var tail = 0
            queue[tail++] = start; visited[start] = true

            var minX = w; var minY = h; var maxX = 0; var maxY = 0
            var count = 0

            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % w; val cy = cur / w
                count++
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                if (cx > 0 && !visited[cur - 1] && dilated[cur - 1]) {
                    visited[cur - 1] = true; queue[tail++] = cur - 1
                }
                if (cx < w - 1 && !visited[cur + 1] && dilated[cur + 1]) {
                    visited[cur + 1] = true; queue[tail++] = cur + 1
                }
                if (cy > 0 && !visited[cur - w] && dilated[cur - w]) {
                    visited[cur - w] = true; queue[tail++] = cur - w
                }
                if (cy < h - 1 && !visited[cur + w] && dilated[cur + w]) {
                    visited[cur + w] = true; queue[tail++] = cur + w
                }
            }

            if (count < minBlocks || count > maxBlocks) continue

            val bw = maxX - minX + 1; val bh = maxY - minY + 1
            val aspect = bw.toFloat() / bh.coerceAtLeast(1).toFloat()
            if (aspect < 0.18f || aspect > 5.5f) continue

            dets.add(Detection(
                (minX * downSample).toFloat(),
                (minY * downSample).toFloat(),
                ((maxX + 1) * downSample).toFloat(),
                ((maxY + 1) * downSample).toFloat(),
                1.0f, 0
            ))
        }

        prevGray2 = prevGray
        prevGray = gray
        return dets
    }
}

// ═══════════════════════════════════════════════════════════
// Fusion
// ═══════════════════════════════════════════════════════════

object Fusion {
    fun combine(
        yoloDets: List<Detection>,
        diffDets: List<Detection>,
        maxTracks: Int = 10
    ): List<Detection> {
        val out = ArrayList<Detection>()
        out.addAll(yoloDets)

        for (d in diffDets) {
            val overlap = yoloDets.any { iou(d, it) > 0.2f }
            if (!overlap) out.add(d.copy(conf = 0.4f, cls = 1))
        }
        return out.sortedByDescending { it.conf }.take(maxTracks)
    }

    private fun iou(a: Detection, b: Detection): Float {
        val xx1 = maxOf(a.x1, b.x1); val yy1 = maxOf(a.y1, b.y1)
        val xx2 = minOf(a.x2, b.x2); val yy2 = minOf(a.y2, b.y2)
        val w = maxOf(0f, xx2 - xx1); val h = maxOf(0f, yy2 - yy1)
        val inter = w * h
        val ua = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (ua <= 0) 0f else inter / ua
    }
}

// ═══════════════════════════════════════════════════════════
// Kalman8 + Track + SortTracker
// ═══════════════════════════════════════════════════════════

class Kalman8 {
    val x = DoubleArray(8)
    val P = Array(8) { DoubleArray(8) }
    private val F = Array(8) { DoubleArray(8) }
    private val H = Array(4) { DoubleArray(8) }
    private val R = Array(4) { DoubleArray(4) }
    private val Q = Array(8) { DoubleArray(8) }

    init {
        for (i in 0 until 4) {
            F[i][i] = 1.0; F[i][i + 4] = 1.0
            H[i][i] = 1.0; R[i][i] = 1.0
            Q[i][i] = 0.01; P[i][i] = 10.0
        }
        for (i in 4 until 8) Q[i][i] = 0.01
    }

    fun init(z: DoubleArray) {
        for (i in 0 until 4) x[i] = z[i]
        for (i in 4 until 8) x[i] = 0.0
    }

    fun predict() {
        val nx = DoubleArray(8)
        for (i in 0 until 8) {
            var s = 0.0
            for (j in 0 until 8) s += F[i][j] * x[j]
            nx[i] = s
        }
        nx.copyInto(x)
        val FP = matMul(F, P)
        val FPFT = matMulT(FP, F)
        for (i in 0 until 8) for (j in 0 until 8) P[i][j] = FPFT[i][j] + Q[i][j]
    }

    fun update(z: DoubleArray) {
        val y = DoubleArray(4)
        for (i in 0 until 4) {
            var s = 0.0
            for (j in 0 until 8) s += H[i][j] * x[j]
            y[i] = z[i] - s
        }
        val HP = matMul(H, P)
        val S = Array(4) { DoubleArray(4) }
        for (i in 0 until 4) for (j in 0 until 4) {
            var s = 0.0
            for (k in 0 until 8) s += HP[i][k] * H[j][k]
            S[i][j] = s + R[i][j]
        }
        val Sinv = invert4(S)
        val PHT = Array(8) { DoubleArray(4) }
        for (i in 0 until 8) for (j in 0 until 4) {
            var s = 0.0
            for (k in 0 until 8) s += P[i][k] * H[j][k]
            PHT[i][j] = s
        }
        val K = Array(8) { DoubleArray(4) }
        for (i in 0 until 8) for (j in 0 until 4) {
            var s = 0.0
            for (k in 0 until 4) s += PHT[i][k] * Sinv[k][j]
            K[i][j] = s
        }
        for (i in 0 until 8) {
            var s = 0.0
            for (j in 0 until 4) s += K[i][j] * y[j]
            x[i] += s
        }
        val KH = Array(8) { DoubleArray(8) }
        for (i in 0 until 8) for (j in 0 until 8) {
            var s = 0.0
            for (k in 0 until 4) s += K[i][k] * H[k][j]
            KH[i][j] = s
        }
        val IKH = Array(8) { DoubleArray(8) }
        for (i in 0 until 8) for (j in 0 until 8) {
            IKH[i][j] = (if (i == j) 1.0 else 0.0) - KH[i][j]
        }
        val newP = matMul(IKH, P)
        for (i in 0 until 8) for (j in 0 until 8) P[i][j] = newP[i][j]
    }

    private fun matMul(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> {
        val n = a.size; val m = b[0].size; val k = b.size
        val c = Array(n) { DoubleArray(m) }
        for (i in 0 until n) for (j in 0 until m) {
            var s = 0.0
            for (t in 0 until k) s += a[i][t] * b[t][j]
            c[i][j] = s
        }
        return c
    }

    private fun matMulT(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> {
        val n = a.size; val m = b.size
        val c = Array(n) { DoubleArray(m) }
        for (i in 0 until n) for (j in 0 until m) {
            var s = 0.0
            for (t in 0 until a[0].size) s += a[i][t] * b[j][t]
            c[i][j] = s
        }
        return c
    }

    private fun invert4(m: Array<DoubleArray>): Array<DoubleArray> {
        val a = Array(4) { r ->
            DoubleArray(8) { c ->
                if (c < 4) m[r][c] else if (c - 4 == r) 1.0 else 0.0
            }
        }
        for (col in 0 until 4) {
            var piv = col
            for (r in col + 1 until 4) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            if (piv != col) { val t = a[piv]; a[piv] = a[col]; a[col] = t }
            val d = a[col][col]
            if (abs(d) < 1e-12) return Array(4) { r ->
                DoubleArray(4) { c -> if (r == c) 1.0 else 0.0 }
            }
            for (c in 0 until 8) a[col][c] /= d
            for (r in 0 until 4) {
                if (r == col) continue
                val f = a[r][col]
                if (f == 0.0) continue
                for (c in 0 until 8) a[r][c] -= f * a[col][c]
            }
        }
        val out = Array(4) { DoubleArray(4) }
        for (i in 0 until 4) for (j in 0 until 4) out[i][j] = a[i][j + 4]
        return out
    }
}

class Track(val id: Int, det: Detection) {
    val kf = Kalman8().apply {
        init(doubleArrayOf(cx(det), cy(det), (det.x2 - det.x1).toDouble(), (det.y2 - det.y1).toDouble()))
    }
    var hits = 1; var age = 0; var timeSinceUpdate = 0
    var conf: Float = det.conf; var cls: Int = det.cls

    fun predict() { kf.predict(); age++; timeSinceUpdate++ }

    fun update(det: Detection) {
        kf.update(doubleArrayOf(cx(det), cy(det), (det.x2 - det.x1).toDouble(), (det.y2 - det.y1).toDouble()))
        hits++; timeSinceUpdate = 0; conf = det.conf; cls = det.cls
    }

    fun toDetection(): Detection {
        val cx = kf.x[0]; val cy = kf.x[1]; val w = kf.x[2]; val h = kf.x[3]
        return Detection(
            (cx - w / 2).toFloat(), (cy - h / 2).toFloat(),
            (cx + w / 2).toFloat(), (cy + h / 2).toFloat(),
            conf, cls
        )
    }

    fun futureCenter(dt: Double, fps: Double): Pair<Float, Float> {
        val frames = dt * fps
        val cx = kf.x[0] + kf.x[4] * frames
        val cy = kf.x[1] + kf.x[5] * frames
        return cx.toFloat() to cy.toFloat()
    }

    companion object {
        fun cx(d: Detection) = (d.x1 + d.x2) / 2.0
        fun cy(d: Detection) = (d.y1 + d.y2) / 2.0
    }
}

class SortTracker(
    private val maxAge: Int,
    private val minHits: Int,
    private val iouThres: Float
) {
    private val tracks = ArrayList<Track>()
    private var nextId = 1

    fun update(dets: List<Detection>): List<Track> {
        for (t in tracks) t.predict()
        val matched = associate(dets)
        val usedDet = BooleanArray(dets.size)
        val usedTrk = BooleanArray(tracks.size)
        for ((di, ti) in matched) {
            tracks[ti].update(dets[di]); usedDet[di] = true; usedTrk[ti] = true
        }
        for (i in dets.indices) if (!usedDet[i]) tracks.add(Track(nextId++, dets[i]))
        val it = tracks.iterator()
        while (it.hasNext()) if (it.next().timeSinceUpdate > maxAge) it.remove()
        return tracks.filter { it.timeSinceUpdate == 0 && (it.hits >= minHits || it.age < minHits) }
    }

    private fun associate(dets: List<Detection>): List<Pair<Int, Int>> {
        if (dets.isEmpty() || tracks.isEmpty()) return emptyList()
        val n = dets.size; val m = tracks.size
        val iou = Array(n) { DoubleArray(m) }
        for (i in 0 until n) for (j in 0 until m)
            iou[i][j] = iou(dets[i], tracks[j].toDetection()).toDouble()
        val usedD = BooleanArray(n)
        val usedT = BooleanArray(m)
        val res = ArrayList<Pair<Int, Int>>()
        while (true) {
            var best = -1.0; var bi = -1; var bj = -1
            for (i in 0 until n) if (!usedD[i]) for (j in 0 until m) if (!usedT[j])
                if (iou[i][j] > best) { best = iou[i][j]; bi = i; bj = j }
            if (best < iouThres) break
            res.add(bi to bj); usedD[bi] = true; usedT[bj] = true
        }
        return res
    }

    private fun iou(a: Detection, b: Detection): Float {
        val xx1 = maxOf(a.x1, b.x1); val yy1 = maxOf(a.y1, b.y1)
        val xx2 = minOf(a.x2, b.x2); val yy2 = minOf(a.y2, b.y2)
        val w = maxOf(0f, xx2 - xx1); val h = maxOf(0f, yy2 - yy1)
        val inter = w * h
        val ua = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (ua <= 0) 0f else inter / ua
    }
}

// ═══════════════════════════════════════════════════════════
// RootTouchInjector（保留，但默认不启用）
// ═══════════════════════════════════════════════════════════

class RootTouchInjector(
    private val devicePath: String,
    private val maxX: Int,
    private val maxY: Int
) {
    companion object {
        private const val EV_SYN = 0
        private const val EV_ABS = 3
        private const val SYN_REPORT = 0
        private const val ABS_MT_SLOT = 0x2f
        private const val ABS_MT_TOUCH_MAJOR = 0x30
        private const val ABS_MT_POSITION_X = 0x35
        private const val ABS_MT_POSITION_Y = 0x36
        private const val ABS_MT_TRACKING_ID = 0x39
        private const val EVENT_SIZE = 24

        fun autoDetect(): String? = null

        fun readAxisRange(dev: String): Pair<Int, Int>? = try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "getevent -p $dev"))
            val txt = p.inputStream.bufferedReader().readText()
            val x = Regex("ABS_MT_POSITION_X\\s*\\(0035\\).*?max\\s+(\\d+)")
                .find(txt)?.groupValues?.get(1)?.toInt()
            val y = Regex("ABS_MT_POSITION_Y\\s*\\(0036\\).*?max\\s+(\\d+)")
                .find(txt)?.groupValues?.get(1)?.toInt()
            if (x != null && y != null) x to y else null
        } catch (e: Exception) { null }
    }

    private var out: FileOutputStream? = null
    private var trackingId = 0

    fun init(): Boolean = try {
        Runtime.getRuntime().exec(arrayOf("su", "-c", "chmod 666 $devicePath")).waitFor()
        out = FileOutputStream(devicePath); true
    } catch (e: Exception) { false }

    private fun writeEvent(type: Int, code: Int, value: Int) {
        val buf = ByteBuffer.allocate(EVENT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val t = System.nanoTime()
        buf.putLong(t / 1_000_000_000L)
        buf.putLong((t % 1_000_000_000L) / 1000L)
        buf.putShort(type.toShort())
        buf.putShort(code.toShort())
        buf.putInt(value)
        out?.write(buf.array())
    }

    private fun mapX(x: Float, screenW: Int): Int = (x / screenW * maxX).toInt().coerceIn(0, maxX)
    private fun mapY(y: Float, screenH: Int): Int = (y / screenH * maxY).toInt().coerceIn(0, maxY)

    fun down(x: Float, y: Float, screenW: Int, screenH: Int) {
        trackingId++
        writeEvent(EV_ABS, ABS_MT_SLOT, 0)
        writeEvent(EV_ABS, ABS_MT_TRACKING_ID, trackingId)
        writeEvent(EV_ABS, ABS_MT_POSITION_X, mapX(x, screenW))
        writeEvent(EV_ABS, ABS_MT_POSITION_Y, mapY(y, screenH))
        writeEvent(EV_ABS, ABS_MT_TOUCH_MAJOR, 4)
        writeEvent(EV_SYN, SYN_REPORT, 0)
    }

    fun move(x: Float, y: Float, screenW: Int, screenH: Int) {
        writeEvent(EV_ABS, ABS_MT_SLOT, 0)
        writeEvent(EV_ABS, ABS_MT_POSITION_X, mapX(x, screenW))
        writeEvent(EV_ABS, ABS_MT_POSITION_Y, mapY(y, screenH))
        writeEvent(EV_SYN, SYN_REPORT, 0)
    }

    fun up() {
        writeEvent(EV_ABS, ABS_MT_SLOT, 0)
        writeEvent(EV_ABS, ABS_MT_TRACKING_ID, -1)
        writeEvent(EV_SYN, SYN_REPORT, 0)
    }

    fun close() {
        try { out?.close() } catch (_: Exception) {}
        out = null
    }
}

// ═══════════════════════════════════════════════════════════
// OverlayView
// ═══════════════════════════════════════════════════════════

class OverlayView(context: Context) : View(context) {
    companion object {
        const val MAX_COUNT = 10
        private const val LINE_GAP = 46f
        private const val BADGE_H = 34f
        private const val BADGE_PAD = 12f
    }

    private val boxPaint = Paint().apply {
        style = Paint.Style.STROKE; strokeWidth = 2f
        color = Color.argb(180, 0, 255, 120); isAntiAlias = true
    }
    private val targetPaint = Paint().apply {
        style = Paint.Style.STROKE; strokeWidth = 3.5f
        color = Color.RED; isAntiAlias = true
    }
    private val linePaint = Paint().apply {
        style = Paint.Style.STROKE; strokeWidth = 2f
        color = Color.argb(200, 0, 255, 120); isAntiAlias = true
    }
    private val targetLinePaint = Paint().apply {
        style = Paint.Style.STROKE; strokeWidth = 2.5f
        color = Color.RED; isAntiAlias = true
    }
    private val dotPaint = Paint().apply {
        style = Paint.Style.FILL; color = Color.RED; isAntiAlias = true
    }
    private val badgeBg = Paint().apply {
        style = Paint.Style.FILL; color = Color.argb(170, 0, 0, 0); isAntiAlias = true
    }
    private val badgeBgTarget = Paint().apply {
        style = Paint.Style.FILL; color = Color.argb(210, 200, 0, 0); isAntiAlias = true
    }
    private val badgeText = Paint().apply {
        color = Color.WHITE; textSize = 22f; isAntiAlias = true; textAlign = Paint.Align.CENTER
    }
    private val hudPaint = Paint().apply {
        color = Color.YELLOW; textSize = 30f; isAntiAlias = true
    }
    private val aiPaint = Paint().apply {
        color = Color.CYAN; textSize = 22f; isAntiAlias = true
    }
    private val capPaint = Paint().apply {
        color = Color.GREEN; textSize = 22f; isAntiAlias = true
    }

    @Volatile private var dets: List<Detection> = emptyList()
    @Volatile private var target: Detection? = null
    @Volatile private var futureX = 0f
    @Volatile private var futureY = 0f
    @Volatile private var fps = 0f
    @Volatile private var count = 0
    @Volatile private var aiReady = false
    @Volatile private var yoloHits = 0
    @Volatile private var diffHits = 0
    @Volatile private var capFrames = 0L

    private val tmpRect = RectF()

    fun submit(
        d: List<Detection>, t: Detection?, fx: Float, fy: Float,
        f: Float, total: Int, aiReady: Boolean = false,
        yoloHits: Int = 0, diffHits: Int = 0
    ) {
        dets = d; target = t; futureX = fx; futureY = fy
        fps = f; count = total
        this.aiReady = aiReady
        this.yoloHits = yoloHits
        this.diffHits = diffHits
        postInvalidate()
    }

    fun updateCapFrames(n: Long) {
        capFrames = n
        postInvalidate()
    }

    private fun countLabel(n: Int): String =
        if (n > MAX_COUNT) "${MAX_COUNT}+" else n.toString()

    private fun sameBox(a: Detection, b: Detection?): Boolean {
        if (b == null) return false
        return abs(a.x1 - b.x1) < 1f && abs(a.y1 - b.y1) < 1f &&
                abs(a.x2 - b.x2) < 1f && abs(a.y2 - b.y2) < 1f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val label = countLabel(count)
        val tgt = target

        canvas.drawText("人数 ${countLabel(count)}", 20f, 44f, hudPaint)
        val showFps = if (fps.isFinite() && fps > 0f) fps.toInt() else 0
        canvas.drawText("$showFps FPS", 20f, 82f, hudPaint)

        val aiTag = if (aiReady) "AI:ON($yoloHits/帧差$diffHits)" else "AI:OFF(帧差$diffHits)"
        canvas.drawText(aiTag, 20f, 118f, aiPaint)
        canvas.drawText("采集 $capFrames", 20f, 154f, capPaint)

        for (d in dets) {
            val isTarget = sameBox(d, tgt)
            val isAiConfirmed = d.cls == 0
            val frame = when {
                isTarget -> targetPaint
                isAiConfirmed -> targetPaint
                else -> boxPaint
            }
            val line = if (isTarget || isAiConfirmed) targetLinePaint else linePaint
            canvas.drawRect(d.x1, d.y1, d.x2, d.y2, frame)
            val topCx = (d.x1 + d.x2) / 2f
            val lineTop = d.y1 - LINE_GAP
            canvas.drawLine(topCx, d.y1, topCx, lineTop, line)
            drawBadge(canvas, topCx, lineTop, label, isTarget || isAiConfirmed)
        }
        if (tgt != null) canvas.drawCircle(futureX, futureY, 6f, dotPaint)
    }

    private fun drawBadge(
        canvas: Canvas, cx: Float, bottomY: Float,
        text: String, isTarget: Boolean
    ) {
        val w = badgeText.measureText(text) + BADGE_PAD * 2
        val h = BADGE_H
        val left = cx - w / 2
        val top = bottomY - h
        tmpRect.set(left, top, left + w, top + h)
        canvas.drawRoundRect(tmpRect, 8f, 8f, if (isTarget) badgeBgTarget else badgeBg)
        val baseline = top + h / 2 + badgeText.textSize * 0.35f
        canvas.drawText(text, cx, baseline, badgeText)
    }
}

// ═══════════════════════════════════════════════════════════
// LockEngine
// ═══════════════════════════════════════════════════════════

object LockEngine {
    private const val MAX_TRACKS = 10

    @Volatile private var running = false
    @Volatile private var appCtx: Context? = null
    @Volatile private var targetPkg: String? = null
    @Volatile private var gateOk = false

    private var cfg = Config()
    private var frameDiff: FrameDiffDetector? = null
    private var yolo: YoloDetector? = null
    private var tracker: SortTracker? = null
    private var injector: RootTouchInjector? = null
    private var overlay: OverlayView? = null
    private var wm: WindowManager? = null

    private var lastTimeNs = 0L
    private var lastGateCheck = 0L
    private var fpsSmooth = 0f
    private var touched = false
    private var screenW = 0
    private var screenH = 0
    private var centerX = 0f
    private var centerY = 0f

    private var frameCounter = 0
    private var lastYoloDets: List<Detection> = emptyList()
    private var lastYoloAtFrame = -9999

    @Volatile private var totalFrames = 0L

    @Synchronized
    fun prepare(ctx: Context) {
        appCtx = ctx.applicationContext
        if (frameDiff == null) {
            frameDiff = FrameDiffDetector(
                downSample = cfg.downSample,
                diffThreshold = cfg.diffThreshold,
                minBlocks = cfg.minBlocks,
                maxAreaRatio = cfg.maxAreaRatio,
                yEndRatio = cfg.yEndRatio
            )
        }
        if (tracker == null) {
            tracker = SortTracker(cfg.maxAge, cfg.minHits, cfg.trackIouThres)
        }
        if (yolo == null && cfg.useAI) {
            yolo = try {
                YoloDetector(
                    ctx.assets, cfg.modelPath, cfg.inputSize,
                    cfg.confThres, cfg.iouThres, cfg.targetClasses
                )
            } catch (e: Exception) {
                Log.e("LockEngine", "YOLO 初始化失败", e)
                null
            }
        }
    }

    @Synchronized
    fun init(ctx: Context, cfg: Config) {
        appCtx = ctx.applicationContext
        this.cfg = cfg

        tracker = SortTracker(cfg.maxAge, cfg.minHits, cfg.trackIouThres)
        frameDiff = FrameDiffDetector(
            downSample = cfg.downSample,
            diffThreshold = cfg.diffThreshold,
            minBlocks = cfg.minBlocks,
            maxAreaRatio = cfg.maxAreaRatio,
            yEndRatio = cfg.yEndRatio
        )

        yolo = if (cfg.useAI) {
            YoloDetector(
                ctx.assets, cfg.modelPath, cfg.inputSize,
                cfg.confThres, cfg.iouThres, cfg.targetClasses
            ).also { y ->
                if (!y.available) {
                    try {
                        Toast.makeText(ctx, "模型加载失败，已降级为纯帧差追踪", Toast.LENGTH_LONG).show()
                    } catch (_: Exception) {}
                }
            }
        } else null

        // 默认 aimEnabled=false，不初始化触摸注入器；只显示方框。
        if (cfg.aimEnabled && (!AntiBan.isEmulator() || cfg.forceEmulator)) {
            val dev = if (cfg.touchDevice.isNotBlank()) cfg.touchDevice
            else RootTouchInjector.autoDetect()
            if (dev != null && cfg.injectMode == Config.InjectMode.ROOT_EVDEV) {
                val range = RootTouchInjector.readAxisRange(dev) ?: (0 to 0)
                if (range.first > 0) {
                    injector = RootTouchInjector(dev, range.first, range.second)
                    if (!injector!!.init()) injector = null
                }
            }
        }

        wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ensureOverlay(ctx)
    }

    @Synchronized
    fun ensureOverlay(ctx: Context) {
        if (overlay != null) return
        if (!Settings.canDrawOverlays(ctx)) return

        val windowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = OverlayView(ctx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        try {
            windowManager.addView(v, lp)
            wm = windowManager
            overlay = v
            v.submit(emptyList(), null, 0f, 0f, 0f, 0, false, 0, 0)
            v.updateCapFrames(0L)
        } catch (e: Exception) {
            try {
                Toast.makeText(ctx, "悬浮窗添加失败，请检查悬浮窗权限", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }
    }

    fun setTargetPackage(pkg: String?) {
        targetPkg = pkg
        gateOk = false
    }

    fun targetPackage(): String? = targetPkg

    @Synchronized
    fun onFrame(bmp: Bitmap, w: Int, h: Int) {
        totalFrames++
        overlay?.updateCapFrames(totalFrames)

        val ctx = appCtx ?: return

        if (frameDiff == null || tracker == null) {
            prepare(ctx)
        }

        if (!running) {
            running = true
            screenW = w; screenH = h
            centerX = w / 2f; centerY = h / 2f
            lastTimeNs = System.nanoTime()
        }

        val fd = frameDiff ?: return
        val trk = tracker ?: return

        val now = System.nanoTime()
        val dt = (now - lastTimeNs) / 1e9
        lastTimeNs = now
        if (dt > 0) {
            val inst = (1 / dt).toFloat()
            fpsSmooth = if (fpsSmooth == 0f) inst else fpsSmooth * 0.9f + inst * 0.1f
        }

        val nowMs = System.currentTimeMillis()
        if (nowMs - lastGateCheck > Random.nextInt(400, 801)) {
            lastGateCheck = nowMs
            val fg = AILockAccessibilityService.foregroundPackage
                ?: AntiBan.foregroundPackage(ctx)
            gateOk = targetPkg == null || fg == targetPkg || fg == null
        }
        if (!gateOk) {
            if (cfg.showOverlay) overlay?.submit(
                emptyList(), null, 0f, 0f, fpsSmooth, 0,
                yolo?.available == true, 0, 0
            )
            return
        }

        frameCounter++
        val diffDets = fd.detect(bmp)

        val y = yolo
        val aiReady = y?.available == true
        if (aiReady && (frameCounter - lastYoloAtFrame) >= cfg.aiInterval) {
            lastYoloDets = y!!.detect(bmp)
            lastYoloAtFrame = frameCounter
        }

        val combined = if (aiReady) {
            Fusion.combine(lastYoloDets, diffDets, MAX_TRACKS)
        } else {
            diffDets.sortedByDescending { it.conf }.take(MAX_TRACKS)
                .map { it.copy(conf = 0.5f, cls = 1) }
        }

        val raw = combined.size
        val tracks = trk.update(combined)

        var target: Track? = null
        var best = Float.MAX_VALUE
        for (t in tracks) {
            val td = t.toDetection()
            val cx = (td.x1 + td.x2) / 2f
            val cy = (td.y1 + td.y2) / 2f
            val dist = hypot(cx - centerX, cy - centerY)
            if (dist > 900f) continue
            val score = if (t.cls == 0) dist * 0.6f else dist
            if (score < best) { best = score; target = t }
        }

        var fx = 0f
        var fy = 0f
        if (target != null) {
            val (tx, ty) = target.futureCenter(cfg.latencyMs / 1000.0, fpsSmooth.toDouble())
            fx = tx; fy = ty
            // 只有显式开启 aimEnabled 才会走触摸注入；默认 false，仅显示。
            if (cfg.aimEnabled && injector != null) aimStep(fx, fy)
        }

        if (cfg.showOverlay) {
            val yoloHits = combined.count { it.cls == 0 }
            val diffHits = combined.size - yoloHits
            overlay?.submit(
                combined, target?.toDetection(), fx, fy, fpsSmooth, raw,
                aiReady, yoloHits, diffHits
            )
        }
    }

    private fun aimStep(tx: Float, ty: Float) {
        val dx = tx - centerX
        val dy = ty - centerY
        if (abs(dx) < 2 && abs(dy) < 2) {
            if (touched) { injector?.up(); touched = false }
            return
        }
        val sx = AntiBan.randomizedStep(dx.coerceIn(-cfg.maxStepPx, cfg.maxStepPx))
        val sy = AntiBan.randomizedStep(dy.coerceIn(-cfg.maxStepPx, cfg.maxStepPx))
        val ax = centerX + sx * cfg.smoothing
        val ay = centerY + sy * cfg.smoothing
        val inj = injector ?: return
        if (!touched) { inj.down(ax, ay, screenW, screenH); touched = true }
        else inj.move(ax, ay, screenW, screenH)
    }

    fun stop() {
        running = false
        if (touched) { injector?.up(); touched = false }
        injector?.close(); injector = null
        frameDiff?.reset(); frameDiff = null
        tracker = null
        lastYoloDets = emptyList()
        lastYoloAtFrame = -9999
        frameCounter = 0
        totalFrames = 0L
        overlay?.updateCapFrames(0L)
        overlay?.submit(emptyList(), null, 0f, 0f, 0f, 0, false, 0, 0)
    }
}

// ═══════════════════════════════════════════════════════════
// ScreenCaptureService
// ═══════════════════════════════════════════════════════════

class ScreenCaptureService : Service() {
    companion object {
        const val ACTION_START = "ailock.start"
        const val ACTION_STOP = "ailock.stop"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CH_ID = "sys_service"

        @Volatile var isRunning: Boolean = false
            private set
    }

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var reusableBitmap: Bitmap? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                try { startForeground(1, buildNotification()) } catch (_: Exception) {}
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (data != null) startProjection(code, data)
            }
            ACTION_STOP -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startProjection(code: Int, data: Intent) {
        try {
            val mgr = getSystemService(MediaProjectionManager::class.java)
            val mp = mgr.getMediaProjection(code, data) ?: return
            projection = mp

            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { super.onStop(); stopSelf() }
            }, null)

            LockEngine.prepare(applicationContext)
            LockEngine.ensureOverlay(applicationContext)

            val wm = getSystemService(WindowManager::class.java)
            val metrics = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            val w = metrics.widthPixels
            val h = metrics.heightPixels
            val dpi = metrics.densityDpi

            reusableBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            thread = HandlerThread("cap").also { it.start() }
            handler = Handler(thread!!.looper)

            val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
            reader = ir
            ir.setOnImageAvailableListener({ r ->
                val image = try { r.acquireLatestImage() } catch (_: Exception) { null }
                    ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = if (plane.pixelStride > 0) plane.pixelStride else 4
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * w

                    if (rowPadding <= 0) {
                        reusableBitmap?.let { bmp ->
                            bmp.copyPixelsFromBuffer(buffer)
                            LockEngine.onFrame(bmp, w, h)
                        }
                    } else {
                        val paddedWidth = w + rowPadding / pixelStride
                        val padded = Bitmap.createBitmap(paddedWidth, h, Bitmap.Config.ARGB_8888)
                        padded.copyPixelsFromBuffer(buffer)
                        val cropped = Bitmap.createBitmap(padded, 0, 0, w, h)
                        padded.recycle()
                        LockEngine.onFrame(cropped, w, h)
                        cropped.recycle()
                    }
                } catch (e: Exception) {
                    Log.e("AILockCap", "frame copy failed: ${e.message}")
                } finally { image.close() }
            }, handler)

            val vdName = "vd_" + Random.nextInt(1000, 10000)
            vd = mp.createVirtualDisplay(
                vdName, w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                ir.surface, null, handler
            )
            isRunning = true
        } catch (e: Exception) {
            isRunning = false
            try {
                Toast.makeText(this, "屏幕共享启动失败：${e.message}", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(
                NotificationChannel(CH_ID, "系统服务", NotificationManager.IMPORTANCE_LOW)
            )
        return Notification.Builder(this, CH_ID)
            .setContentTitle("系统服务运行中")
            .setContentText("点按可停止")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
    }

    override fun onDestroy() {
        isRunning = false
        reader?.close(); reader = null
        vd?.release(); vd = null
        projection?.stop(); projection = null
        thread?.quitSafely(); thread = null
        LockEngine.stop()
        super.onDestroy()
    }
}

// ═══════════════════════════════════════════════════════════
// MainActivity
// ═══════════════════════════════════════════════════════════

class MainActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private var currentPage = 0
    private val REQUEST_CODE_CAPTURE = 1001

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_DATA, data)
                }
                try {
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
                    else startService(intent)
                    toast("屏幕捕获已授权")
                    renderPage2()
                } catch (e: Exception) {
                    toast("启动服务失败，请重试: ${e.message}")
                }
            } else {
                toast("屏幕捕获被拒绝，无法继续")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
            setBackgroundColor(Color.parseColor("#0E1116"))
        }
        setContentView(root)
        renderPage0()
    }

    override fun onResume() {
        super.onResume()
        if (currentPage == 2) renderPage2()
    }

    private fun renderPage0() {
        currentPage = 0
        root.removeAllViews()
        root.addView(title("使用前必读"))
        root.addView(subtitle("本应用用于屏幕分析。使用本应用可能导致游戏账号被永久封禁，风险完全由使用者承担。继续前请完整阅读下列条款。"))

        val body = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setPadding(0, dp(12), 0, dp(12))
        }
        body.addView(TextView(this).apply {
            text = RISK_TERMS
            setTextColor(Color.parseColor("#B8C2CC"))
            textSize = 14f
            setLineSpacing(0f, 1.35f)
        })
        root.addView(body)

        val agree = CheckBox(this).apply {
            text = "我已阅读并理解上述全部条款，自愿承担全部风险"
            setTextColor(Color.parseColor("#E6EDF3"))
        }
        root.addView(agree)

        root.addView(primaryButton("我已知晓风险，继续") {
            if (!agree.isChecked) {
                toast("必须勾选同意才能继续"); return@primaryButton
            }
            if (LiabilityStore.hasAgreed(this)) renderPage2()
            else renderPage1()
        })
    }

    private fun renderPage1() {
        currentPage = 1
        root.removeAllViews()
        root.addView(title("风险承诺"))
        root.addView(subtitle("首次使用前，请一字不差地输入下方这段文字，以确认你已理解并承担全部风险。输入正确后，以后无需再次输入。"))

        val required = TextView(this).apply {
            text = LiabilityStore.TEXT
            setTextColor(Color.parseColor("#F0883E"))
            textSize = 16f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.parseColor("#1A1F27"))
            setTextIsSelectable(true)
        }
        root.addView(required)
        root.addView(subtitle("请在上方文字中逐字复制，输入到下方输入框。"))

        val input = EditText(this).apply {
            hint = "在此输入上方文字"
            setTextColor(Color.parseColor("#E6EDF3"))
            setHintTextColor(Color.parseColor("#5A6472"))
            textSize = 15f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setSingleLine(false); minLines = 2; maxLines = 4
        }
        root.addView(input)

        root.addView(primaryButton("确认并进入") {
            val typed = input.text.toString().trim()
            if (typed == LiabilityStore.TEXT) {
                LiabilityStore.setAgreed(this)
                toast("已记录承诺，进入权限配置")
                renderPage2()
            } else {
                toast("内容不匹配，请一字不差地重新输入")
                input.setText("")
            }
        })

        root.addView(ghostButton("返回风险声明") { renderPage0() })
    }

    private fun renderPage2() {
        currentPage = 2
        root.removeAllViews()
        root.addView(title("权限配置"))
        root.addView(subtitle("先选择画质档位，再开启权限。画质为必选；继续时会再次确认风险。"))

        LockEngine.ensureOverlay(this)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col)
        root.addView(scroll)

        val currentQ = QualityStore.load(this)
        val qRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(8))
        }
        qRow.addView(qualityBtn("低画质", currentQ == QualityPreset.LOW) {
            QualityStore.save(this, QualityPreset.LOW)
            renderPage2()
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { rightMargin = dp(8) })
        qRow.addView(qualityBtn("高画质", currentQ == QualityPreset.HIGH) {
            QualityStore.save(this, QualityPreset.HIGH)
            renderPage2()
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(qRow)

        col.addView(TextView(this).apply {
            text = "画质档位为必选。未选择或与实际画质不匹配，可能直接曝框。"
            setTextColor(Color.parseColor("#F0883E"))
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        })

        col.addView(permCard(
            "① 悬浮窗权限",
            "显示移动像素方框、头顶人数指数器与预测落点。关闭后只保留检测运行，不画任何东西。",
            hasOverlay()
        ) {
            startActivity(Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            ))
        })

        col.addView(permCard(
            "② 屏幕共享",
            "把屏幕画面送进帧差 + AI 引擎。必须授权，否则没有任何画面输入。",
            ScreenCaptureService.isRunning
        ) {
            val mgr = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(mgr.createScreenCaptureIntent(), REQUEST_CODE_CAPTURE)
        })

        col.addView(permCard(
            "③ 应用列表扫描",
            "读取已安装应用，供你选择需要监测的目标 App。仅读取应用列表，不上传任何数据。",
            true
        ) { toast("应用列表权限在 Android 11+ 已自动授予") })

        col.addView(permCard(
            "④ 使用情况访问",
            "判断当前前台应用是不是你选中的目标 App，只在目标前台时启动检测。",
            AntiBan.hasUsageAccess(this)
        ) {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        })

        col.addView(permCard(
            "⑤ 无障碍服务（可选加强）",
            "开启后实时判断前台应用，提高帧差追踪的稳定性。若列表看不到，可尝试 Root 自动开启或解除受限设置。",
            AILockAccessibilityService.isEnabled(this)
        ) {
            AlertDialog.Builder(this)
                .setTitle("无障碍服务")
                .setMessage(
                    "如果无障碍列表看不到「权限助手」：\n" +
                            "1. 设置 → 应用 → 权限助手 → 右上角 ⋮ → 允许受限制的设置/允许受限设置\n" +
                            "2. 设置 → 无障碍 → 已下载的服务/已安装的服务 → 权限助手\n\n" +
                            "有 Root 时可尝试自动写入开启。"
                )
                .setPositiveButton("Root 自动开启") { _, _ ->
                    Thread {
                        val r = RootHardener.enableAccessibility(applicationContext)
                        runOnUiThread {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle(if (r.success) "已尝试开启" else "未执行")
                                .setMessage(r.log.joinToString("\n"))
                                .setPositiveButton("好") { _, _ -> renderPage2() }
                                .show()
                        }
                    }.start()
                }
                .setNeutralButton("去手动设置") { _, _ ->
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton("应用详情") { _, _ ->
                    startActivity(Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    ))
                }
                .show()
        })

        col.addView(permCard(
            "⑥ Root 加固（可选）",
            "Root 仅用于辅助稳定检测与隐藏特征，不会自动点击或自动瞄准。无 Root 时点击仅提示。",
            false
        ) {
            toast("正在检测并执行 Root 加固...")
            val selfPkg = packageName
            Thread {
                val pkg = LockEngine.targetPackage() ?: ""
                val result = RootHardener.harden(selfPkg, pkg.ifBlank { null })
                runOnUiThread {
                    val titleText = if (result.success) "Root 加固完成" else "未执行"
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(titleText)
                        .setMessage(result.log.joinToString("\n"))
                        .setPositiveButton("好", null)
                        .show()
                }
            }.start()
        })

        root.addView(primaryButton("权限已就绪，继续") {
            val q = QualityStore.load(this)
            if (q == null) {
                AlertDialog.Builder(this)
                    .setTitle("必须选择画质档位")
                    .setMessage("请先选择「低画质」或「高画质」。\n\n如果您选择的画质与当前阈值不匹配，可能会直接曝框。")
                    .setPositiveButton("知道了", null)
                    .show()
                return@primaryButton
            }
            if (!hasOverlay()) { toast("请先开启悬浮窗权限"); return@primaryButton }
            if (!ScreenCaptureService.isRunning) { toast("请先授权屏幕捕获"); return@primaryButton }
            if (!AntiBan.hasUsageAccess(this)) { toast("请先开启使用情况访问"); return@primaryButton }

            AlertDialog.Builder(this)
                .setTitle("再次确认")
                .setMessage("你选择的画质档位是「${q.label}」。\n\n如果您选择的画质与当前阈值不匹配，可能会直接曝框。是否确认继续？")
                .setPositiveButton("确认继续") { _, _ ->
                    LockEngine.ensureOverlay(this)
                    renderPage3()
                }
                .setNegativeButton("返回修改", null)
                .show()
        })
    }

    private fun qualityBtn(t: String, selected: Boolean, onClick: () -> Unit) = Button(this).apply {
        text = t
        setTextColor(if (selected) Color.WHITE else Color.parseColor("#8B949E"))
        setBackgroundColor(
            if (selected) Color.parseColor("#238636") else Color.parseColor("#1A1F27")
        )
        setOnClickListener { onClick() }
    }

    private fun showAccessibilityGuide() {
        AlertDialog.Builder(this)
            .setTitle("开启无障碍服务")
            .setMessage(
                "如果系统无障碍列表里看不到「权限助手」，是因为 Android 13/14 对侧载安装应用默认开启了受限设置。\n\n" +
                        "步骤：\n" +
                        "1. 打开「设置 → 应用 → 权限助手」\n" +
                        "2. 点右上角 ⋮，选「允许受限制的设置/允许受限设置」\n" +
                        "3. 再回到「设置 → 无障碍 → 已下载的服务/已安装的服务」\n" +
                        "4. 找到「权限助手」，打开开关\n\n" +
                        "有 Root 时可使用 Root 自动开启。"
            )
            .setPositiveButton("去应用详情") { _, _ ->
                startActivity(Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                ))
            }
            .setNeutralButton("去无障碍设置") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderPage3() {
        currentPage = 3
        root.removeAllViews()
        root.addView(title("选择监测应用"))
        root.addView(subtitle("选中一个 App 后，只有它在前台时才会运行。点击某个 App 会再次弹出风险提示。"))

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val loading = TextView(this).apply {
            text = "正在扫描已安装应用..."
            setTextColor(Color.parseColor("#8B949E"))
            setTextSize(14f)
            setPadding(0, dp(20), 0, dp(20))
        }
        list.addView(loading)
        scroll.addView(list)
        root.addView(scroll)
        root.addView(ghostButton("返回权限页") { renderPage2() })

        Thread {
            val apps = AppScanner.list(this)
            runOnUiThread {
                if (currentPage != 3) return@runOnUiThread
                list.removeAllViews()
                if (apps.isEmpty()) {
                    loading.text = "没有可扫描的应用"
                    list.addView(loading)
                } else {
                    for (app in apps) {
                        list.addView(appRow(app) { confirmAndStart(app.pkg, app.label) })
                    }
                }
            }
        }.start()
    }

    private fun confirmAndStart(pkg: String, label: String) {
        AlertDialog.Builder(this)
            .setTitle("再次确认")
            .setMessage("即将对「$label」启用检测。\n\n此操作可能触发反作弊检测，导致该应用账号被封禁。是否确认进入监控？")
            .setPositiveButton("确认进入监控") { _, _ ->
                try {
                    val q = QualityStore.load(this@MainActivity) ?: QualityPreset.LOW
                    val cfg = Config().withQuality(q)   // aimEnabled 默认 false，仅显示
                    LockEngine.setTargetPackage(pkg)
                    LockEngine.ensureOverlay(this@MainActivity)
                    LockEngine.init(this@MainActivity, cfg)
                    toast("已开始监测：$label（${q.label}，仅显示）")
                    val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) startActivity(launchIntent)
                    else toast("未找到目标应用启动入口")
                } catch (e: Exception) {
                    toast("启动监测失败：${e.message}")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun permCard(name: String, desc: String, ok: Boolean, onClick: () -> Unit): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(Color.parseColor("#1A1F27"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = name
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        head.addView(TextView(this).apply {
            text = if (ok) "已开启" else "未开启"
            setTextColor(if (ok) Color.parseColor("#3FB950") else Color.parseColor("#F85149"))
            textSize = 13f
        })
        card.addView(head)
        card.addView(TextView(this).apply {
            text = desc
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 13f
            setPadding(0, dp(6), 0, dp(10))
        })
        card.addView(ghostButton(if (ok) "重新设置" else "去开启", onClick))
        return card
    }

    private fun appRow(app: AppEntry, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.parseColor("#151A21"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        row.addView(ImageView(this).apply {
            setImageDrawable(app.icon)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                .apply { rightMargin = dp(12) }
        })
        row.addView(TextView(this).apply {
            text = app.label
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        row.addView(ghostButton("监测") { onClick() })
        return row
    }

    private fun title(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.parseColor("#E6EDF3"))
        textSize = 22f; setPadding(0, dp(8), 0, dp(4))
    }

    private fun subtitle(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.parseColor("#8B949E"))
        textSize = 14f; setLineSpacing(0f, 1.3f)
        setPadding(0, dp(4), 0, dp(16))
    }

    private fun primaryButton(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor("#1F6FEB"))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) }
        setOnClickListener { onClick() }
    }

    private fun ghostButton(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; setTextColor(Color.parseColor("#58A6FF"))
        setBackgroundColor(Color.TRANSPARENT)
        setOnClickListener { onClick() }
    }

    private fun hasOverlay() = Settings.canDrawOverlays(this)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val RISK_TERMS = """
本应用为屏幕分析工具，用于在本地设备上识别画面中的移动像素并显示提示。请完整阅读以下条款：

一、账号封禁风险
本应用通过捕获屏幕与注入触摸的方式工作，可能触发目标应用的反作弊、反外挂或行为分析机制。使用后可能导致：账号被临时封禁、永久封禁、设备封禁或连带封禁关联账号。

二、非官方工具
本应用与任何游戏或应用开发商无任何关联，不属于官方认可的工具。使用本应用进行的一切操作与结果，由使用者本人承担全部责任。

三、数据安全
屏幕帧仅在设备本地完成推理，不上传任何截图、坐标或账号数据。使用情况访问权限仅用于判断前台应用名，不读取任何使用记录细节。

四、法律责任
请遵守你所在地区的法律法规以及目标应用的服务条款。使用者应自行确认使用本应用不违反任何适用的协议与法律。

五、免责
本应用按"现状"提供，不附带任何明示或暗示的担保。因使用本应用造成的直接或间接损失，包括但不限于账号封禁、数据丢失、设备损坏，均由使用者自行承担。

勾选下方复选框即表示你已完整阅读、理解并自愿接受上述全部风险。如果你不同意其中任何一条，请立即退出并卸载本应用。
"""
    }
}
