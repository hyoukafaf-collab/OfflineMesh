package com.offlinemesh.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.offlinemesh.core.mesh.Crypto

// Cau noi tu man hinh ra ngoai: lay du lieu ung dung va chuyen sang man hinh khac
interface Host {
    val context: Context
    val app: MeshApp
    fun go(next: Screen)
    fun askBluetooth()      // xin quyen / bat Bluetooth / mo cai dat Vi tri tuy trang thai hien tai
    fun askBackground()     // dich vu chay nen chua chay thi bat lai; dang chay thi mo hop thoai bo toi uu pin
    fun refresh()           // ve lai khung (thanh tab, dong trang thai) va man hinh hien tai, vd sau khi them ban / doi ten
    fun scanQr()            // mo camera quet ma QR cua ban be, ket qua dua ve man Ma QR (AccountScreen.onScanned)
    fun pickImage()         // mo trinh chon anh cua he thong, ket qua dua ve man nhan rieng dang mo (PrivateScreen.onImage)
}

/**
 * Moi man hinh la mot trang thai cua may trang thai:
 *      AccountScreen --(nut)--> PublicScreen --(Quay lai / Back)--> AccountScreen
 *      MainActivity chi giu man hinh hien tai, cac man hinh tu goi nhau qua host.go()
 *      Them man moi = them 1 lop con + 1 nut o man dan toi no
 */
// AccountScreen --(Nhan rieng)--> PrivateScreen --(Quay lai / Back)--> AccountScreen
// Hien tai: khung chung (thanh tren + thanh tab thu gon duoc) nam o Shell, man hinh chi dung phan noi dung ben phai
//      Thanh tab: [QR] -> AccountScreen, Cong khai -> PublicScreen, Ban be -> PrivateScreen(lien he)
abstract class Screen(protected val host: Host) {
    companion object {
        // Bang mau giong app chinh: nen toi, chu xanh ngoc
        val BG = Color.rgb(18, 26, 25)              // nen
        val BAR = Color.rgb(27, 36, 34)             // thanh tren, thanh tab
        val SELECT = Color.rgb(43, 74, 70)          // muc dang chon tren thanh tab
        val MINE = Color.rgb(44, 72, 68)            // bong tin cua minh
        val OTHER = Color.rgb(24, 32, 31)           // bong tin nguoi khac
        val LINE = Color.rgb(51, 64, 61)            // vien
        val TEXT = Color.rgb(230, 237, 235)         // chu chinh
        val FAINT = Color.rgb(138, 152, 149)        // chu mo
        val ACCENT = Color.rgb(127, 212, 196)       // xanh ngoc
        val WARN = Color.rgb(242, 179, 168)         // canh bao (hong cam)

        const val IMAGE_DP = 240                    // be rong anh trong bong tin (dp)
    }

    protected val ctx: Context get() = host.context

    // tieu de tren thanh tren va muc dang chon tren thanh tab (Shell doc)
    open val title: String = ""
    open val railKey: String? = null

    //-------- Ham dung view --------
    // Doi dp sang pixel theo mat do man hinh
    protected fun dp(n: Int): Int = (n * ctx.resources.displayMetrics.density).toInt()

    protected fun column(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    // Nen bo tron (vien tuy chon)
    protected fun round(fill: Int, stroke: Int = 0, radiusDp: Int = 16): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    protected fun label(text: String, size: Float = 14f, bold: Boolean = false, gray: Boolean = false): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = size
            if(bold) setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (gray) FAINT else TEXT)
            setPadding(0, dp(4), 0, dp(4))
        }

    protected fun button(text: String, onClick: () -> Unit): Button =
        Button(ctx).apply {
            this.text = text
            isAllCaps = false
            setTextColor(TEXT)
            background = round(SELECT, radiusDp = 24)
            setOnClickListener { onClick() }
        }

    // O nhap bo tron
    protected fun input(hint: String): EditText = EditText(ctx).apply {
        this.hint = hint
        setTextColor(TEXT)
        setHintTextColor(FAINT)
        background = round(BG, LINE, 24)
        setPadding(dp(16), dp(10), dp(16), dp(10))
    }

    //-------- Ten tam --------
    // Ten tam khi chua biet ten that cua lien he (them tu tin cong khai, hoac the khong ghi ten)
    protected fun autoName(pub: ByteArray): String = "Bạn " + Crypto.fingerprintOf(pub).take(4)

    //-------- Sao chep --------
    protected fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

    // Chep chu vao bo nho tam
    protected fun copy(text: String, note: String = "Đã sao chép") {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("OfflineMesh", text))
        toast(note)
    }

    //-------- Khung tro chuyen (dung chung cho Cong khai va Nhan rieng) --------
    // Cac phan cua 1 man tro chuyen ma man hinh con can giu lai
    protected class Chat(val root: View, val scroll: ScrollView, val list: LinearLayout, val input: EditText, val counter: TextView)

    // 1 bong tin: tin minh ben phai, tin nguoi khac ben trai; bam giu de sao chep noi dung
    // head: dong nguoi gui (null = khong hien), onHead: bam vao dong nguoi gui
    // image: tin anh (khac null thi hien anh thay cho chu, khong co sao chep)
    protected fun bubble(mine: Boolean, head: String?, text: String, meta: String, onHead: (() -> Unit)? = null, image: Bitmap? = null): View {
        val box = column().apply {
            background = if (mine) round(MINE) else round(OTHER, LINE)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        if (head != null) box.addView(label(head, 13f, bold = true).apply {
            setTextColor(ACCENT)
            if (onHead != null) setOnClickListener { onHead() }
        })
        if (image != null) {
            // phong anh nho len rong IMAGE_DP, giu ti le
            val w = dp(IMAGE_DP)
            box.addView(ImageView(ctx).apply {
                setImageBitmap(image)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(w, maxOf(1, w * image.height / maxOf(1, image.width))).apply { topMargin = dp(2) })
        } else {
            box.addView(label(text, 16f).apply { maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.72).toInt() })
        }
        box.addView(label(meta, 12f, gray = true))
        if (image == null) box.setOnLongClickListener {
            copy(text)
            true
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.START
            setPadding(0, dp(4), 0, dp(4))
            addView(box)
        }
    }

    // Dung man tro chuyen: dong gioi thieu tren cung, danh sach tin (cuon), dong nhac + o nhap + nut Gui o duoi
    // action: view nho cuoi dong gioi thieu (vd "⋮" mo menu Doi ten / Xoa ban o nhan rieng), null = khong co
    // tool: view nho ben trai o nhap (vd nut gui anh o nhan rieng), null = khong co
    protected fun chatView(info: String, reminder: String, hint: String, max: Int, action: View? = null, tool: View? = null, onSend: (String) -> Unit): Chat {
        val root = column()
        root.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(4), dp(2))
            addView(label(info, 12f, gray = true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (action != null) addView(action)
        })
        val list = column().apply { setPadding(dp(12), 0, dp(12), dp(8)) }
        val scroll = ScrollView(ctx).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val counter = label("", 11f, gray = true)
        val tips = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(4), dp(12), 0)
            addView(label(reminder, 11f, gray = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(counter)
        }
        val field = input(hint).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 4
        }
        // dem byte UTF-8, chi hien khi gan cham gioi han
        field.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val n = field.text.toString().trim().toByteArray(Charsets.UTF_8).size
                counter.text = if (n > max * 4 / 5) "$n/$max" else ""
                counter.setTextColor(if (n > max) WARN else FAINT)
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        val send = Button(ctx).apply {
            text = "Gửi"
            isAllCaps = false
            setTextColor(BG)
            background = round(ACCENT, radiusDp = 24)
            setOnClickListener { onSend(field.text.toString()) }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
            if (tool != null) addView(tool)
            addView(field, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(send, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        }
        root.addView(tips)
        root.addView(row)
        return Chat(root, scroll, list, field, counter)
    }

    // Ve lai danh sach tin; chi cuon xuong cuoi khi so tin tang (dang doc tin cu thi khong bi keo xuong)
    protected fun fill(c: Chat, rows: List<View>, empty: String, lastCount: Int): Int {
        c.list.removeAllViews()
        if (rows.isEmpty()) c.list.addView(label(empty, 12f, gray = true).apply { gravity = Gravity.CENTER })
        for (r in rows) c.list.addView(r)
        if (rows.size > lastCount) c.scroll.post { c.scroll.fullScroll(View.FOCUS_DOWN) }
        return rows.size
    }

    //-------- Vong doi man hinh --------
    // Dung giao dien, goi moi lan vao man hinh
    abstract fun build(): View

    // App duoc mo lai: doc lai trang thai va ve lai (khong co bo hen gio quet lien tuc)
    open fun onShow() {}

    // Nut Back: true = man hinh tu xu ly, false = de app thoat
    open fun onBack(): Boolean = false
}