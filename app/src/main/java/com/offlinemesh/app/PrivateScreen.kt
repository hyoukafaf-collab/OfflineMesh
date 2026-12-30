package com.offlinemesh.app

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.TextView
import com.offlinemesh.core.mesh.Crypto
import com.offlinemesh.core.mesh.Mesh
import com.offlinemesh.core.mesh.SendResult
import com.offlinemesh.core.model.Contact
import com.offlinemesh.core.model.InMsg
import com.offlinemesh.core.model.MAX_BROADCAST
import com.offlinemesh.core.model.OutState
import com.offlinemesh.core.model.Outmsg
import com.offlinemesh.core.model.Type
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Nhan tin rieng voi 1 lien he (2 nguoi da co khoa cong khai cua nhau)
 *      Tin ma hoa bang khoa chung cua 2 nguoi, may trung chuyen chi chuyen tiep, khong doc duoc
 *      Nguoi nhan giai ma duoc thi tra ACK -> tin chuyen sang "da nhan"
 *      Hoi thoai gom tin minh gui (hang doi) va tin nhan duoc (hop thu den), moi nhat len tren
 */
// Ban giao dien moi: mo tu muc Ban be tren thanh tab; tin moi nhat o duoi giong ung dung nhan tin, bam giu de sao chep
// Them menu "⋮" cuoi dong gioi thieu: Doi ten (ten chi luu tren may nay) va Xoa ban (cat o menu + hoi lai, tranh bam nham khi dang nhan tin)
// Them gui anh: nut 🖼 ben trai o nhap -> chon anh -> nen WebP vua 1 tin (toi da Mesh.MAX_PRIVATE_IMAGE byte) -> gui loai IMAGE
//      ma hoa, chuyen tiep va tra ACK giong het tin chu; ben nhan giai nen byte thanh anh de hien
//      Gioi han tin moi (~15 KB): anh chup thuong nen duoc canh dai 640 - 800 px
class PrivateScreen(host: Host, private val contact: Contact) : Screen(host) {
    private companion object {
        val CHAT_TYPES = setOf(Type.TEXT, Type.IMAGE)                               // loai tin hien trong cuoc tro chuyen rieng
        const val LOAD_PX = 1600                                                    // doc anh goc thu nho ve canh dai khoang nay (px)
        val IMAGE_SIDES = intArrayOf(800, 640, 560, 480, 400, 320, 240, 160, 96)    // canh dai thu lan luot khi nen (px)
        val IMAGE_QUALITY = intArrayOf(70, 55, 40)                                  // chat luong WebP thu lan luot
        const val IMAGE_CACHE = 30                                                  // so anh da giai nen giu trong bo nho
    }

    override val title = contact.name
    override val railKey = "c:" + contact.publicKey.joinToString("") { "%02x".format(it) }

    private val app = host.app
    private val mesh: Mesh = app.mesh!!
    private val peerId = Crypto.idOf(contact.publicKey)
    private val fmt = SimpleDateFormat("HH:mm dd/MM", Locale.getDefault())

    private lateinit var chat: Chat
    private var shown = 0       // so tin dang hien (de biet co tin moi thi cuon xuong)
    // anh da giai nen theo nonce (hex), ve lai khong phai giai nen lai; chi giu IMAGE_CACHE anh dung gan nhat (anh lon ton bo nho)
    private val images = object : LinkedHashMap<String, Bitmap?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap?>?) = size > IMAGE_CACHE
    }

    //-------- Anh: doc, nen, giai nen --------
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // Android 7-8: doc goc xoay luu trong EXIF cua anh chup (Android 9+ ImageDecoder tu xoay)
    private fun exifDegrees(uri: Uri): Float = runCatching {
        ctx.contentResolver.openInputStream(uri)!!.use {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }
    }.getOrDefault(0f)

    // Doc anh tu uri, thu nho ngay luc doc (canh dai khoang LOAD_PX) de anh chup lon khong ton bo nho
    private fun loadImage(uri: Uri): Bitmap? {
        val cr = ctx.contentResolver
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE       // anh phan cung khong ve lai duoc bang Canvas
                val k = minOf(1f, LOAD_PX.toFloat() / maxOf(info.size.width, info.size.height))
                d.setTargetSize(maxOf(1, (info.size.width * k).roundToInt()), maxOf(1, (info.size.height * k).roundToInt()))
            }
        }
        // Android 7-8: chi giam duoc theo luy thua 2, giam toi khi canh dai con >= canh lon nhat se nen (IMAGE_SIDES[0])
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= IMAGE_SIDES[0]) sample *= 2
        val b = cr.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val deg = exifDegrees(uri)
        if (deg == 0f) return b
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg) }, true)
    }

    // Thu nho anh vao canh dai side px, ve len nen trang (bo kenh trong suot de anh nen nho hon)
    private fun fit(b: Bitmap, side: Int): Bitmap {
        val k = minOf(1f, side.toFloat() / maxOf(b.width, b.height))
        val w = maxOf(1, (b.width * k).roundToInt())
        val h = maxOf(1, (b.height * k).roundToInt())
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(Color.WHITE)
            drawBitmap(b, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        out.setHasAlpha(false)
        return out
    }

    // Nen WebP co mat du lieu (quality 0..100)
    @Suppress("DEPRECATION")
    private fun webp(b: Bitmap, quality: Int): ByteArray {
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        return ByteArrayOutputStream().also { b.compress(format, quality, it) }.toByteArray()
    }

    // Nen anh vua 1 tin: thu canh lon, chat luong cao truoc roi giam dan, lay ban dau tien <= MAX_PRIVATE_IMAGE byte
    //      Khong nen vua (rat hiem) thi tra ve null
    private fun encodeImage(uri: Uri): ByteArray? {
        val src = loadImage(uri) ?: return null
        for (side in IMAGE_SIDES) {
            val b = fit(src, side)
            for (q in IMAGE_QUALITY) {
                val bytes = webp(b, q)
                if (bytes.size <= Mesh.MAX_PRIVATE_IMAGE) return bytes
            }
        }
        return null
    }

    // Giai nen byte anh (luu trong truong text) thanh Bitmap, hong thi null
    //      RGB_565 (anh da bo kenh trong suot) ton nua bo nho; man hinh mat do thap thi giai nen nho lai vua be rong hien
    private fun imageOf(nonce: ByteArray, text: String): Bitmap? = images.getOrPut(hex(nonce)) {
        val b = Mesh.imageBytes(text)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= dp(IMAGE_DP)) sample *= 2
        BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    }

    //-------- Ve hoi thoai --------
    // Trang thai 1 tin minh gui
    private fun stateText(m: Outmsg, now: Long): String = when (m.state(now)) {
        OutState.PENDING -> if (m.broadcast == 0) "đang chờ máy gần" else "đã gửi · chờ xác nhận"
        OutState.ACKED -> "đã nhận ✓"
        OutState.FULL -> "ngừng gửi: đã phát đủ $MAX_BROADCAST lượt, chưa có xác nhận"
        OutState.EXPIRED -> "ngừng gửi: quá 48 giờ, chưa có xác nhận"
    }

    // 1 bong tin chu hoac tin anh (anh giai nen khong duoc thi hien "[Ảnh hỏng]")
    private fun row(mine: Boolean, type: Type, nonce: ByteArray, text: String, meta: String): View {
        if (type != Type.IMAGE) return bubble(mine, null, text, meta)
        val img = imageOf(nonce, text) ?: return bubble(mine, null, "[Ảnh hỏng]", meta)
        return bubble(mine, null, "", meta, image = img)
    }

    // 1 dong tin minh gui
    private fun rowOut(m: Outmsg, now: Long): View =
        row(true, m.h.type, m.h.nonce, m.text, "${fmt.format(Date(m.createAt))} · ${stateText(m, now)}")

    // 1 dong tin nhan duoc
    private fun rowIn(m: InMsg): View = row(false, m.type, m.nonce, m.text, fmt.format(Date(m.at)))

    //-------- Cap nhat man hinh --------
    // Gop tin gui va tin nhan cua cuoc tro chuyen nay, xep theo thoi gian (cu tren, moi duoi)
    private fun refresh() {
        val now = app.now()
        val outs = mesh.outBox.all().filter { it.h.type in CHAT_TYPES && it.h.dst.contentEquals(peerId) }
        val ins = mesh.inBox.all().filter { it.type in CHAT_TYPES && it.from.contentEquals(contact.publicKey) }
        val rows = outs.map { Pair(it.createAt, rowOut(it, now)) } + ins.map { Pair(it.at, rowIn(it)) }
        shown = fill(chat, rows.sortedBy { it.first }.map { it.second }, "Chưa có tin nhắn.", shown)
    }

    //-------- Nhan Gui --------
    // Gui noi dung o o nhap; qua dai thi bao, gui duoc thi xoa o nhap
    private fun send(text: String) {
        app.checkBluetooth()    // kiem tra lai Bluetooth moi lan bam Gui
        try {
            when (val r = mesh.sendPrivate(contact, text)) {
                is SendResult.Ok -> chat.input.setText("")
                SendResult.Empty -> {}
                is SendResult.TooLong -> toast("Tin dài ${r.bytes} byte, tối đa ${r.max} byte. Hãy rút ngắn.")
            }
        } catch (e: Exception) {
            toast("Lỗi khi gửi: ${e.message}")
        }
        refresh()
    }

    // Gui anh da nen; khong doc / nen duoc thi bao
    private fun sendImage(bytes: ByteArray?) {
        if (bytes == null) {
            toast("Không đọc hoặc nén được ảnh này")
            return
        }
        app.checkBluetooth()    // kiem tra lai Bluetooth moi lan gui
        try {
            when (val r = mesh.sendImage(contact, bytes)) {
                is SendResult.Ok -> {}
                SendResult.Empty -> {}
                is SendResult.TooLong -> toast("Ảnh nén còn ${r.bytes} byte, tối đa ${r.max} byte.")
            }
        } catch (e: Exception) {
            toast("Lỗi khi gửi ảnh: ${e.message}")
        }
        refresh()
    }

    // Anh vua chon (MainActivity goi): doc + nen tren luong rieng (anh chup lon mat vai tram ms), gui tren luong giao dien
    fun onImage(uri: Uri) {
        if (!::chat.isInitialized) return
        toast("Đang nén ảnh…")
        Thread {
            val bytes = runCatching { encodeImage(uri) }.getOrNull()
            chat.root.post { sendImage(bytes) }
        }.start()
    }

    //-------- Doi ten / Xoa ban --------
    // Doi ten ban (chi luu tren may nay, khong gui cho ai), roi mo lai man nay voi ten moi
    private fun rename(name: String) {
        val renamed = app.vault?.renameContact(contact.publicKey, name)
        if (renamed == null) {
            toast("Tên không đổi (trống hoặc giống tên cũ)")
            return
        }
        toast("Đã đổi tên")
        host.go(PrivateScreen(host, renamed))
    }

    // Hop thoai nhap ten moi
    private fun askRename() {
        val field = input("Tên bạn bè").apply { setText(contact.name) }
        AlertDialog.Builder(ctx)
            .setTitle("Đổi tên bạn bè")
            .setMessage("Tên này chỉ lưu trên máy bạn, người kia không thấy.")
            .setView(column().apply {
                setPadding(dp(20), dp(8), dp(20), 0)
                addView(field)
            })
            .setPositiveButton("Lưu") { _, _ -> rename(field.text.toString()) }
            .setNegativeButton("Hủy", null)
            .show()
    }

    // Hoi lai roi xoa khoi ban be va ve man Cong khai
    //      Tin cu van giu trong hop thu (them lai se thay lai), sau khi xoa khong doc duoc tin rieng moi tu nguoi nay
    private fun askRemove() {
        AlertDialog.Builder(ctx)
            .setTitle("Xóa ${contact.name} khỏi bạn bè?")
            .setMessage("Sau khi xóa sẽ không đọc được tin riêng mới từ người này. Tin nhắn cũ vẫn được giữ, thêm lại sẽ thấy lại.")
            .setPositiveButton("Xóa") { _, _ ->
                app.vault?.removeContact(contact.publicKey)
                host.go(PublicScreen(host))
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    // Menu nho: Doi ten / Xoa ban (khong de nut Xoa san ngoai man hinh)
    private fun askMenu() {
        AlertDialog.Builder(ctx)
            .setTitle(contact.name)
            .setItems(arrayOf<CharSequence>("Đổi tên", "Xóa bạn")) { _, which ->
                if (which == 0) askRename() else askRemove()
            }
            .show()
    }

    //-------- Vong doi man hinh --------
    override fun onShow() {
        if (::chat.isInitialized) refresh()
    }

    override fun onBack(): Boolean {
        host.go(PublicScreen(host))
        return true
    }

    override fun build(): View {
        chat = chatView(
            "Mã hóa đầu-cuối: chỉ ${contact.name} đọc được. Vân tay: ${Crypto.fingerprintOf(contact.publicKey)}",
            "Máy trung chuyển chỉ chuyển tiếp, không đọc được tin. Bấm giữ một tin để sao chép.",
            "Nhắn cho ${contact.name}…",
            Mesh.MAX_PRIVATE_TEXT,
            TextView(ctx).apply {
                text = "⋮"
                textSize = 20f
                setTextColor(FAINT)
                setPadding(dp(14), dp(4), dp(14), dp(4))
                contentDescription = "Tùy chọn bạn bè"
                setOnClickListener { askMenu() }
            },
            tool = TextView(ctx).apply {
                text = "🖼"
                textSize = 22f
                setPadding(dp(2), dp(4), dp(10), dp(4))
                contentDescription = "Gửi ảnh"
                setOnClickListener { host.pickImage() }
            }
        ) { send(it) }
        refresh()
        return chat.root
    }
}