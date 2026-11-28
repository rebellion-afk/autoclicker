package com.example.autoclick

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private var etLoops: EditText? = null
    private var etGap: EditText? = null
    private var etRe: EditText? = null
    private val orange = Color.parseColor("#FF6B35")
    private val dp: Float get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
    }

    override fun onResume() {
        super.onResume()
        build()
    }

    override fun onPause() {
        saveCfg()
        super.onPause()
    }

    private fun saveCfg() {
        val e = Db.sp(this).edit()
        etLoops?.text?.toString()?.trim()?.toIntOrNull()?.let { e.putInt("loops", it) }
        etGap?.text?.toString()?.trim()?.toLongOrNull()?.let { e.putLong("gap", it) }
        etRe?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
            try { Regex(it); e.putString("regex", it) } catch (_: Exception) {}
        }
        e.apply()
    }

    private fun txt(t: String, size: Float = 14f, color: Int = Color.WHITE) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
    }

    private fun label(t: String) = txt(t, 14f, orange).apply {
        setPadding(px(2), px(18), 0, px(6)); paint.isFakeBoldText = true
    }

    private fun btn(t: String, click: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(orange); cornerRadius = px(10).toFloat() }
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) }
    }

    private fun field(hint: String, value: String, number: Boolean) = EditText(this).apply {
        setText(value); setHint(hint); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        if (number) inputType = InputType.TYPE_CLASS_NUMBER
    }

    private fun ask(title: String, init: String, ok: (String) -> Unit) {
        val et = EditText(this).apply { setText(init) }
        AlertDialog.Builder(this).setTitle(title).setView(et)
            .setPositiveButton("OK") { _, _ -> ok(et.text.toString().trim()) }
            .setNegativeButton("Batal", null).show()
    }

    private fun build() {
        val sp = Db.sp(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(24), px(16), px(40))
        }
        val aktif = ClickerService.inst != null
        col.addView(txt("Auto Clicker", 26f))
        col.addView(txt("Rekam sentuhan, putar ulang, salin judul otomatis", 13f, Color.GRAY))

        col.addView(label("Layanan"))
        col.addView(txt(if (aktif) "AKTIF" else "MATI — aktifkan dulu di Aksesibilitas", 16f, orange))
        col.addView(btn("Buka pengaturan aksesibilitas") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(btn("Tampilkan panel kontrol") {
            val s = ClickerService.inst
            if (s == null) Toast.makeText(this, "Aktifkan layanan dulu", Toast.LENGTH_SHORT).show() else s.showBar()
        })

        col.addView(label("Pemutaran"))
        col.addView(txt("Jumlah putaran (0 = terus sampai di-Stop)", 12f, Color.GRAY))
        etLoops = field("1", sp.getInt("loops", 1).toString(), true); col.addView(etLoops)
        col.addView(txt("Jeda antar putaran (ms)", 12f, Color.GRAY))
        etGap = field("1500", sp.getLong("gap", 1500L).toString(), true); col.addView(etGap)
        col.addView(txt("Pola judul (regex). Bawaan: teks berakhiran (tahun)", 12f, Color.GRAY))
        etRe = field(DEFAULT_RE, sp.getString("regex", DEFAULT_RE) ?: DEFAULT_RE, false); col.addView(etRe)

        val steps = Db.steps(this)
        col.addView(label("Langkah rekaman (${steps.size}) — ketuk untuk ubah"))
        if (steps.isEmpty()) col.addView(txt("Belum ada. Tekan Rekam di panel kontrol.", 13f, Color.GRAY))
        steps.forEachIndexed { i, s ->
            col.addView(txt("${i + 1}. ${s.label()}", 13f).apply {
                setPadding(px(10), px(10), px(10), px(10))
                background = GradientDrawable().apply { setColor(Color.parseColor("#1E242D")); cornerRadius = px(8).toFloat() }
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(4) }
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle(s.label())
                        .setItems(arrayOf("Hapus", "Geser per putaran…", "Ubah jeda…")) { _, w ->
                            when (w) {
                                0 -> { steps.removeAt(i); Db.saveSteps(this@MainActivity, steps); build() }
                                1 -> ask("Geser X,Y tiap putaran (px). Contoh 190,0", "${s.dx},${s.dy}") { v ->
                                    val p = v.split(",")
                                    s.dx = p.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                                    s.dy = p.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                                    Db.saveSteps(this@MainActivity, steps); build()
                                }
                                else -> ask("Jeda sebelum langkah (ms)", s.delay.toString()) { v ->
                                    s.delay = v.toLongOrNull() ?: s.delay
                                    Db.saveSteps(this@MainActivity, steps); build()
                                }
                            }
                        }.show()
                }
            })
        }

        val titles = Db.titles(this)
        col.addView(label("Judul terkumpul (${titles.size})"))
        col.addView(txt(if (titles.isEmpty()) "Belum ada." else titles.takeLast(8).joinToString("\n"), 13f, Color.LTGRAY))
        col.addView(btn("Salin semua (satu judul per baris)") {
            val all = Db.titles(this).joinToString("\n")
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("judul", all))
            Toast.makeText(this, "Disalin ${titles.size} judul", Toast.LENGTH_SHORT).show()
        })
        col.addView(btn("Kosongkan daftar judul") { Db.saveTitles(this, emptyList()); build() })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#12151B"))
            addView(col)
        })
    }
}
