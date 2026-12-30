package com.offlinemesh.app

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Khung chung cua app (giong app chinh)
 *      Thanh tren: nut ☰ (an / hien han thanh tab), tieu de man hinh, so may gan
 *      Dong trang thai (chi hien khi can): Bluetooth chua chay, dich vu chay nen chua bat -> bam vao de xu ly
 *      Thanh tab ben trai: [QR] ma cua toi, Cong khai, Ban be (nhung nguoi da trao khoa)
 *      Man hinh rong (may tinh bang): mo san thanh tab. Dien thoai: an san, chon muc xong tu an
 */
// Dong chay nen: chi bao "chua bat" khi dich vu that su khong chay; dich vu da chay ma chua tat toi uu pin chi la goi y nhe, an duoc (x)
class Shell(private val host: Host) {
    companion object {
        const val RAIL_DP = 128         // be rong thanh tab
        const val WIDE_DP = 600         // man hinh rong tu muc nay thi mo san thanh tab
    }

    private val ctx = host.context
    private val density = ctx.resources.displayMetrics.density
    private val wide = ctx.resources.displayMetrics.widthPixels / density >= WIDE_DP

    private var current: Screen? = null
    private var railOpen = wide

    private val title: TextView
    private val peers: TextView
    private val btLine: TextView
    private val bgLine: TextView
    private val bgRow: LinearLayout
    private val bgClose: TextView
    private val rail: LinearLayout
    private val railBox: ScrollView
    private val content: FrameLayout
    val root: View

    //-------- Ham ho tro --------
    private fun dp(n: Int): Int = (n * density).toInt()

    private fun text(s: String, size: Float, color: Int = Screen.TEXT, bold: Boolean = false): TextView = TextView(ctx).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT_BOLD)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    //-------- Bieu tuong QR (ve bang code, khong can tep anh) --------
    private class QrIcon(color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

        // 1 o vuong dinh vi cua ma QR: khung 3x3 o + 1 o dac o giua
        private fun finder(c: Canvas, x: Float, y: Float, m: Float) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = m * 0.8f
            c.drawRect(x + m * 0.4f, y + m * 0.4f, x + m * 2.6f, y + m * 2.6f, paint)
            paint.style = Paint.Style.FILL
            c.drawRect(x + m, y + m, x + m * 2, y + m * 2, paint)
        }

        override fun draw(c: Canvas) {
            val m = bounds.width() / 7f
            val x = bounds.left.toFloat()
            val y = bounds.top.toFloat()
            finder(c, x, y, m)
            finder(c, x + m * 4, y, m)
            finder(c, x, y + m * 4, m)
            paint.style = Paint.Style.FILL
            for ((i, j) in listOf(4 to 4, 6 to 4, 5 to 5, 4 to 6, 6 to 6)) c.drawRect(x + m * i, y + m * j, x + m * (i + 1), y + m * (j + 1), paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    //-------- Thanh tab --------
    // An / hien han thanh tab
    private fun setRail(open: Boolean) {
        railOpen = open
        railBox.visibility = if (open) View.VISIBLE else View.GONE
    }

    // 1 muc tren thanh tab; muc dang chon co nen sang hon
    private fun railItem(label: String, key: String, icon: Drawable? = null, open: () -> Screen): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(12), dp(8), dp(12))
        if (current?.railKey == key) setBackgroundColor(Screen.SELECT)
        if (icon != null) addView(ImageView(ctx).apply { setImageDrawable(icon) }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(8) })
        addView(text(label, 15f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        setOnClickListener { host.go(open()) }
    }

    // Ve lai thanh tab: [QR] ma cua toi, Cong khai, Ban be + danh sach lien he
    private fun buildRail() {
        rail.removeAllViews()
        val app = host.app
        if (app.mesh == null) return
        rail.addView(railItem("Mã QR", "qr", QrIcon(Screen.ACCENT)) { AccountScreen(host) })
        rail.addView(railItem("Công khai", "public") { PublicScreen(host) })
        val friends = app.contacts
        rail.addView(text("Bạn bè (${friends.size})", 12f, Screen.FAINT).apply { setPadding(dp(12), dp(16), dp(8), dp(4)) })
        if (friends.isEmpty()) rail.addView(text("Chưa có. Quét hoặc dán mã ở mục Mã QR, hoặc thêm từ tin công khai.", 11f, Screen.FAINT).apply { setPadding(dp(12), 0, dp(8), dp(8)) })
        for (c in friends) rail.addView(railItem(c.name, "c:" + hex(c.publicKey)) { PrivateScreen(host, c) })
    }

    //-------- Dong trang thai --------
    // Noi dung dong chay nen (rong = khong hien)
    //      Thieu quyen Bluetooth thi dong Bluetooth o tren da bao, khong bao them o day
    //      Dich vu khong chay = van de that; dich vu chay ma chua tat toi uu pin = chi goi y
    private fun backgroundNote(app: MeshApp): String = when {
        app.mesh == null -> ""
        app.link?.hasPermissions() != true -> ""
        !app.serviceRunning -> "Chạy nền chưa bật: khi không mở app sẽ không nhận được tin. Bấm để bật."
        app.backgroundAllowed() || app.batteryHintHidden() -> ""
        else -> "Đang chạy nền. Một số máy (Samsung, Xiaomi...) vẫn tự tắt app, bấm để tắt tối ưu pin."
    }

    // So may gan tren thanh tren; dong nhac Bluetooth / chay nen chi hien khi co van de
    private fun updateStatus() {
        val app = host.app
        val link = app.link
        val n = link?.readyKeys?.size ?: 0
        val (msg, ok) = when (link?.state) {
            null -> Pair("", true)
            BleLink.State.RUNNING -> Pair("", true)
            BleLink.State.NO_PERMISSION -> Pair("Bluetooth chưa được cấp quyền. Bấm để cấp quyền.", false)
            BleLink.State.BLUETOOTH_OFF -> Pair("Bluetooth đang tắt, mở để gửi và nhận tin nhắn", false)
            BleLink.State.LOCATION_OFF -> Pair("Android 11 trở xuống: bật Vị trí để tìm máy xung quanh. Bấm để mở.", true)
            BleLink.State.NO_BLUETOOTH -> Pair("Máy không hỗ trợ Bluetooth LE", false)
        }
        peers.text = if (ok && link != null) "$n máy gần" else ""
        btLine.text = msg
        btLine.visibility = if (msg.isEmpty()) View.GONE else View.VISIBLE
        val bg = backgroundNote(app)
        bgLine.text = bg
        bgLine.setTextColor(if (app.serviceRunning) Screen.FAINT else Screen.WARN)
        bgClose.visibility = if (app.serviceRunning) View.VISIBLE else View.GONE      // chi goi y nhe moi cho an
        bgRow.visibility = if (bg.isEmpty()) View.GONE else View.VISIBLE
    }

    //-------- Dung khung --------
    init {
        val menu = text("☰", 24f).apply {
            setPadding(dp(16), dp(8), dp(12), dp(8))
            contentDescription = "Ẩn / hiện thanh tab"
            setOnClickListener { setRail(!railOpen) }
        }
        title = text("", 20f)
        peers = text("", 13f, Screen.ACCENT).apply { setPadding(dp(8), 0, dp(16), 0) }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Screen.BAR)
            minimumHeight = dp(56)
            addView(menu)
            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(peers)
        }
        btLine = text("", 12f, Screen.WARN).apply {
            setPadding(dp(16), dp(6), dp(16), dp(6))
            setOnClickListener { host.askBluetooth() }
        }
        bgLine = text("", 12f, Screen.FAINT).apply {
            setPadding(dp(16), dp(6), dp(8), dp(6))
            setOnClickListener { host.askBackground() }
        }
        bgClose = text("✕", 14f, Screen.FAINT).apply {
            setPadding(dp(12), dp(6), dp(16), dp(6))
            contentDescription = "Ẩn gợi ý"
            setOnClickListener {
                host.app.hideBatteryHint()
                refresh()
            }
        }
        bgRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(bgLine, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(bgClose)
        }
        rail = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        railBox = ScrollView(ctx).apply {
            setBackgroundColor(Screen.BAR)
            addView(rail)
        }
        content = FrameLayout(ctx)
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(railBox, LinearLayout.LayoutParams(dp(RAIL_DP), LinearLayout.LayoutParams.MATCH_PARENT))
            addView(content, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Screen.BG)
            addView(top)
            addView(btLine)
            addView(bgRow)
            addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            // Android 15+ ve app tran xuong duoi cac thanh he thong: cong phan bi che vao padding
            @Suppress("DEPRECATION")
            setOnApplyWindowInsetsListener { v, insets ->
                v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                insets
            }
        }
        setRail(railOpen)
    }

    //-------- Ham goi tu ben ngoai --------
    // Doi man hinh: thay phan noi dung, doi tieu de; dien thoai thi tu an thanh tab
    fun show(s: Screen) {
        current = s
        content.removeAllViews()
        content.addView(s.build(), FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        title.text = s.title
        if (!wide) setRail(false)
        refresh()
    }

    // Ve lai trang thai, thanh tab va man hinh hien tai
    fun refresh() {
        updateStatus()
        buildRail()
        current?.onShow()
    }
}