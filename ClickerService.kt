package com.example.autoclick

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

const val DEFAULT_RE = "^.{2,120}\\(\\d{4}\\)\$"

/** type: G = gestur (ketuk/tahan/geser), T = salin judul terdeteksi, B = tombol kembali */
data class Step(
    var type: String, var x1: Int = 0, var y1: Int = 0, var x2: Int = 0, var y2: Int = 0,
    var dur: Long = 50, var delay: Long = 0, var dx: Int = 0, var dy: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().put("t", type).put("x1", x1).put("y1", y1).put("x2", x2)
        .put("y2", y2).put("dur", dur).put("delay", delay).put("dx", dx).put("dy", dy)

    fun label(): String {
        val main = when (type) {
            "G" -> if (abs(x2 - x1) < 24 && abs(y2 - y1) < 24) {
                if (dur >= 500) "Tahan ($x1,$y1) ${dur}ms" else "Ketuk ($x1,$y1)"
            } else "Geser ($x1,$y1)→($x2,$y2)"
            "T" -> "Salin judul terdeteksi"
            else -> "Kembali"
        }
        return main + "  · jeda ${delay}ms" + (if (dx != 0 || dy != 0) "  · +($dx,$dy)/putaran" else "")
    }

    companion object {
        fun from(o: JSONObject) = Step(
            o.getString("t"), o.optInt("x1"), o.optInt("y1"), o.optInt("x2"), o.optInt("y2"),
            o.optLong("dur", 50), o.optLong("delay"), o.optInt("dx"), o.optInt("dy")
        )
    }
}

object Db {
    fun sp(c: Context) = c.getSharedPreferences("ac", Context.MODE_PRIVATE)

    fun steps(c: Context): MutableList<Step> {
        val a = try { JSONArray(sp(c).getString("steps", "[]")) } catch (e: Exception) { JSONArray() }
        return MutableList(a.length()) { Step.from(a.getJSONObject(it)) }
    }

    fun saveSteps(c: Context, l: List<Step>) {
        val a = JSONArray()
        l.forEach { a.put(it.toJson()) }
        sp(c).edit().putString("steps", a.toString()).apply()
    }

    fun titles(c: Context): MutableList<String> {
        val a = try { JSONArray(sp(c).getString("titles", "[]")) } catch (e: Exception) { JSONArray() }
        return MutableList(a.length()) { a.getString(it) }
    }

    fun saveTitles(c: Context, l: List<String>) {
        sp(c).edit().putString("titles", JSONArray(l).toString()).apply()
    }

    @Synchronized
    fun addTitle(c: Context, t: String): Boolean {
        val l = titles(c)
        if (l.contains(t)) return false
        l.add(t)
        saveTitles(c, l)
        return true
    }
}

class ClickerService : AccessibilityService() {
    companion object {
        @Volatile var inst: ClickerService? = null
    }

    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())
    private var bar: View? = null
    private var barLp: LayoutParams? = null
    private var cap: View? = null
    private var capLp: LayoutParams? = null
    private var recBtn: TextView? = null
    private var playBtn: TextView? = null
    private var recording = false
    @Volatile private var playing = false
    private var worker: Thread? = null
    private val rec = mutableListOf<Step>()
    private var lastEnd = 0L
    private var downT = 0L
    private var sx = 0f
    private var sy = 0f
    private val dp: Float get() = resources.displayMetrics.density

    override fun onServiceConnected() {
        inst = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        showBar()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(i: Intent?): Boolean {
        stopAll()
        removeViews()
        inst = null
        return super.onUnbind(i)
    }

    private fun toast(s: String) = ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    // ---------- panel kontrol ----------
    private fun tv(t: String, click: (() -> Unit)? = null) = TextView(this).apply {
        text = t
        setTextColor(0xFFFFFFFF.toInt())
        textSize = 13f
        gravity = Gravity.CENTER
        val p = (9 * dp).toInt()
        setPadding(p, p, p, p)
        if (click != null) setOnClickListener { click() }
    }

    fun showBar() {
        ui.post {
            bar?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply { setColor(0xE612151B.toInt()); cornerRadius = 14 * dp }
                val p = (4 * dp).toInt()
                setPadding(p, p, p, p)
            }
            val lp = barLp ?: LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = (resources.displayMetrics.heightPixels * 0.35).toInt()
            }
            barLp = lp

            val grip = tv("⠿ geser")
            var ox = 0; var oy = 0; var px0 = 0f; var py0 = 0f
            grip.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { px0 = e.rawX; py0 = e.rawY; ox = lp.x; oy = lp.y }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = ox + (e.rawX - px0).toInt(); lp.y = oy + (e.rawY - py0).toInt()
                        try { wm.updateViewLayout(col, lp) } catch (_: Exception) {}
                    }
                }
                true
            }
            recBtn = tv(if (recording) "Simpan" else "Rekam") { if (recording) stopRec() else startRec() }
            playBtn = tv(if (playing) "Stop" else "Putar") { if (playing) stopPlay() else startPlay() }
            col.addView(grip)
            col.addView(recBtn)
            col.addView(playBtn)
            col.addView(tv("Judul") { onTitle() })
            col.addView(tv("Back") { onBack() })
            col.addView(tv("Tutup") { stopAll(); removeViews() })
            bar = col
            wm.addView(col, lp)
        }
    }

    private fun removeViews() = ui.post {
        bar?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        cap?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bar = null; cap = null
    }

    private fun stopAll() {
        playing = false
        worker?.interrupt()
        if (recording) stopRec()
    }

    // ---------- merekam ----------
    private fun startRec() {
        stopPlay()
        rec.clear()
        lastEnd = SystemClock.uptimeMillis()
        recording = true
        val v = object : View(this@ClickerService) {
            override fun onTouchEvent(e: MotionEvent): Boolean = capTouch(e)
        }
        v.setBackgroundColor(0x22FF6B35)
        val lp = LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT
        )
        cap = v; capLp = lp
        wm.addView(v, lp)
        showBar() // naikkan panel ke atas lapisan rekam
        toast("Merekam… sentuh layar seperti biasa")
    }

    private fun stopRec() {
        if (!recording) return
        recording = false
        cap?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        cap = null
        Db.saveSteps(this, rec.toList())
        recBtn?.text = "Rekam"
        toast("Tersimpan ${rec.size} langkah")
    }

    private fun capTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downT = SystemClock.uptimeMillis(); sx = e.rawX; sy = e.rawY }
            MotionEvent.ACTION_UP -> {
                val now = SystemClock.uptimeMillis()
                val still = hypot(e.rawX - sx, e.rawY - sy) < 24
                val s = Step(
                    "G", sx.toInt(), sy.toInt(),
                    if (still) sx.toInt() else e.rawX.toInt(), if (still) sy.toInt() else e.rawY.toInt(),
                    maxOf(50L, now - downT), maxOf(0L, downT - lastEnd)
                )
                rec.add(s)
                lastEnd = now
                forward(s)
            }
        }
        return true
    }

    /** Teruskan sentuhan yang baru direkam ke aplikasi di bawah (lapisan rekam sementara tidak bisa disentuh). */
    private fun forward(s: Step) {
        val c = cap ?: return
        val lp = capLp ?: return
        lp.flags = lp.flags or LayoutParams.FLAG_NOT_TOUCHABLE
        try { wm.updateViewLayout(c, lp) } catch (_: Exception) {}
        gesture(s, 0) {
            ui.post {
                lp.flags = lp.flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                if (cap === c) try { wm.updateViewLayout(c, lp) } catch (_: Exception) {}
            }
        }
    }

    private fun onBack() {
        if (recording) {
            val now = SystemClock.uptimeMillis()
            rec.add(Step("B", delay = maxOf(0L, now - lastEnd)))
            lastEnd = now
        }
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun onTitle() {
        if (playing) return
        Thread {
            val t = findTitle()
            ui.post {
                if (t == null) {
                    toast("Judul tidak ditemukan di layar")
                } else {
                    if (recording) {
                        val now = SystemClock.uptimeMillis()
                        rec.add(Step("T", delay = maxOf(0L, now - lastEnd)))
                        lastEnd = now
                    }
                    saveTitle(t)
                }
            }
        }.start()
    }

    // ---------- deteksi judul ----------
    private fun findTitle(): String? {
        val re = try {
            Regex(Db.sp(this).getString("regex", DEFAULT_RE) ?: DEFAULT_RE, RegexOption.DOT_MATCHES_ALL)
        } catch (e: Exception) { Regex(DEFAULT_RE) }
        var best: String? = null
        var bestTop = Int.MAX_VALUE
        val r = Rect()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 80) return
            val t = (n.text ?: n.contentDescription)?.toString()?.trim()
            if (t != null && t.length < 200 && n.isVisibleToUser && re.matches(t)) {
                n.getBoundsInScreen(r)
                if (r.top < bestTop) { bestTop = r.top; best = t }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(rootInActiveWindow, 0)
        return best?.replace(Regex("\\s+"), " ")
    }

    private fun waitTitle(ms: Long): String? {
        val end = SystemClock.uptimeMillis() + ms
        while (playing && SystemClock.uptimeMillis() < end) {
            findTitle()?.let { return it }
            if (!sleepOk(400)) break
        }
        return null
    }

    private fun saveTitle(t: String) {
        try {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("judul", t))
        } catch (_: Exception) {}
        val baru = Db.addTitle(this, t)
        toast(if (baru) "Judul: $t" else "Sudah ada: $t")
    }

    // ---------- memutar ----------
    private fun gesture(s: Step, loop: Int, done: () -> Unit) {
        val ax = s.x1 + s.dx * loop; val ay = s.y1 + s.dy * loop
        val bx = s.x2 + s.dx * loop; val by = s.y2 + s.dy * loop
        val p = Path()
        p.moveTo(ax.toFloat(), ay.toFloat())
        if (bx != ax || by != ay) p.lineTo(bx.toFloat(), by.toFloat())
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0L, s.dur.coerceIn(1L, 60000L))).build()
        val ok = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { done() }
            override fun onCancelled(d: GestureDescription?) { done() }
        }, null)
        if (!ok) done()
    }

    private fun sleepOk(ms: Long): Boolean {
        var left = ms
        while (left > 0 && playing) {
            try { Thread.sleep(minOf(left, 100L)) } catch (_: InterruptedException) { return false }
            left -= 100
        }
        return playing
    }

    private fun startPlay() {
        if (playing) return
        if (recording) stopRec()
        val steps = Db.steps(this)
        if (steps.isEmpty()) { toast("Belum ada rekaman"); return }
        val sp = Db.sp(this)
        val loops = sp.getInt("loops", 1)
        val gap = sp.getLong("gap", 1500L)
        playing = true
        playBtn?.text = "Stop"
        worker = Thread {
            var loop = 0
            try {
                while (playing && (loops == 0 || loop < loops)) {
                    for (s in steps) {
                        if (!playing) break
                        if (!sleepOk(s.delay)) break
                        when (s.type) {
                            "G" -> {
                                val l = CountDownLatch(1)
                                gesture(s, loop) { l.countDown() }
                                l.await(s.dur + 3000, TimeUnit.MILLISECONDS)
                            }
                            "B" -> performGlobalAction(GLOBAL_ACTION_BACK)
                            "T" -> {
                                val t = waitTitle(4000)
                                if (t != null) saveTitle(t) else toast("Judul tidak ditemukan")
                            }
                        }
                    }
                    if (!playing) break
                    loop++
                    sleepOk(gap)
                }
            } catch (_: Exception) {
            } finally {
                playing = false
                ui.post { playBtn?.text = "Putar" }
                toast("Selesai: $loop putaran")
            }
        }.also { it.start() }
    }

    private fun stopPlay() {
        playing = false
        worker?.interrupt()
    }
}
