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
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class CekService : AccessibilityService() {

    companion object {
        var instance: CekService? = null
        const val PKG = "com.alfastore.ckexpired.v2"
    }

    data class Row(val plu: String, val barcode: String, val nama: String, val oh: String)
    class Fatal(msg: String) : Exception(msg)

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var panel: LinearLayout? = null
    private lateinit var tvInfo: TextView
    private lateinit var tvRekap: TextView
    private lateinit var body: LinearLayout
    private lateinit var cbLov: CheckBox
    private lateinit var tvCur: TextView
    private lateinit var tvQueue: TextView
    private val pending = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val lock = Any()
    private var lp: WindowManager.LayoutParams? = null
    private var running = false
    private val cur = StringBuilder()
    private lateinit var btnHapus: Button
    private val rows = ArrayList<Row>()
    @Volatile private var stopFlag = false
    private var hapusArmed = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        load()
        buildPanel()
        showPanel()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopFlag = true
        hidePanel()
        instance = null
        return super.onUnbind(intent)
    }

    // ---------- penyimpanan rekap ----------
    private fun load() {
        rows.clear()
        val s = getSharedPreferences("rekap", Context.MODE_PRIVATE).getString("data2", "") ?: ""
        for (line in s.split("\n")) {
            val p = line.split("\t")
            if (p.size == 4) rows.add(Row(p[0], p[1], p[2], p[3]))
        }
    }

    private fun save() {
        val s = rows.joinToString("\n") { it.plu + "\t" + it.barcode + "\t" + it.nama + "\t" + it.oh }
        getSharedPreferences("rekap", Context.MODE_PRIVATE).edit().putString("data2", s).apply()
    }

    // ---------- panel melayang ----------
    private fun btn(label: String, weight: Float, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            minHeight = 0
            minimumHeight = dp(36)
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            setOnClickListener { onClick() }
        }
    }

    private fun keyBtn(t: String): Button {
        return btn(t, 1f) {
            when (t) {
                "⌫" -> if (cur.isNotEmpty()) cur.deleteCharAt(cur.length - 1)
                "CEK" -> cekSekarang()
                "C" -> cur.setLength(0)
                else -> cur.append(t)
            }
            updInput()
        }.apply { textSize = 16f; minimumHeight = dp(40) }
    }

    private fun updInput() {
        tvCur.text = if (cur.isEmpty()) "Ketik PLU / barcode..." else cur.toString()
        tvQueue.text = "Antrian: ${pending.size}"
    }

    private fun setFocusable(on: Boolean) {
        val p = lp ?: return
        p.flags = if (on) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        panel?.let { if (it.isAttachedToWindow) wm.updateViewLayout(it, p) }
    }

    private fun tempel() {
        info("Membaca salinan...")
        setFocusable(true)
        ui.postDelayed({
            var text = ""
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val c = cm.primaryClip
                if (c != null && c.itemCount > 0) text = c.getItemAt(0).coerceToText(this).toString()
            } catch (e: Exception) {
            }
            setFocusable(false)
            val list = text.split(Regex("[\\s,;]+"))
                .map { it.filter { ch -> ch.isDigit() } }.filter { it.isNotEmpty() }.distinct()
            if (list.isEmpty()) {
                info("Salinan kosong / tidak terbaca. Tempel lewat aplikasi Auto Cek PLU.")
            } else {
                startBatch(list)
                info("${list.size} PLU dari salinan masuk antrian.")
            }
        }, 300)
    }

    private fun cekSekarang() {
        if (cur.isEmpty()) { info("Ketik PLU dulu."); return }
        val v = cur.toString()
        cur.setLength(0)
        startBatch(listOf(v))
        updInput()
    }

    private fun buildPanel() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F5FFFFFF"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(2), Color.parseColor("#9B0000"))
            }
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(TextView(this).apply {
            text = "Auto Cek PLU"
            setTextColor(Color.parseColor("#9B0000"))
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(btn("–", 0f) {
            body.visibility = if (body.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT) })
        root.addView(header)

        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        tvInfo = TextView(this).apply { text = "Siap. Ketik PLU lalu tekan CEK, langsung jalan. Boleh ketik PLU lagi saat berjalan."; textSize = 12f; setTextColor(Color.DKGRAY) }
        body.addView(tvInfo)

        val inRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tvCur = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.BLACK)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.GRAY)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        inRow.addView(tvCur)
        inRow.addView(keyBtn("⌫").apply { layoutParams = LinearLayout.LayoutParams(dp(56), LinearLayout.LayoutParams.WRAP_CONTENT) })
        body.addView(inRow)
        tvQueue = TextView(this).apply { textSize = 12f; setTextColor(Color.parseColor("#9B0000")) }
        body.addView(tvQueue)

        for (labels in listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("C", "0", "CEK"))) {
            val kr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (t in labels) kr.addView(keyBtn(t))
            body.addView(kr)
        }

        val c1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        c1.addView(btn("TEMPEL", 1f) { tempel() })
        c1.addView(btn("STOP", 1f) { stopFlag = true; info("Menghentikan...") })
        body.addView(c1)

        tvRekap = TextView(this).apply { textSize = 12f; setTextColor(Color.BLACK) }
        val sv = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90))
            addView(tvRekap)
        }
        body.addView(sv)

        val c2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        c2.addView(btn("SALIN", 1f) { salin() })
        btnHapus = btn("HAPUS", 1f) { hapus() }
        c2.addView(btnHapus)
        c2.addView(btn("DUMP", 1f) { dump() })
        body.addView(c2)

        root.addView(body)
        panel = root
        refresh()
        updInput()
    }

    fun showPanel() {
        val p = panel ?: return
        if (p.isAttachedToWindow) return
        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            dm.widthPixels - dp(16),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = (dm.heightPixels * 0.2).toInt()
        }
        lp = params
        wm.addView(p, params)
    }

    fun hidePanel() {
        val p = panel ?: return
        if (p.isAttachedToWindow) wm.removeView(p)
    }

    private fun info(s: String) { ui.post { tvInfo.text = s } }

    private fun refresh() {
        val sb = StringBuilder()
        sb.append("Total: ").append(rows.size).append("\n")
        var i = rows.size
        for (r in rows.reversed()) {
            sb.append(i).append(". ").append(r.plu).append(" | ").append(r.barcode).append(" | ")
                .append(r.nama).append(" | OH ").append(r.oh).append("\n")
            i--
        }
        tvRekap.text = sb.toString()
    }

    private fun clip(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("rekap", text))
    }

    private fun salin() {
        if (rows.isEmpty()) { info("Rekap masih kosong."); return }
        clip(rows.joinToString("\n") { it.plu + " | " + it.barcode + " | " + it.nama + " | " + it.oh })
        info("Tersalin ${rows.size} baris.")
    }

    private fun hapus() {
        if (!hapusArmed) {
            hapusArmed = true
            btnHapus.text = "YAKIN?"
            ui.postDelayed({ hapusArmed = false; btnHapus.text = "HAPUS" }, 3000)
        } else {
            hapusArmed = false
            btnHapus.text = "HAPUS"
            rows.clear(); save(); refresh(); info("Rekap dihapus.")
        }
    }

    private fun dump() {
        if (targetRoot() == null) { info("Buka aplikasi Cek Produk dulu."); return }
        val sb = StringBuilder()
        for (n in fresh()) {
            val r = Rect(); n.getBoundsInScreen(r)
            sb.append(n.className).append(" | t=").append(n.text).append(" | d=").append(n.contentDescription)
                .append(" | id=").append(n.viewIdResourceName).append(" | click=").append(n.isClickable)
                .append(" | edit=").append(n.isEditable).append(" | ").append(r.toShortString()).append("\n")
        }
        clip(sb.toString())
        info("Dump tersalin. Tempel & kirim ke Claude.")
    }

    // ---------- proses batch ----------
    fun startBatch(list: List<String>): Boolean {
        var startWorker = false
        synchronized(lock) {
            for (p in list) if (!pending.contains(p)) pending.add(p)
            if (!running) { running = true; startWorker = true }
        }
        if (startWorker) {
            stopFlag = false
            Thread { worker() }.start()
        }
        ui.post { updInput() }
        return true
    }

    private fun worker() {
        var fails = 0
        var done = 0
        var msg = ""
        var released = false
        try {
            while (true) {
                if (stopFlag) { pending.clear(); msg = "Dihentikan. $done selesai."; break }
                var next: String? = null
                synchronized(lock) {
                    next = pending.poll()
                    if (next == null) { running = false; released = true }
                }
                val item = next ?: break
                var waited = 0
                while (targetRoot() == null && !stopFlag && waited < 120000) {
                    info("Buka aplikasi Cek Produk...")
                    Thread.sleep(1000); waited += 1000
                }
                if (stopFlag) continue
                info("${done + 1}: mencari $item (sisa ${pending.size})")
                val row: Row = try {
                    val r = doCek(item, false); fails = 0; r
                } catch (e: Fatal) {
                    throw e
                } catch (e: Exception) {
                    fails++
                    if (fails >= 3) throw Fatal("3 PLU gagal berturut-turut. Tekan DUMP lalu kirim ke Claude.")
                    Row(item, "-", "TIDAK DITEMUKAN / TIDAK TERBACA", "-")
                }
                done++
                ui.post { rows.add(row); save(); refresh(); updInput() }
            }
        } catch (e: Exception) {
            pending.clear()
            msg = "Berhenti: " + (e.message ?: "error")
        } finally {
            if (!released) synchronized(lock) { running = false }
        }
        val m = if (msg.isEmpty()) "Selesai. $done PLU diproses. Tekan SALIN." else msg
        ui.post { tvInfo.text = m; updInput() }
    }

    private fun cekWithFallback(plu: String, useLov: Boolean): Row {
        return doCek(plu, false)
    }

    private fun idNode(ns: List<AccessibilityNodeInfo>, short: String): AccessibilityNodeInfo? =
        ns.firstOrNull { it.viewIdResourceName == "$PKG:id/$short" }

    private fun valOf(ns: List<AccessibilityNodeInfo>, short: String, label: String): String? =
        idNode(ns, short)?.let { txt(it) } ?: field(ns, label)

    private fun doCek(plu: String, useLov: Boolean): Row {
        var ns = fresh()
        val closeBtn = idNode(ns, "imgaeclose")
        if (closeBtn != null) {
            click(closeBtn)
            Thread.sleep(500)
            ns = fresh()
        }
        val input = idNode(ns, "Ed_input")
            ?: ns.firstOrNull { it.isEditable || it.className?.toString()?.endsWith("EditText") == true }
            ?: throw Fatal("Kolom input tidak ketemu. Tekan DUMP.")
        val before = valOf(ns, "tv_plu", "PLU")
        if (!setText(input, plu)) throw Fatal("Gagal mengisi PLU. Tekan DUMP.")
        Thread.sleep(300)

        if (useLov) {
            ns = fresh()
            val lov = idNode(ns, "btn_lov") ?: findBtn(ns, "LOV") ?: throw Fatal("Tombol LOV tidak ketemu. Tekan DUMP.")
            click(lov)
            Thread.sleep(900)
        }
        ns = fresh()
        val cek = idNode(ns, "btn_cek") ?: findBtn(ns, "CEK") ?: throw Fatal("Tombol CEK tidak ketemu. Tekan DUMP.")
        click(cek)

        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start < 6000) {
            Thread.sleep(500)
            ns = fresh()
            val p = valOf(ns, "tv_plu", "PLU")
            val waited = SystemClock.uptimeMillis() - start
            if (!p.isNullOrBlank() && p != "0" && (p != before || waited >= 2000)) {
                Thread.sleep(300)
                ns = fresh()
                val bar = valOf(ns, "tv_barcode", "Barcode") ?: ""
                val nama = valOf(ns, "tv_descp", "Description") ?: ""
                val oh = valOf(ns, "tv_OH", "On Hand") ?: ""
                return Row(p, bar, nama, oh)
            }
        }
        throw Exception("Hasil tidak terbaca")
    }

    private fun appRoots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (w in windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            if (r.packageName?.toString() == packageName) continue
            out.add(r)
        }
        return out
    }

    private fun targetRoot(): AccessibilityNodeInfo? = appRoots().firstOrNull()

    private fun fresh(): List<AccessibilityNodeInfo> {
        val roots = appRoots()
        if (roots.isEmpty()) throw Fatal("Aplikasi Cek Produk tidak terbuka.")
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
