package com.diksus.cekplu

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class CekService : AccessibilityService() {

    companion object {
        var instance: CekService? = null
        const val PKG = "com.alfastore.ckexpired.v2"
        const val NOT_FOUND = "TIDAK DITEMUKAN / TIDAK TERBACA"
    }

    data class Row(
        val plu: String,
        val barcode: String,
        val nama: String,
        val oh: String,
        val key: String = ""
    ) {
        val failed: Boolean get() = nama == NOT_FOUND
        val id: String get() = if (key.isNotEmpty()) key else plu
    }

    class Fatal(msg: String) : Exception(msg)
    class Closed : Exception("Aplikasi Cek Produk tidak terbuka.")

    private enum class Sty { GOLD, DARK, OUTLINE, DANGER }

    // ---------- warna VVIP ----------
    private val cGold = Color.parseColor("#D4AF37")
    private val cGoldLt = Color.parseColor("#F5D77A")
    private val cGoldDk = Color.parseColor("#8A6A12")
    private val cBg0 = Color.parseColor("#0F0F15")
    private val cBg1 = Color.parseColor("#07070B")
    private val cCard = Color.parseColor("#13131B")
    private val cLine = Color.parseColor("#2C2C3A")
    private val cText = Color.parseColor("#F2EFE6")
    private val cMuted = Color.parseColor("#8E8A7E")
    private val cGreen = Color.parseColor("#3DDC97")
    private val cRed = Color.parseColor("#FF6B61")

    private val MP = LinearLayout.LayoutParams.MATCH_PARENT
    private val WC = LinearLayout.LayoutParams.WRAP_CONTENT

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var panel: LinearLayout? = null
    private var lp: WindowManager.LayoutParams? = null
    private lateinit var tvInfo: TextView
    private lateinit var tvRekap: TextView
    private lateinit var svRekap: ScrollView
    private lateinit var body: LinearLayout
    private lateinit var tvCur: TextView
    private lateinit var tvQueue: TextView
    private lateinit var btnHapus: Button
    private lateinit var btnMin: Button
    private lateinit var pbFill: View
    private lateinit var pbRest: View

    private val pending = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val finished = HashSet<String>()      // PLU/barcode yang sudah sukses (dijaga lock)
    private val lock = Any()
    private val cur = StringBuilder()
    private val rows = ArrayList<Row>()

    @Volatile private var running = false
    @Volatile private var scanning = false
    @Volatile private var stopFlag = false
    @Volatile private var gen = 0
    @Volatile private var batchTotal = 0
    @Volatile private var batchDone = 0
    private var hapusArmed = false
    private var dragDX = 0f
    private var dragDY = 0f

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        load()
        buildPanel()
        showPanel()
        if (pending.isNotEmpty()) info("Ada sisa ${pending.size} PLU. Tekan ▶ LANJUT untuk meneruskan.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopFlag = true
        savePending()
        hidePanel()
        instance = null
        return super.onUnbind(intent)
    }

    // ---------- util angka ----------
    private fun digits(s: String) = s.filter { it in '0'..'9' }
    private fun norm(s: String): String = digits(s).trimStart('0').ifEmpty { "0" }
    private fun clean(s: String?) = (s ?: "").replace(Regex("[\\t\\r\\n]+"), " ").trim()

    // pisah berdasarkan spasi ke samping, enter ke bawah, tab, koma, titik koma, dll
    private val sep = Regex("[\\s\\u00A0\\u2007\\u202F\\u200B\\uFEFF\\u2028\\u2029,;|]+")

    private fun parsePlu(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (tok in text.split(sep)) {
            val d = digits(tok.replace(Regex("\\.0+$"), ""))
            if (d.isNotEmpty()) out.add(d)
        }
        return out.toList()
    }

    // ---------- penyimpanan ----------
    private fun markDone(vararg v: String) {
        for (x in v) {
            val d = digits(x)
            if (d.isNotEmpty()) finished.add(norm(d))
        }
    }

    private fun load() {
        rows.clear()
        val sp = getSharedPreferences("rekap", Context.MODE_PRIVATE)
        for (line in (sp.getString("data2", "") ?: "").split("\n")) {
            val p = line.split("\t")
            if (p.size >= 4) rows.add(Row(p[0], p[1], p[2], p[3], if (p.size >= 5) p[4] else ""))
        }
        synchronized(lock) {
            finished.clear()
            for (r in rows) if (!r.failed) markDone(r.key, r.plu, r.barcode)
            pending.clear()
            for (s in (sp.getString("queue", "") ?: "").split("\n")) {
                val d = digits(s)
                if (d.isNotEmpty() && !finished.contains(norm(d))) pending.add(d)
            }
        }
    }

    private fun save() {
        val s = rows.joinToString("\n") {
            it.plu + "\t" + it.barcode + "\t" + it.nama + "\t" + it.oh + "\t" + it.key
        }
        getSharedPreferences("rekap", Context.MODE_PRIVATE).edit().putString("data2", s).apply()
    }

    private fun savePending() {
        val s = pending.joinToString("\n")
        getSharedPreferences("rekap", Context.MODE_PRIVATE).edit().putString("queue", s).apply()
    }

    // ---------- gaya tombol & kartu ----------
    private fun grad(c1: Int, c2: Int, c3: Int, r: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(c1, c2, c3)).apply {
            cornerRadius = dp(r).toFloat()
        }

    private fun flat(fill: Int, stroke: Int, r: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(r).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun lux(
        label: String, weight: Float, sty: Sty, sp: Float = 12f, h: Int = 38,
        onClick: () -> Unit
    ): Button {
        val r = 10
        val (n, p, tc) = when (sty) {
            Sty.GOLD -> Triple<Drawable, Drawable, Int>(
                grad(cGoldLt, cGold, cGoldDk, r), grad(cGold, cGoldDk, cGoldDk, r), Color.parseColor("#1A1405")
            )
            Sty.DARK -> Triple<Drawable, Drawable, Int>(
                flat(Color.parseColor("#1C1C26"), cLine, r), flat(Color.parseColor("#2B2B3A"), cGold, r), cText
            )
            Sty.OUTLINE -> Triple<Drawable, Drawable, Int>(
                flat(Color.parseColor("#14120A"), cGold, r), flat(Color.parseColor("#2A2410"), cGoldLt, r), cGoldLt
            )
            Sty.DANGER -> Triple<Drawable, Drawable, Int>(
                flat(Color.parseColor("#1A0E10"), Color.parseColor("#B8433B"), r),
                flat(Color.parseColor("#34171A"), cRed, r), cRed
            )
        }
        return Button(this).apply {
            text = label
            textSize = sp
            isAllCaps = false
            setTextColor(tc)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = 0
            minimumHeight = dp(h)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(4), 0, dp(4), 0)
            stateListAnimator = null
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), p)
                addState(intArrayOf(), n)
            }
            layoutParams = LinearLayout.LayoutParams(0, WC, weight).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun hrow() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

    private fun keyBtn(t: String): Button {
        val sty = when (t) {
            "CEK" -> Sty.GOLD
            "C", "⌫" -> Sty.DANGER
            else -> Sty.DARK
        }
        return lux(t, 1f, sty, 17f, 40) {
            when (t) {
                "⌫" -> if (cur.isNotEmpty()) cur.deleteCharAt(cur.length - 1)
                "CEK" -> cekSekarang()
                "C" -> cur.setLength(0)
                else -> cur.append(t)
            }
            updInput()
        }
    }

    // ---------- tampilan ----------
    private fun buildPanel() {
        val outer = LinearLayout(this).apply {
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(cGoldLt, cGoldDk, cGold, cGoldDk)
            ).apply { cornerRadius = dp(20).toFloat() }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(cBg0, cBg1)
            ).apply { cornerRadius = dp(18).toFloat() }
        }
        outer.addView(root, LinearLayout.LayoutParams(MP, WC))

        // header (bisa digeser)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, WC, 1f)
        }
        titleBox.addView(TextView(this).apply {
            text = "♛"
            setTextColor(cGoldLt)
            textSize = 24f
            setPadding(dp(2), 0, dp(10), 0)
        })
        val tcol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tcol.addView(TextView(this).apply {
            text = "AUTO CEK PLU"
            setTextColor(cGoldLt)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.12f
        })
        tcol.addView(TextView(this).apply {
            text = "VVIP EDITION  •  ANTI DUPLIKAT"
            setTextColor(cMuted)
            textSize = 8.5f
            letterSpacing = 0.16f
        })
        titleBox.addView(tcol)
        titleBox.setOnTouchListener { _, e ->
            val p = lp
            if (p == null) false else {
                val dm = resources.displayMetrics
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragDX = p.x - e.rawX
                        dragDY = p.y - e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        p.x = (e.rawX + dragDX).toInt().coerceIn(dp(80) - p.width, dm.widthPixels - dp(80))
                        p.y = (e.rawY + dragDY).toInt().coerceIn(0, dm.heightPixels - dp(80))
                        panel?.let { if (it.isAttachedToWindow) wm.updateViewLayout(it, p) }
                    }
                }
                true
            }
        }
        header.addView(titleBox)

        btnMin = lux("—", 0f, Sty.OUTLINE, 14f, 32) {
            val open = body.visibility == View.VISIBLE
            body.visibility = if (open) View.GONE else View.VISIBLE
            btnMin.text = if (open) "+" else "—"
        }
        btnMin.layoutParams = LinearLayout.LayoutParams(dp(42), WC)
        btnMin.setOnLongClickListener { dump(); true }   // diagnostik tersembunyi: tahan tombol ini
        header.addView(btnMin)
        root.addView(header)

        root.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#00D4AF37"), cGold, Color.parseColor("#00D4AF37"))
            )
            layoutParams = LinearLayout.LayoutParams(MP, dp(1)).apply { setMargins(0, dp(6), 0, dp(6)) }
        })

        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // status + progress
        tvInfo = TextView(this).apply {
            text = "Siap. Tempel daftar PLU lalu tekan ▶ LANJUT."
            textSize = 12f
            minLines = 2
            setTextColor(Color.parseColor("#D9D3C0"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = flat(cCard, cLine, 10)
        }
        body.addView(tvInfo, LinearLayout.LayoutParams(MP, WC))

        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = flat(Color.parseColor("#22222D"), Color.parseColor("#22222D"), 3)
            layoutParams = LinearLayout.LayoutParams(MP, dp(4)).apply { setMargins(dp(2), dp(7), dp(2), dp(5)) }
        }
        pbFill = View(this).apply {
            background = grad(cGoldLt, cGold, cGoldDk, 3)
            layoutParams = LinearLayout.LayoutParams(0, MP, 0f)
        }
        pbRest = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, MP, 1f) }
        track.addView(pbFill)
        track.addView(pbRest)
        body.addView(track)

        // input
        val inRow = hrow().apply { gravity = Gravity.CENTER_VERTICAL }
        tvCur = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.06f
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(44)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = flat(Color.parseColor("#0A0A10"), cGold, 10)
            layoutParams = LinearLayout.LayoutParams(0, WC, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        }
        inRow.addView(tvCur)
        inRow.addView(keyBtn("⌫").apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), WC).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        })
        body.addView(inRow)

        tvQueue = TextView(this).apply {
            textSize = 10.5f
            letterSpacing = 0.08f
            setTextColor(Color.parseColor("#B9A45A"))
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        body.addView(tvQueue)

        // keypad
        for (labels in listOf(
            listOf("1", "2", "3"), listOf("4", "5", "6"),
            listOf("7", "8", "9"), listOf("C", "0", "CEK")
        )) {
            val kr = hrow()
            for (t in labels) kr.addView(keyBtn(t))
            body.addView(kr)
        }

        // aksi utama
        val a1 = hrow()
        a1.addView(lux("▶ LANJUT", 1.3f, Sty.GOLD, 12.5f, 42) { masukkan(true) })
        a1.addView(lux("TEMPEL", 1f, Sty.OUTLINE, 12f, 42) { masukkan(false) })
        a1.addView(lux("■ STOP", 1f, Sty.DANGER, 12f, 42) { stopSekarang() })
        body.addView(a1)

        val a3 = hrow()
        a3.addView(lux("⇣ SALIN PLU RAK  (scroll otomatis)", 1f, Sty.OUTLINE, 12f, 40) { salinPluRak() })
        body.addView(a3)

        // rekap
        tvRekap = TextView(this).apply {
            textSize = 12f
            setTextColor(cText)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        svRekap = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MP, dp(112)).apply { setMargins(dp(3), dp(5), dp(3), dp(3)) }
            background = flat(Color.parseColor("#0B0B11"), cLine, 12)
            addView(tvRekap)
        }
        body.addView(svRekap)

        val a2 = hrow()
        a2.addView(lux("SALIN", 1f, Sty.DARK, 12f, 40) { salin() })
        btnHapus = lux("HAPUS", 1f, Sty.DANGER, 12f, 40) { hapus() }
        a2.addView(btnHapus)
        body.addView(a2)

        root.addView(body)
        panel = outer
        refresh()
        updInput()
        updProgress()
    }

    fun showPanel() {
        val p = panel ?: return
        if (p.isAttachedToWindow) return
        val dm = resources.displayMetrics
        val w = minOf(dm.widthPixels - dp(16), dp(420))
        val params = WindowManager.LayoutParams(
            w,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels - w) / 2
            y = dp(32)
        }
        lp = params
        wm.addView(p, params)
    }

    fun hidePanel() {
        val p = panel ?: return
        if (p.isAttachedToWindow) wm.removeView(p)
    }

    private fun setFocusable(on: Boolean) {
        val p = lp ?: return
        p.flags = if (on) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        panel?.let { if (it.isAttachedToWindow) wm.updateViewLayout(it, p) }
    }

    private fun info(s: String) { ui.post { tvInfo.text = s } }
    private fun toast(s: String) { ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() } }

    private fun updInput() {
        if (cur.isEmpty()) {
            tvCur.text = "Ketik PLU / barcode"
            tvCur.setTextColor(cMuted)
            tvCur.textSize = 14f
        } else {
            tvCur.text = cur.toString()
            tvCur.setTextColor(cGoldLt)
            tvCur.textSize = 22f
        }
        val t = batchTotal
        val d = minOf(batchDone, t)
        tvQueue.text = "ANTRIAN ${pending.size}   •   BATCH $d/$t   •   REKAP ${rows.size}"
    }

    private fun updProgress() {
        val t = batchTotal
        val d = minOf(batchDone, t)
        (pbFill.layoutParams as LinearLayout.LayoutParams).weight = d.toFloat()
        (pbRest.layoutParams as LinearLayout.LayoutParams).weight = if (t <= 0) 1f else (t - d).toFloat()
        pbFill.requestLayout()
        pbRest.requestLayout()
    }

    private fun SpannableStringBuilder.put(t: String, color: Int, bold: Boolean = false, rel: Float = 1f) {
        val s = length
        append(t)
        setSpan(ForegroundColorSpan(color), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (bold) setSpan(StyleSpan(Typeface.BOLD), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (rel != 1f) setSpan(RelativeSizeSpan(rel), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun refresh() {
        val ok = rows.count { !it.failed }
        val bad = rows.size - ok
        val sb = SpannableStringBuilder()
        sb.put("REKAP   ", cGold, true, 0.9f)
        sb.put("✓ $ok", cGreen, true, 0.9f)
        if (bad > 0) sb.put("    ✕ $bad", cRed, true, 0.9f)
        sb.append("\n")
        if (rows.isEmpty()) {
            sb.put("Belum ada data. Salin daftar PLU, lalu tekan ▶ LANJUT.", cMuted, false, 0.9f)
        }
        val shown = minOf(rows.size, 120)
        var i = rows.size
        for (r in rows.asReversed().take(shown)) {
            sb.put("$i   ", cMuted, false, 0.85f)
            if (r.failed) {
                sb.put(r.plu, cRed, true)
                sb.put("   tidak ditemukan\n", cMuted, false, 0.9f)
            } else {
                sb.put(r.plu, cGoldLt, true)
                sb.put("    OH ", cMuted, false, 0.9f)
                val ohv = r.oh.trim().toDoubleOrNull()
                sb.put(r.oh, if (ohv != null && ohv <= 0.0) cRed else cGreen, true, 0.95f)
                sb.put("\n      " + r.nama, cText, false, 0.92f)
                sb.put("  ·  " + r.barcode + "\n", cMuted, false, 0.82f)
            }
            i--
        }
        if (rows.size > shown) sb.put("… ${rows.size - shown} lainnya (tetap ikut tersalin)\n", cMuted, false, 0.85f)
        tvRekap.text = sb
        svRekap.post { svRekap.scrollTo(0, 0) }
    }

    private fun clip(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("rekap", text))
    }

    private fun salin() {
        if (rows.isEmpty()) { info("Rekap masih kosong."); return }
        clip(rows.joinToString("\n") { it.plu + " | " + it.barcode + " | " + it.nama + " | " + it.oh })
        info("✓ Tersalin ${rows.size} baris.")
    }

    private fun hapus() {
        if (!hapusArmed) {
            hapusArmed = true
            btnHapus.text = "YAKIN?"
            ui.postDelayed({ hapusArmed = false; btnHapus.text = "HAPUS" }, 3000)
        } else {
            hapusArmed = false
            btnHapus.text = "HAPUS"
            gen++
            stopFlag = true
            synchronized(lock) {
                pending.clear()
                finished.clear()
                batchTotal = 0
                batchDone = 0
            }
            rows.clear()
            save(); savePending(); refresh(); updInput(); updProgress()
            info("Rekap & antrian dihapus.")
        }
    }

    private fun dump() {
        val ns = try { fresh() } catch (e: Exception) { info("Buka aplikasi Cek Produk dulu."); return }
        val sb = StringBuilder()
        for (n in ns) {
            val r = Rect(); n.getBoundsInScreen(r)
            sb.append(n.className).append(" | t=").append(n.text).append(" | d=").append(n.contentDescription)
                .append(" | id=").append(n.viewIdResourceName).append(" | click=").append(n.isClickable)
                .append(" | edit=").append(n.isEditable).append(" | ").append(r.toShortString()).append("\n")
        }
        clip(sb.toString())
        info("Diagnostik tersalin ke clipboard.")
    }

    // ---------- tempel / lanjut / stop ----------
    private fun bacaSalinan(onText: (String) -> Unit) {
        setFocusable(true)
        var attempt = 0
        fun tryRead() {
            var text = ""
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val c = cm.primaryClip
                if (c != null) {
                    val sb = StringBuilder()
                    for (i in 0 until c.itemCount) sb.append(c.getItemAt(i).coerceToText(this)).append('\n')
                    text = sb.toString()
                }
            } catch (e: Exception) {
            }
            attempt++
            if (text.isBlank() && attempt < 3) {
                ui.postDelayed({ tryRead() }, 350)
            } else {
                setFocusable(false)
                onText(text)
            }
        }
        ui.postDelayed({ tryRead() }, 300)
    }

    private fun masukkan(resume: Boolean) {
        info("Membaca salinan...")
        bacaSalinan { text ->
            val list = parsePlu(text)
            if (list.isEmpty() && pending.isEmpty()) {
                info("Salinan kosong / tidak terbaca. Salin daftar PLU dulu, lalu tekan lagi.")
            } else {
                enqueue(list, resume)
            }
        }
    }

    private fun stopSekarang() {
        if (!running && !scanning) { info("Tidak ada proses yang berjalan."); return }
        stopFlag = true
        info("⏸ Menghentikan setelah langkah ini selesai...")
    }

    private fun cekSekarang() {
        if (cur.isEmpty()) { info("Ketik PLU dulu."); return }
        val v = cur.toString()
        cur.setLength(0)
        enqueue(listOf(v), false)
        updInput()
    }

    // ---------- antrian anti-duplikat ----------
    fun startBatch(list: List<String>): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ui.post { startBatch(list) }
            return true
        }
        enqueue(list, false)
        return true
    }

    private fun enqueue(list: List<String>, resume: Boolean) {
        if (scanning) { info("Sedang menyalin PLU rak. Tunggu selesai dulu."); return }
        var added = 0
        var skipDone = 0
        var skipQueue = 0
        var start = false
        var total = 0
        synchronized(lock) {
            val queued = HashSet<String>()
            for (q in pending) queued.add(norm(q))
            for (raw in list) {
                val p = digits(raw)
                if (p.isEmpty()) continue
                val k = norm(p)
                when {
                    finished.contains(k) -> skipDone++
                    queued.contains(k) -> skipQueue++
                    else -> { pending.add(p); queued.add(k); added++ }
                }
            }
            if (pending.isNotEmpty()) {
                if (!running) {
                    running = true
                    stopFlag = false
                    start = true
                    batchTotal = pending.size
                    batchDone = 0
                } else {
                    stopFlag = false
                    batchTotal += added
                }
            }
            total = pending.size
        }
        savePending()

        val msg = if (total == 0) {
            "Semua PLU sudah ada di rekap. Tidak ada yang perlu dicek."
        } else {
            val head = if (added == 0) "Melanjutkan sisa $total PLU" else "$added PLU masuk antrian"
            val tail = ArrayList<String>()
            if (skipDone > 0) tail.add("$skipDone sudah ada (dilewati)")
            if (skipQueue > 0) tail.add("$skipQueue dobel")
            if (tail.isEmpty()) head else head + " · " + tail.joinToString(" · ")
        }
        info(msg)
        toast(msg)
        if (start) Thread { worker() }.apply { isDaemon = true }.start()
        updInput()
        updProgress()
    }

    // ---------- salin PLU satu rak (scroll otomatis) ----------
    private val pluRegex = Regex("\\d{4,9}")

    private fun salinPluRak() {
        if (running) { info("Cek PLU sedang jalan. Tekan STOP dulu."); return }
        if (scanning) { info("Penyalinan rak sedang berjalan."); return }
        if (targetRoot() == null) { info("Buka halaman PER-RAK dulu."); return }
        scanning = true
        stopFlag = false
        info("⇣ Mulai membaca rak...")
        Thread { scanRak() }.apply { isDaemon = true }.start()
    }

    private fun scrollNode(ns: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var area = 0L
        for (n in ns) {
            if (!n.isScrollable) continue
            val r = Rect(); n.getBoundsInScreen(r)
            val a = r.width().toLong() * r.height()
            if (a > area) { area = a; best = n }
        }
        return best
    }

    private fun swipeUp(n: AccessibilityNodeInfo?): Boolean {
        val r = Rect()
        if (n != null) n.getBoundsInScreen(r)
        else r.set(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val x = r.exactCenterX()
        val path = Path().apply {
            moveTo(x, r.top + r.height() * 0.8f)
            lineTo(x, r.top + r.height() * 0.2f)
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 350)).build()
        return dispatchGesture(g, null, null)
    }

    private fun scanRak() {
        val found = LinkedHashSet<String>()
        var msg = ""
        try {
            // 1) naik ke paling atas dulu supaya semua PLU rak ikut
            var guard = 0
            while (!stopFlag && guard < 80) {
                val sc = scrollNode(fresh()) ?: break
                if (!sc.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) break
                Thread.sleep(250)
                guard++
            }

            // 2) baca kolom PLU, scroll ke bawah sampai habis
            var colX = -1
            var headBottom = 0
            var idle = 0
            var pages = 0
            while (!stopFlag && pages < 500) {
                val ns = fresh()
                val hdr = ns.firstOrNull { txt(it).equals("PLU", true) && !it.isEditable }
                if (hdr != null) {
                    val hr = Rect(); hdr.getBoundsInScreen(hr)
                    colX = hr.centerX(); headBottom = hr.bottom
                }
                val before = found.size
                for (n in ns) {
                    val t = txt(n) ?: continue
                    if (!pluRegex.matches(t)) continue
                    if (!n.isVisibleToUser) continue
                    val r = Rect(); n.getBoundsInScreen(r)
                    val byId = n.viewIdResourceName?.endsWith("plu", true) == true
                    val byPos = colX >= 0 && r.top >= headBottom &&
                        kotlin.math.abs(r.centerX() - colX) <= dp(26)
                    if (byId || byPos) found.add(t)
                }
                info("⇣ Membaca rak...  ${found.size} PLU")
                if (pages == 0 && found.isEmpty()) {
                    msg = "Kolom PLU tidak terbaca. Pastikan halaman PER-RAK terbuka & daftar tampil. " +
                        "Tahan tombol — untuk diagnostik."
                    break
                }
                if (found.size == before) idle++ else idle = 0
                if (idle >= 3) break

                val sc = scrollNode(ns)
                val moved = if (sc != null) sc.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                else swipeUp(null)
                pages++
                if (!moved) break          // sudah mentok di bawah
                Thread.sleep(700)
            }
        } catch (e: Closed) {
            msg = "Aplikasi tertutup di tengah jalan."
        } catch (e: Throwable) {
            msg = "Terhenti (${e.message ?: "error"})."
        } finally {
            scanning = false
        }
        val n = found.size
        if (n > 0) {
            try { clip(found.joinToString("\n")) } catch (e: Exception) { }
        }
        val m = when {
            n > 0 && stopFlag -> "⏸ Dihentikan. $n PLU tersalin."
            n > 0 -> "✓ $n PLU rak tersalin. Buka Cek Produk lalu tekan ▶ LANJUT."
            else -> msg.ifEmpty { "Tidak ada PLU terbaca." }
        }
        ui.post { tvInfo.text = m }
        toast(m)
    }

    // ---------- pekerja ----------
    private fun waitApp(): Boolean {
        while (!stopFlag) {
            if (targetRoot() != null) return true
            info("Buka aplikasi Cek Produk... (menunggu)")
            Thread.sleep(800)
        }
        return false
    }

    private fun worker() {
        var done = 0
        var failed = 0
        var msg = ""
        var released = false
        try {
            loop@ while (true) {
                var item: String? = null
                var stop = false
                synchronized(lock) {
                    if (stopFlag) {
                        stop = true; running = false; released = true
                    } else {
                        item = pending.peek()
                        if (item == null) { running = false; released = true }
                    }
                }
                if (stop) {
                    msg = if (pending.isEmpty()) "Dihentikan."
                    else "⏸ Dijeda · sisa ${pending.size}. Tekan ▶ LANJUT."
                    break
                }
                val plu = item ?: break
                val g = gen

                if (!waitApp()) continue
                info("▶ ${batchDone + 1}/$batchTotal  ·  $plu   (sisa ${maxOf(0, pending.size - 1)})")

                var row: Row? = null
                var tries = 0
                var infra = 0
                while (row == null) {
                    if (stopFlag) break
                    try {
                        row = doCek(plu)
                    } catch (e: Closed) {
                        if (!waitApp()) break
                    } catch (e: Fatal) {
                        infra++
                        if (infra >= 15) {
                            msg = "⏸ Layar Cek Produk tidak dikenali. Buka halaman cek PLU, lalu tekan ▶ LANJUT."
                            break@loop
                        }
                        info("Menunggu layar siap... (${e.message}) [$infra/15]")
                        Thread.sleep(1500)
                    } catch (e: Exception) {
                        tries++
                        if (tries >= 2) row = Row(plu, "-", NOT_FOUND, "-", plu)
                        else Thread.sleep(600)
                    }
                }
                val r = row ?: continue
                if (g != gen) continue

                val ok = !r.failed
                synchronized(lock) {
                    pending.remove(plu)
                    batchDone++
                    if (ok) markDone(plu, r.plu, r.barcode)
                }
                done++
                if (!ok) failed++
                savePending()
                ui.post { addRow(r); refresh(); updInput(); updProgress() }
            }
        } catch (e: Throwable) {
            msg = "⏸ Terhenti (${e.message ?: "error"}). Tekan ▶ LANJUT."
        } finally {
            if (!released) synchronized(lock) { running = false }
        }
        val m = if (msg.isNotEmpty()) msg
        else "✓ Selesai · $done PLU diproses" + (if (failed > 0) " · $failed gagal" else "") + ". Tekan SALIN."
        ui.post {
            if (!running) tvInfo.text = m
            updInput()
            updProgress()
        }
    }

    // dipanggil di thread utama
    private fun addRow(r: Row) {
        val k = norm(r.id)
        rows.removeAll { it.failed && (norm(it.id) == k || norm(it.plu) == k) }
        val dupe = !r.failed && rows.any { !it.failed && norm(it.plu) == norm(r.plu) }
        if (!dupe) rows.add(r)
        save()
    }

    // ---------- baca layar aplikasi ----------
    private fun idNode(ns: List<AccessibilityNodeInfo>, short: String): AccessibilityNodeInfo? =
        ns.firstOrNull { it.viewIdResourceName == "$PKG:id/$short" }

    private fun valOf(ns: List<AccessibilityNodeInfo>, short: String, label: String): String? =
        idNode(ns, short)?.let { txt(it) } ?: field(ns, label)

    private fun same(a: String?, b: String): Boolean {
        if (a == null) return false
        val d = digits(a)
        return d.isNotEmpty() && norm(d) == norm(b)
    }

    private fun doCek(plu: String): Row {
        var ns = fresh()
        val closeBtn = idNode(ns, "imgaeclose")
        if (closeBtn != null) {
            click(closeBtn)
            Thread.sleep(500)
            ns = fresh()
        }
        val input = idNode(ns, "Ed_input")
            ?: ns.firstOrNull { it.isEditable || it.className?.toString()?.endsWith("EditText") == true }
            ?: throw Fatal("kolom input tidak ketemu")
        val before = valOf(ns, "tv_plu", "PLU")
        if (!setText(input, plu)) throw Fatal("gagal mengisi kolom PLU")
        Thread.sleep(300)

        ns = fresh()
        val cek = idNode(ns, "btn_cek") ?: findBtn(ns, "CEK") ?: throw Fatal("tombol CEK tidak ketemu")
        click(cek)

        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start < 6000) {
            Thread.sleep(400)
            ns = fresh()
            val p = valOf(ns, "tv_plu", "PLU")
            if (p.isNullOrBlank() || p == "0") continue
            val waited = SystemClock.uptimeMillis() - start
            val changed = p != before
            val matches = same(p, plu) || same(valOf(ns, "tv_barcode", "Barcode"), plu)
            if (changed || (waited >= 1200 && matches)) {
                Thread.sleep(300)
                ns = fresh()
                var bar = ""
                var nama = ""
                var oh = ""
                var k = 0
                while (k < 4) {
                    bar = valOf(ns, "tv_barcode", "Barcode") ?: ""
                    nama = valOf(ns, "tv_descp", "Description") ?: ""
                    oh = valOf(ns, "tv_OH", "On Hand") ?: ""
                    if (nama.isNotBlank()) break
                    Thread.sleep(300)
                    ns = fresh()
                    k++
                }
                val pluFinal = valOf(ns, "tv_plu", "PLU") ?: p
                return Row(
                    clean(pluFinal), clean(bar).ifEmpty { "-" }, clean(nama), clean(oh).ifEmpty { "-" }, plu
                )
            }
        }
        throw Exception("Hasil tidak terbaca")
    }

    private fun appRoots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try {
            for (w in windows) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val r = w.root ?: continue
                if (r.packageName?.toString() == packageName) continue
                out.add(r)
            }
        } catch (e: Exception) {
        }
        return out
    }

    private fun targetRoot(): AccessibilityNodeInfo? = appRoots().firstOrNull()

    private fun fresh(): List<AccessibilityNodeInfo> {
        val roots = appRoots()
        if (roots.isEmpty()) throw Closed()
        val out = ArrayList<AccessibilityNodeInfo>()
        for (r in roots) out.addAll(collect(r))
        return out
    }

    private fun collect(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            out.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return out
    }

    private fun txt(n: AccessibilityNodeInfo): String? =
        (n.text ?: n.contentDescription)?.toString()?.trim()

    private fun findBtn(ns: List<AccessibilityNodeInfo>, label: String): AccessibilityNodeInfo? =
        ns.firstOrNull { txt(it).equals(label, true) }

    private fun field(ns: List<AccessibilityNodeInfo>, label: String): String? {
        val lab = ns.firstOrNull { txt(it).equals(label, true) } ?: return null
        val lr = Rect(); lab.getBoundsInScreen(lr)
        var best: AccessibilityNodeInfo? = null
        var bestLeft = Int.MAX_VALUE
        for (n in ns) {
            if (n === lab) continue
            if (txt(n).isNullOrEmpty()) continue
            val r = Rect(); n.getBoundsInScreen(r)
            if (r.left >= lr.right - 2 && r.centerY() >= lr.top && r.centerY() <= lr.bottom && r.left < bestLeft) {
                best = n; bestLeft = r.left
            }
        }
        return best?.let { txt(it) }
    }

    private fun setText(n: AccessibilityNodeInfo, t: String): Boolean {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val b = Bundle()
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t)
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true
        clip(t)
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    private fun click(n: AccessibilityNodeInfo): Boolean {
        var c: AccessibilityNodeInfo? = n
        while (c != null) {
            if (c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            c = c.parent
        }
        val r = Rect(); n.getBoundsInScreen(r)
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build()
        return dispatchGesture(g, null, null)
    }
}
