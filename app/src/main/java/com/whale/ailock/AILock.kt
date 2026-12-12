package com.whale.ailock

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.ClipData
import android.content.ClipboardManager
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
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.BufferedReader
import java.io.FileReader
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

// ═══════════════════════════════════════════════════════════
// Config
// ═══════════════════════════════════════════════════════════

data class Config(
    val modelPath: String = "enemy.onnx",
    val inputSize: Int = 640,
    val confThres: Float = 0.45f,
    val iouThres: Float = 0.45f,
    val targetClasses: IntArray = intArrayOf(0, 1),
    val headClass: Int = 1,
    val preferHead: Boolean = true,
    val maxAge: Int = 15,
    val minHits: Int = 2,
    val trackIouThres: Float = 0.3f,
    val latencyMs: Int = 45,
    val smoothing: Float = 0.35f,
    val maxStepPx: Float = 60f,
    val aimEnabled: Boolean = true,
    val showOverlay: Boolean = true,
    val injectMode: InjectMode = InjectMode.ROOT_EVDEV,
    val touchDevice: String = "",
    val forceEmulator: Boolean = false
) {
    enum class InjectMode { ROOT_EVDEV, ROOT_INPUT_CMD, NONE }
}

// ═══════════════════════════════════════════════════════════
// Crypto — 唯一密钥源 + 管理员口令
// ═══════════════════════════════════════════════════════════

object Crypto {

    private val SECRET = "WhaleTail-2026-AILock-HMAC-9f3a1c7e5b2d4e8f".toByteArray()
    const val PREFIX = "AILK"

    /** 管理员口令 = (当日 + 当月) × 20 */
    fun todayAdminPass(): Int {
        val cal = Calendar.getInstance()
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val month = cal.get(Calendar.MONTH) + 1
        return (day + month) * 20
    }

    fun hmac(data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun b64uEncode(b: ByteArray): String =
        Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun b64uDecode(s: String): ByteArray {
        val pad = "=".repeat((4 - s.length % 4) % 4)
        return Base64.decode(s + pad, Base64.URL_SAFE or Base64.NO_WRAP)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var r = 0
        for (i in a.indices) r = r or (a[i].toInt() xor b[i].toInt())
        return r == 0
    }
}

// ═══════════════════════════════════════════════════════════
// LicenseGenerator — 签发
// ═══════════════════════════════════════════════════════════

object LicenseGenerator {

    private val rng = SecureRandom()

    fun generate(days: Int, tier: Int = 1, label: String = "月卡"): String {
        val payload = JSONObject()
            .put("v", 1)
            .put("id", randomId())
            .put("exp", System.currentTimeMillis() / 1000 + days.toLong() * 86400)
            .put("tier", tier)
            .put("label", label)
        val raw = payload.toString().toByteArray()
        val sig = Crypto.hmac(raw)
        return "${Crypto.PREFIX}.${Crypto.b64uEncode(raw)}.${Crypto.b64uEncode(sig)}"
    }

    fun batch(count: Int, days: Int, tier: Int, label: String): List<String> {
        val set = LinkedHashSet<String>(count)
        var guard = 0
        while (set.size < count && guard < count * 10) {
            set.add(generate(days, tier, label)); guard++
        }
        return set.toList()
    }

    fun selfTest(): Boolean = try {
        LicenseManager.verify(generate(1, 1, "自检")) != null
    } catch (e: Exception) { false }

    private fun randomId(): String {
        val b = ByteArray(4); rng.nextBytes(b)
        return b.joinToString("") { "%02X".format(it) }
    }
}

// ═══════════════════════════════════════════════════════════
// LicenseManager — 验签
// ═══════════════════════════════════════════════════════════

data class LicenseInfo(
    val id: String,
    val expiresAt: Long,
    val tier: Int,
    val label: String
) {
    val expired: Boolean get() = System.currentTimeMillis() / 1000 > expiresAt
}

object LicenseManager {

    private const val PREF = "ailock_license"
    private const val KEY_CODE = "code"
    private const val KEY_EXP = "exp"
    private const val VERIFY_URL = ""

    fun verify(code: String): LicenseInfo? {
        val parts = code.trim().split(".")
        if (parts.size != 3 || parts[0] != Crypto.PREFIX) return null
        return try {
            val payloadBytes = Crypto.b64uDecode(parts[1])
            val expect = Crypto.hmac(payloadBytes)
            val got = Crypto.b64uDecode(parts[2])
            if (!Crypto.constantTimeEquals(expect, got)) return null
            val json = JSONObject(String(payloadBytes))
            val info = LicenseInfo(
                id = json.getString("id"),
                expiresAt = json.getLong("exp"),
                tier = json.optInt("tier", 1),
                label = json.optString("label", "")
            )
            if (info.expired) null else info
        } catch (e: Exception) { null }
    }

    fun remoteCheck(info: LicenseInfo): Boolean {
        if (VERIFY_URL.isBlank()) return true
        return try {
            val conn = URL(VERIFY_URL).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"; conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.connectTimeout = 4000; conn.readTimeout = 4000
            conn.outputStream.use {
                it.write("""{"id":"${info.id}","exp":${info.expiresAt}}""".toByteArray())
            }
            if (conn.responseCode != 200) return false
            JSONObject(conn.inputStream.bufferedReader().readText()).optBoolean("valid", false)
        } catch (e: Exception) { false }
    }

    fun save(ctx: Context, code: String, info: LicenseInfo) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_CODE, code).putLong(KEY_EXP, info.expiresAt).apply()
    }

    fun load(ctx: Context): LicenseInfo? {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val code = sp.getString(KEY_CODE, null) ?: return null
        val info = verify(code) ?: return null
        if (System.currentTimeMillis() / 1000 > sp.getLong(KEY_EXP, 0)) return null
        return info
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

// ═══════════════════════════════════════════════════════════
// AntiBan
// ═══════════════════════════════════════════════════════════

object AntiBan {

    fun isEmulator(): Boolean {
        val s = listOf(Build.BRAND, Build.MODEL, Build.HARDWARE, Build.PRODUCT)
            .joinToString(" ").lowercase()
        val suspects = listOf("generic","sdk","google_sdk","emulator","vbox",
            "genymotion","nox","bluestacks","ldplayer","mumu","qemu")
        return suspects.any { s.contains(it) }
    }

    fun isDebuggerAttached(): Boolean {
        if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) return true
        return try {
            BufferedReader(FileReader("/proc/self/status")).useLines { lines ->
                lines.firstOrNull { it.startsWith("TracerPid") }
                    ?.substringAfter(":")?.trim()?.toIntOrNull()?.let { it > 0 } ?: false
            }
        } catch (e: Exception) { false }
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
        appOps.checkOpNoThrow("android:get_usage_stats", Process.myUid(),
            ctx.packageName) == AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) {
        try { Settings.Secure.getInt(ctx.contentResolver, "usage_stats") == 1 }
        catch (e2: Exception) { false }
    }
}

// ═══════════════════════════════════════════════════════════
// AppScanner
// ═══════════════════════════════════════════════════════════

data class AppEntry(val pkg: String, val label: String, val icon: Drawable?, val system: Boolean)

object AppScanner {
    fun list(ctx: Context): List<AppEntry> {
        val pm = ctx.packageManager
        val self = ctx.packageName
        return pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .asSequence().filter { it.packageName != self }
            .map {
                val sys = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                AppEntry(it.packageName, pm.getApplicationLabel(it).toString(),
                    try { pm.getApplicationIcon(it) } catch (e: Exception) { null }, sys)
            }
            .sortedWith(compareBy<AppEntry> { it.system }.thenBy { it.label })
            .toList()
    }
}

// ═══════════════════════════════════════════════════════════
// Detection + YoloDetector
// ═══════════════════════════════════════════════════════════

data class Detection(
    val x1: Float, val y1: Float, val x2: Float, val y2: Float,
    val conf: Float, val cls: Int
)

class YoloDetector(
    assets: AssetManager,
    modelPath: String,
    private val inputSize: Int,
    private val confThres: Float,
    private val iouThres: Float,
    private val classFilter: IntArray?
) {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String

    init {
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            try { addNnapi() } catch (_: Throwable) {}
            setIntraOpNumThreads(4)
        }
        session = env.createSession(assets.open(modelPath).readBytes(), opts)
        inputName = session.inputNames.iterator().next()
    }

    fun detect(bmp: Bitmap): List<Detection> {
        val scale = inputSize.toFloat() / maxOf(bmp.width, bmp.height)
        val nw = (bmp.width * scale).toInt()
        val nh = (bmp.height * scale).toInt()
        val dx = (inputSize - nw) / 2f
        val dy = (inputSize - nh) / 2f

        val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)
        val buf = FloatArray(3 * inputSize * inputSize)
        val px = IntArray(nw * nh)
        scaled.getPixels(px, 0, nw, 0, 0, nw, nh)
        scaled.recycle()

        val padVal = 114f / 255f
        java.util.Arrays.fill(buf, padVal)
        val idxG = inputSize * inputSize
        val idxB = 2 * inputSize * inputSize
        val offX = dx.toInt(); val offY = dy.toInt()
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

        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(buf),
            longArrayOf(1, 3, inputSize.toLong(), inputSize.toLong()))
        val result = session.run(mapOf(inputName to tensor))
        val out = (result[0].value as Array<*>)[0] as Array<FloatArray>
        val dets = postprocess(out, scale, dx, dy, bmp.width, bmp.height)
        tensor.close(); result.close()
        return dets
    }

    private fun postprocess(out: Array<FloatArray>, scale: Float, dx: Float, dy: Float,
                           W: Int, H: Int): List<Detection> {
        val nc = out.size - 4
        val n = out[0].size
        val boxes = ArrayList<Detection>(n)
        for (i in 0 until n) {
            var best = -1f; var bestCls = 0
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
        for (i in 0 until 4) F[i][i] = 1.0
        for (i in 0 until 4) F[i][i + 4] = 1.0
        for (i in 0 until 4) H[i][i] = 1.0
        for (i in 0 until 4) R[i][i] = 1.0
        for (i in 0 until 4) Q[i][i] = 0.01
        for (i in 4 until 8) Q[i][i] = 0.01
        for (i in 0 until 8) P[i][i] = 10.0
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
        val a = Array(4) { r -> DoubleArray(8) { c ->
            if (c < 4) m[r][c] else if (c - 4 == r) 1.0 else 0.0
        } }
        for (col in 0 until 4) {
            var piv = col
            for (r in col + 1 until 4)
                if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            if (piv != col) { val t = a[piv]; a[piv] = a[col]; a[col] = t }
            val d = a[col][col]
            if (abs(d) < 1e-12) return Array(4) { r -> DoubleArray(4) { c -> if (r == c) 1.0 else 0.0 } }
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
        init(doubleArrayOf(cx(det), cy(det), det.x2 - det.x1, det.y2 - det.y1))
    }
    var hits = 1
    var age = 0
    var timeSinceUpdate = 0
    var conf: Float = det.conf
    var cls: Int = det.cls

    fun predict() { kf.predict(); age++; timeSinceUpdate++ }

    fun update(det: Detection) {
        kf.update(doubleArrayOf(cx(det), cy(det), det.x2 - det.x1, det.y2 - det.y1))
        hits++; timeSinceUpdate = 0; conf = det.conf; cls = det.cls
    }

    fun toDetection(): Detection {
        val cx = kf.x[0]; val cy = kf.x[1]; val w = kf.x[2]; val h = kf.x[3]
        return Detection((cx - w / 2).toFloat(), (cy - h / 2).toFloat(),
            (cx + w / 2).toFloat(), (cy + h / 2).toFloat(), conf, cls)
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
        val usedD = BooleanArray(n); val usedT = BooleanArray(m)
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
// RootTouchInjector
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

        fun autoDetect(): String? {
            return try {
                val lines = java.io.File("/proc/bus/input/devices").readLines()
                var hasMt = false; var event: String? = null
                for (l in lines) {
                    if (l.startsWith("B: ABS=")) hasMt = l.contains("35")
                    if (l.startsWith("H: Handlers=") && hasMt) {
                        Regex("event\\d+").find(l)?.let { event = it.value }
                    }
                    if (l.isBlank() && event != null) return "/dev/input/$event"
                }
                if (event != null) "/dev/input/$event" else null
            } catch (e: Exception) { null }
        }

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

    private fun mapX(x: Float, screenW: Int): Int =
        (x / screenW * maxX).toInt().coerceIn(0, maxX)
    private fun mapY(y: Float, screenH: Int): Int =
        (y / screenH * maxY).toInt().coerceIn(0, maxY)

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

    fun close() { try { out?.close() } catch (_: Exception) {}; out = null }
}

// ═══════════════════════════════════════════════════════════
// OverlayView — 方框 + 头顶线段 + 人数徽标（上限 10）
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
    private val dotPaint = Paint().apply { style = Paint.Style.FILL; color = Color.RED; isAntiAlias = true }
    private val badgeBg = Paint().apply { style = Paint.Style.FILL; color = Color.argb(170, 0, 0, 0); isAntiAlias = true }
    private val badgeBgTarget = Paint().apply { style = Paint.Style.FILL; color = Color.argb(210, 200, 0, 0); isAntiAlias = true }
    private val badgeText = Paint().apply {
        color = Color.WHITE; textSize = 22f; isAntiAlias = true; textAlign = Paint.Align.CENTER
    }
    private val hudPaint = Paint().apply { color = Color.YELLOW; textSize = 30f; isAntiAlias = true }

    @Volatile private var dets: List<Detection> = emptyList()
    @Volatile private var target: Detection? = null
    @Volatile private var futureX = 0f
    @Volatile private var futureY = 0f
    @Volatile private var fps = 0f
    @Volatile private var count = 0

    private val tmpRect = RectF()

    fun submit(d: List<Detection>, t: Detection?, fx: Float, fy: Float, f: Float, total: Int) {
        dets = d; target = t; futureX = fx; futureY = fy; fps = f; count = total
        postInvalidate()
    }

    private fun countLabel(n: Int): String = if (n > MAX_COUNT) "${MAX_COUNT}+" else n.toString()

    private fun sameBox(a: Detection, b: Detection?): Boolean {
        if (b == null) return false
        return abs(a.x1 - b.x1) < 1f && abs(a.y1 - b.y1) < 1f &&
               abs(a.x2 - b.x2) < 1f && abs(a.y2 - b.y2) < 1f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val label = countLabel(count)
        val tgt = target
        for (d in dets) {
            val isTarget = sameBox(d, tgt)
            val frame = if (isTarget) targetPaint else boxPaint
            val line = if (isTarget) targetLinePaint else linePaint
            canvas.drawRect(d.x1, d.y1, d.x2, d.y2, frame)
            val topCx = (d.x1 + d.x2) / 2f
            val lineTop = d.y1 - LINE_GAP
            canvas.drawLine(topCx, d.y1, topCx, lineTop, line)
            drawBadge(canvas, topCx, lineTop, label, isTarget)
        }
        if (tgt != null) canvas.drawCircle(futureX, futureY, 6f, dotPaint)
        canvas.drawText("目标 ${countLabel(count)}", 20f, 44f, hudPaint)
        canvas.drawText("${fps.toInt()} FPS", 20f, 82f, hudPaint)
    }

    private fun drawBadge(canvas: Canvas, cx: Float, bottomY: Float, text: String, isTarget: Boolean) {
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
    private var detector: YoloDetector? = null
    private var tracker: SortTracker? = null
    private var injector: RootTouchInjector? = null
    private var overlay: OverlayView? = null
    private var wm: WindowManager? = null

    private var lastTimeNs = 0L
    private var lastGateCheck = 0L
    private var fpsSmooth = 0f
    private var touched = false
    private var screenW = 0; private var screenH = 0
    private var centerX = 0f; private var centerY = 0f

    @Synchronized
    fun init(ctx: Context, cfg: Config) {
        if (running) return
        appCtx = ctx.applicationContext
        this.cfg = cfg
        tracker = SortTracker(cfg.maxAge, cfg.minHits, cfg.trackIouThres)
        detector = YoloDetector(ctx.assets, cfg.modelPath, cfg.inputSize,
            cfg.confThres, cfg.iouThres, cfg.targetClasses)

        if (!AntiBan.isEmulator() || cfg.forceEmulator) {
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
        if (cfg.showOverlay) {
            val v = OverlayView(ctx)
            @SuppressLint("RtlHardcoded")
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        or WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            wm!!.addView(v, lp)
            overlay = v
        }
    }

    fun setTargetPackage(pkg: String?) { targetPkg = pkg; gateOk = false }

    @Synchronized
    fun onFrame(bmp: Bitmap, w: Int, h: Int) {
        if (!running) {
            running = true; screenW = w; screenH = h
            centerX = w / 2f; centerY = h / 2f
            lastTimeNs = System.nanoTime()
        }
        val ctx = appCtx ?: return
        val det = detector ?: return
        val trk = tracker ?: return
        val now = System.nanoTime()
        val dt = (now - lastTimeNs) / 1e9
        lastTimeNs = now
        if (dt > 0) {
            val inst = (1 / dt).toFloat()
            fpsSmooth = if (fpsSmooth == 0f) inst else fpsSmooth * 0.9f + inst * 0.1f
        }
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastGateCheck > 500) {
            lastGateCheck = nowMs
            gateOk = AntiBan.foregroundPackage(ctx) == targetPkg
        }
        if (!gateOk) {
            if (cfg.showOverlay) overlay?.submit(emptyList(), null, 0f, 0f, fpsSmooth, 0)
            return
        }
        val all = det.detect(bmp)
        val raw = all.size
        val capped = if (raw > MAX_TRACKS) all.sortedByDescending { it.conf }.take(MAX_TRACKS) else all
        val tracks = trk.update(capped)
        var target: Track? = null
        var best = Float.MAX_VALUE
        for (t in tracks) {
            val td = t.toDetection()
            val cx = (td.x1 + td.x2) / 2f; val cy = (td.y1 + td.y2) / 2f
            val dist = hypot(cx - centerX, cy - centerY)
            if (dist > 900f) continue
            var score = dist
            if (cfg.preferHead && t.cls == cfg.headClass) score -= 200f
            if (score < best) { best = score; target = t }
        }
        var fx = 0f; var fy = 0f
        if (target != null) {
            val (tx, ty) = target.futureCenter(cfg.latencyMs / 1000.0, fpsSmooth.toDouble())
            fx = tx; fy = ty
            if (cfg.aimEnabled && injector != null) aimStep(fx, fy)
        }
        if (cfg.showOverlay) overlay?.submit(capped, target?.toDetection(), fx, fy, fpsSmooth, raw)
    }

    private fun aimStep(tx: Float, ty: Float) {
        val dx = tx - centerX; val dy = ty - centerY
        if (abs(dx) < 2 && abs(dy) < 2) {
            if (touched) { injector?.up(); touched = false }; return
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
        overlay?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        overlay = null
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
        private const val CH_ID = "ailock"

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
                startForeground(1, buildNotification())
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (data != null) startProjection(code, data)
            }
            ACTION_STOP -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startProjection(code: Int, data: Intent) {
        val mgr = getSystemService(MediaProjectionManager::class.java)
        projection = mgr.getMediaProjection(code, data)
        val wm = getSystemService(WindowManager::class.java)
        val metrics = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
        val w = metrics.widthPixels; val h = metrics.heightPixels; val dpi = metrics.densityDpi
        reusableBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        thread = HandlerThread("cap").also { it.start() }
        handler = Handler(thread!!.looper)
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader!!.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                reusableBitmap?.let { bmp ->
                    bmp.copyPixelsFromBuffer(image.planes[0].buffer)
                    LockEngine.onFrame(bmp, w, h)
                }
            } catch (_: Exception) {
            } finally { image.close() }
        }, handler)
        vd = projection!!.createVirtualDisplay("ailock", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, handler)
        isRunning = true
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CH_ID, "AILock",
                NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CH_ID)
            .setContentTitle("权限助手运行中")
            .setSmallIcon(android.R.drawable.ic_menu_view).build()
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
// MainActivity — 客户端 + 隐藏签发端
// ═══════════════════════════════════════════════════════════

class MainActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private var license: LicenseInfo? = null

    private var genAdminTries = 0
    private lateinit var genResultBox: LinearLayout
    private lateinit var genCountInput: EditText
    private lateinit var genDaysInput: EditText
    private lateinit var genTierInput: EditText
    private lateinit var genLabelInput: EditText
    private val generated = ArrayList<String>()

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val intent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            toast("屏幕捕获已授权"); renderPage2()
        } else toast("屏幕捕获被拒绝，无法继续")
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

    // ── 页面 0：风险声明 ──
    private fun renderPage0() {
        root.removeAllViews()
        root.addView(title("使用前必读"))
        root.addView(subtitle("本应用用于屏幕分析。使用本应用可能导致游戏账号被永久封禁，风险完全由使用者承担。继续前请完整阅读下列条款。"))

        val body = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setPadding(0, dp(12), 0, dp(12))
        }
        body.addView(TextView(this).apply {
            text = RISK_TERMS; setTextColor(Color.parseColor("#B8C2CC"))
            textSize = 14f; setLineSpacing(0f, 1.35f)
        })
        root.addView(body)

        val agree = CheckBox(this).apply {
            text = "我已阅读并理解上述全部条款，自愿承担全部风险"
            setTextColor(Color.parseColor("#E6EDF3"))
        }
        root.addView(agree)
        root.addView(primaryButton("我已知晓风险，继续") {
            if (!agree.isChecked) { toast("必须勾选同意才能继续"); return@primaryButton }
            renderPage1()
        })
    }

    // ── 页面 1：卡密激活 + 管理员入口 ──
    private fun renderPage1() {
        root.removeAllViews()

        val t = title("卡密激活")
        t.setOnLongClickListener { promptAdminVerify(); true }
        root.addView(t)
        root.addView(subtitle("输入卡密后进入。卡密由管理员签发，格式 AILK.xxxx.yyyy。"))

        license = LicenseManager.load(this)
        if (license != null) {
            root.addView(subtitle("已激活：${license!!.id} · ${license!!.label} · 到期 " +
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                    .format(Date(license!!.expiresAt * 1000))))
            root.addView(primaryButton("继续") { renderPage2() })
            root.addView(ghostButton("清除激活信息") {
                LicenseManager.clear(this); license = null; renderPage1()
            })
            root.addView(adminEntryButton())
            return
        }

        val input = EditText(this).apply {
            hint = "粘贴卡密"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(Color.parseColor("#E6EDF3"))
            setHintTextColor(Color.parseColor("#5A6472"))
            setSingleLine(true)
        }
        root.addView(input)
        root.addView(primaryButton("激活") {
            val code = input.text.toString().trim()
            if (code.isEmpty()) { toast("请输入卡密"); return@primaryButton }
            val info = LicenseManager.verify(code)
            if (info == null) { toast("卡密无效或已过期"); return@primaryButton }
            if (!LicenseManager.remoteCheck(info)) { toast("卡密已被撤销"); return@primaryButton }
            LicenseManager.save(this, code, info); license = info
            toast("激活成功：${info.label}"); renderPage2()
        })
        root.addView(ghostButton("退出") { finish() })
        root.addView(adminEntryButton())
    }

    private fun adminEntryButton() = TextView(this).apply {
        text = "· 管理员入口 ·"
        setTextColor(Color.parseColor("#2F353D"))
        textSize = 11f
        gravity = Gravity.CENTER
        setPadding(0, dp(20), 0, dp(4))
        setOnClickListener { promptAdminVerify() }
    }

    private fun promptAdminVerify() {
        val input = EditText(this).apply {
            hint = "管理员口令"
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("管理员验证")
            .setMessage("输入当日管理员口令后进入签发端。")
            .setView(input)
            .setPositiveButton("验证") { _, _ ->
                val v = input.text.toString().trim().toIntOrNull()
                if (v != null && v == Crypto.todayAdminPass()) {
                    genAdminTries = 0
                    renderPageGen()
                } else {
                    genAdminTries++
                    if (genAdminTries >= 3) {
                        toast("验证失败次数过多，返回激活页")
                        genAdminTries = 0
                        renderPage1()
                    } else {
                        toast("管理员验证失败（$genAdminTries/3）")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ── 页面 Gen：卡密签发 ──
    private fun renderPageGen() {
        root.removeAllViews()
        root.addView(title("卡密签发"))
        root.addView(subtitle("签发端与客户端共用同一密钥，此处生成的卡密可直接在激活页使用。"))

        val ok = LicenseGenerator.selfTest()
        root.addView(TextView(this).apply {
            text = if (ok) "密钥自检通过 · 签发端与校验端一致" else "密钥自检失败"
            setTextColor(Color.parseColor(if (ok) "#3FB950" else "#F85149"))
            textSize = 13f; setPadding(0, 0, 0, dp(12))
        })

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1A1F27"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        genCountInput = genField(form, "生成数量", "10")
        genDaysInput  = genField(form, "有效天数", "30")
        genTierInput  = genField(form, "档位标记", "1")
        genLabelInput = genField(form, "卡面标签", "月卡")
        root.addView(form)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, dp(8))
        }
        row.addView(genBtn("生成", "#1F6FEB") { doGenerate() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) })
        row.addView(genBtn("全部复制", "#238636") { copyAll() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(genBtn("清空", "#30363D") { clearAll() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) })
        row2.addView(genBtn("导入到本机", "#8957E5") { importFirst() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row2)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) }
        }
        genResultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(genResultBox); root.addView(scroll)

        root.addView(ghostButton("返回激活页") { renderPage1() })
    }

    private fun doGenerate() {
        val count = genCountInput.text.toString().toIntOrNull()?.coerceIn(1, 500) ?: 1
        val days = genDaysInput.text.toString().toIntOrNull()?.coerceIn(1, 3650) ?: 30
        val tier = genTierInput.text.toString().toIntOrNull() ?: 1
        val label = genLabelInput.text.toString().ifBlank { "月卡" }
        val list = LicenseGenerator.batch(count, days, tier, label)
        generated.clear(); generated.addAll(list); renderGenResults(days)
        toast("已生成 ${list.size} 张")
    }

    private fun renderGenResults(days: Int) {
        genResultBox.removeAllViews()
        if (generated.isEmpty()) return
        val expire = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
            .format(Date(System.currentTimeMillis() + days * 86400_000L))
        genResultBox.addView(TextView(this).apply {
            text = "共 ${generated.size} 张 · 到期 $expire"
            setTextColor(Color.parseColor("#8B949E")); textSize = 13f
            setPadding(0, 0, 0, dp(6))
        })
        for ((i, code) in generated.withIndex()) {
            val info = LicenseManager.verify(code)
            val status = if (info != null) "✓ 本地验签通过" else "✗ 验签失败"
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#151A21"))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            card.addView(TextView(this).apply {
                text = "#${i + 1}  $status"
                setTextColor(Color.parseColor(if (info != null) "#3FB950" else "#F85149"))
                textSize = 12f
            })
            card.addView(TextView(this).apply {
                text = code; setTextColor(Color.parseColor("#E6EDF3"))
                textSize = 12f; setPadding(0, dp(4), 0, dp(6)); setTextIsSelectable(true)
            })
            card.addView(genBtn("复制这张", "#30363D") { copyOne(code) })
            genResultBox.addView(card)
        }
    }

    private fun copyOne(code: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("license", code))
        toast("已复制")
    }
    private fun copyAll() {
        if (generated.isEmpty()) { toast("还没有生成"); return }
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("licenses", generated.joinToString("\n")))
        toast("已复制 ${generated.size} 张")
    }
    private fun clearAll() { generated.clear(); genResultBox.removeAllViews() }
    private fun importFirst() {
        val code = generated.firstOrNull() ?: run { toast("先点生成"); return }
        val info = LicenseManager.verify(code) ?: run { toast("这张卡密验签失败"); return }
        LicenseManager.save(this, code, info)
        toast("已导入本机：${info.id}")
    }

    private fun genField(parent: LinearLayout, label: String, def: String): EditText {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        row.addView(TextView(this).apply {
            text = label; setTextColor(Color.parseColor("#8B949E")); textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val et = EditText(this).apply {
            setText(def); setTextColor(Color.parseColor("#E6EDF3"))
            inputType = InputType.TYPE_CLASS_NUMBER; gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(dp(140), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        row.addView(et); parent.addView(row); return et
    }
    private fun genBtn(t: String, color: String, onClick: () -> Unit) = Button(this).apply {
        text = t; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor(color))
        setOnClickListener { onClick() }
    }

    // ── 页面 2：权限 ──
    private fun renderPage2() {
        root.removeAllViews()
        root.addView(title("权限配置"))
        root.addView(subtitle("四项权限全部开启后才能进入监控。每一项都可以随时关闭。"))

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col); root.addView(scroll)

        col.addView(permCard("① 悬浮窗权限",
            "显示敌人方框、头顶人数指数器与预测落点。关闭后只保留 AI 运行，不画任何东西。",
            hasOverlay()) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
        })
        col.addView(permCard("② 屏幕共享",
            "把屏幕画面送进检测模型。运行中可在系统通知里随时停止。",
            ScreenCaptureService.isRunning) {
            val mgr = getSystemService(MediaProjectionManager::class.java)
            projectionLauncher.launch(mgr.createScreenCaptureIntent())
        })
        col.addView(permCard("③ 应用列表扫描",
            "读取已安装应用，供你选择需要监测的目标 App。仅读取应用列表，不上传任何数据。",
            true) { toast("应用列表权限在 Android 11+ 已自动授予") })
        col.addView(permCard("④ 使用情况访问",
            "判断当前前台应用是不是你选中的目标 App，只在目标前台时启动检测。",
            AntiBan.hasUsageAccess(this)) {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        })

        root.addView(primaryButton("权限已就绪，继续") {
            if (!hasOverlay()) { toast("请先开启悬浮窗权限"); return@primaryButton }
            if (!ScreenCaptureService.isRunning) { toast("请先授权屏幕捕获"); return@primaryButton }
            if (!AntiBan.hasUsageAccess(this)) { toast("请先开启使用情况访问"); return@primaryButton }
            renderPage3()
        })
    }

    // ── 页面 3：应用选择 ──
    private fun renderPage3() {
        root.removeAllViews()
        root.addView(title("选择监测应用"))
        root.addView(subtitle("选中一个 App 后，只有它在前台时 AI 才会运行。点击某个 App 会再次弹出风险提示。"))

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list); root.addView(scroll)

        for (app in AppScanner.list(this))
            list.addView(appRow(app) { confirmAndStart(app.pkg, app.label) })
        root.addView(ghostButton("返回权限页") { renderPage2() })
    }

    private fun confirmAndStart(pkg: String, label: String) {
        AlertDialog.Builder(this)
            .setTitle("再次确认")
            .setMessage("即将对「$label」启用检测。\n\n此操作可能触发反作弊检测，导致该应用账号被封禁。是否确认进入监控？")
            .setPositiveButton("确认进入监控") { _, _ ->
                LockEngine.setTargetPackage(pkg)
                LockEngine.init(this, Config())
                toast("已开始监测：$label")
                moveTaskToBack(true)
            }
            .setNegativeButton("取消", null).show()
    }

    // ── UI 工具 ──
    private fun permCard(name: String, desc: String, ok: Boolean, onClick: () -> Unit): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(Color.parseColor("#1A1F27"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = name; setTextColor(Color.parseColor("#E6EDF3")); textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        head.addView(TextView(this).apply {
            text = if (ok) "已开启" else "未开启"
            setTextColor(if (ok) Color.parseColor("#3FB950") else Color.parseColor("#F85149"))
            textSize = 13f
        })
        card.addView(head)
        card.addView(TextView(this).apply {
            text = desc; setTextColor(Color.parseColor("#8B949E"))
            textSize = 13f; setPadding(0, dp(6), 0, dp(10))
        })
        card.addView(ghostButton(if (ok) "重新设置" else "去开启", onClick))
        return card
    }

    private fun appRow(app: AppEntry, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.parseColor("#151A21"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        row.addView(ImageView(this).apply {
            setImageDrawable(app.icon)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(12) }
        })
        row.addView(TextView(this).apply {
            text = app.label; setTextColor(Color.parseColor("#E6EDF3")); textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(ghostButton("监测") { onClick() })
        return row
    }

    private fun title(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.parseColor("#E6EDF3")); textSize = 22f
        setPadding(0, dp(8), 0, dp(4))
    }
    private fun subtitle(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.parseColor("#8B949E")); textSize = 14f
        setLineSpacing(0f, 1.3f); setPadding(0, dp(4), 0, dp(16))
    }
    private fun primaryButton(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#1F6FEB"))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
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
本应用为屏幕分析工具，用于在本地设备上识别画面中的目标并显示提示。请完整阅读以下条款：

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
