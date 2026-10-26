package com.offlinemesh.app

import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.offlinemesh.core.mesh.Crypto
import com.offlinemesh.core.model.Contact
import com.offlinemesh.core.model.PUB_LEN

/**
 * Man hinh dau tien: thong tin ca nhan
 *      Sau nay them: QR / sao chep khoa cong khai, ket ban, nut sang tin nhan ma hoa
 */
// Hien tai: sao chep / dan the lien he (chua co QR), danh ba, nut sang nhan rieng va tin cong khai
// The lien he: "OM1:" + khoa cong khai (130 ky tu hex) + ":" + ten
// Ban giao dien moi (muc [QR] tren thanh tab): ten (sua duoc), ma QR cua the lien he, sao chep khoa cong khai, dan ma cua ban be
//      Danh ba chuyen sang thanh tab (muc Ban be). Ma QR tao bang thu vien ZXing, khong can mang
// Them nut "Quet ma QR": mo camera (thu vien zxing-android-embedded, chay trong may, khong can Google / mang),
//      quet xong thi MainActivity goi onScanned -> kiem tra the va them ban nhu khi dan ma
// Cac nut cach nhau (truoc day dinh vao nhau)
//      Quet / dan lai the cua ban da co: khong hoi gi them; chi khi ten dang luu la ten tam ("Ban xxxx") thi tu doi sang ten trong the
//      Ban da tu doi ten thi giu nguyen (muon doi: Ban be -> Doi ten)
class AccountScreen(host: Host) : Screen(host) {
    private companion object {
        const val CARD_HEAD = "OM1:"        // dau the lien he
        const val NAME_MAX = 32             // ten lien he toi da (ky tu)
        const val QR_DP = 260               // canh ma QR tren man hinh
    }

    override val title = "Mã QR của tôi"
    override val railKey = "qr"

    private val app = host.app

    private lateinit var name: EditText
    private lateinit var qr: ImageView
    private lateinit var fp: TextView
    private lateinit var paste: EditText
    private lateinit var note: TextView

    //-------- The lien he --------
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // Doi chuoi hex sang byte, sai dinh dang tra ve null
    private fun unhex(s: String): ByteArray? {
        if (s.length % 2 != 0) return null
        return runCatching { ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() } }.getOrNull()
    }

    // The lien he cua minh (noi dung ma QR va noi dung nut sao chep)
    private fun card(): String {
        val me = app.me ?: return ""
        return CARD_HEAD + hex(me.publicKey) + ":" + me.name
    }

    // Doc the lien he, sai dinh dang hoac khoa khong hop le tra ve null
    private fun parseCard(text: String): Contact? {
        val s = text.trim()
        if (!s.startsWith(CARD_HEAD)) return null
        val rest = s.removePrefix(CARD_HEAD)
        val pub = unhex(rest.substringBefore(":")) ?: return null
        if (pub.size != PUB_LEN || !Crypto.isValidPublic(pub)) return null
        val name = rest.substringAfter(":", "").trim().take(NAME_MAX)
        return Contact(name.ifEmpty { autoName(pub) }, pub)
    }

    //-------- Ma QR --------
    // Ve chuoi thanh ma QR den trang (ZXing, chay hoan toan trong may)
    // CHARACTER_SET UTF-8: mac dinh ZXing dung ISO-8859-1, ten co dau tieng Viet se thanh dau "?"
    private fun qrBitmap(text: String, size: Int): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 2,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val px = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
    }

    //-------- Bo cuc --------
    // Them 1 view vao cot, cach view tren topDp
    private fun LinearLayout.addSpaced(v: View, topDp: Int = 8) {
        addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(topDp) })
    }

    //-------- Thao tac --------
    // Luu ten moi, ma QR va the doi theo
    private fun saveName() {
        val ok = app.rename(name.text.toString())
        toast(if (ok) "Đã đổi tên" else "Tên không đổi (trống hoặc giống tên cũ)")
        host.refresh()
    }

    // Chep the cua minh vao bo nho tam de gui cho nguoi khac
    private fun copyCard() {
        copy(card(), "Đã sao chép khóa công khai")
    }

    // The co ghi ten khong (the khong ten thi parseCard tu dat "Ban xxxx", khong dung de cap nhat ten)
    private fun cardHasName(text: String): Boolean =
        text.trim().removePrefix(CARD_HEAD).substringAfter(":", "").trim().isNotEmpty()

    // Them lien he tu the da dan
    private fun addFromCard() {
        val me = app.me ?: return
        val text = paste.text.toString()
        val c = parseCard(text)
        note.text = when {
            c == null -> "Mã không hợp lệ (phải bắt đầu bằng $CARD_HEAD)."
            c.publicKey.contentEquals(me.publicKey) -> "Đây là mã của chính bạn."
            app.vault?.addContact(c) != true -> {
                val old = app.contacts.first { it.publicKey.contentEquals(c.publicKey) }
                if (cardHasName(text) && old.name == autoName(old.publicKey) && c.name != old.name) {
                    app.vault?.renameContact(old.publicKey, c.name)
                    paste.setText("")
                    "Người này đã có trong bạn bè, đã đặt tên là ${c.name}."
                } else {
                    "Người này đã có trong bạn bè (tên đang lưu: ${old.name})."
                }
            }
            else -> {
                paste.setText("")
                "Đã thêm ${c.name}. Hãy so vân tay ${Crypto.fingerprintOf(c.publicKey)} với người đó."
            }
        }
        host.refresh()
    }

    // Ket qua quet QR (MainActivity goi): dien vao o dan ma roi them nhu khi dan tay
    fun onScanned(text: String) {
        if (!::paste.isInitialized) return
        paste.setText(text)
        addFromCard()
    }

    //-------- Vong doi man hinh --------
    // Ve lai ma QR va van tay (sau khi doi ten)
    override fun onShow() {
        val me = app.me ?: return
        if (!::qr.isInitialized) return
        qr.setImageBitmap(qrBitmap(card(), dp(QR_DP)))
        fp.text = "Vân tay: ${Crypto.fingerprintOf(me.publicKey)}"
    }

    override fun onBack(): Boolean {
        host.go(PublicScreen(host))
        return true
    }

    override fun build(): View {
        val me = app.me
        val box = column().apply { setPadding(dp(16), dp(12), dp(16), dp(16)) }
        val page = ScrollView(ctx).apply { addView(box) }

        if(me == null || app.mesh == null) {
            box.addView(label("Loi khoi tao: ${app.error}"))
            return page
        }

        box.addView(label("Tên hiển thị", 12f, gray = true))
        name = input("Tên của bạn").apply { setText(me.name) }
        box.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("Lưu") { saveName() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        })

        qr = ImageView(ctx)
        box.addView(qr, LinearLayout.LayoutParams(dp(QR_DP), dp(QR_DP)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(16)
            bottomMargin = dp(8)
        })
        fp = label("", 13f, gray = true).apply { gravity = Gravity.CENTER }
        box.addView(fp)
        box.addSpaced(button("Sao chép khóa công khai") { copyCard() })
        box.addSpaced(label("Bạn bè quét mã này, hoặc dán khóa đã sao chép vào mục Thêm bạn bè trên máy họ. Hai người nên đọc vân tay cho nhau để chắc chắn.", 12f, gray = true), 4)

        box.addView(label("Thêm bạn bè", 16f, bold = true).apply { setPadding(0, dp(20), 0, dp(4)) })
        box.addSpaced(button("Quét mã QR") { host.scanQr() })
        box.addSpaced(label("hoặc dán mã đã sao chép:", 12f, gray = true), 12)
        paste = input("Dán mã của bạn bè (OM1:...)")
        box.addSpaced(paste, 4)
        box.addSpaced(button("Thêm") { addFromCard() })
        note = label("", 12f, gray = true)
        box.addView(note)

        onShow()
        return page
    }
}