package com.offlinemesh.app

import android.app.AlertDialog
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Nhan tin rieng voi 1 lien he (2 nguoi da co khoa cong khai cua nhau)
 *      Tin ma hoa bang khoa chung cua 2 nguoi, may trung chuyen chi chuyen tiep, khong doc duoc
 *      Nguoi nhan giai ma duoc thi tra ACK -> tin chuyen sang "da nhan"
 *      Hoi thoai gom tin minh gui (hang doi) va tin nhan duoc (hop thu den), moi nhat len tren
 */
// Ban giao dien moi: mo tu muc Ban be tren thanh tab; tin moi nhat o duoi giong ung dung nhan tin, bam giu de sao chep
// Them menu "⋮" cuoi dong gioi thieu: Doi ten (ten chi luu tren may nay) va Xoa ban (cat o menu + hoi lai, tranh bam nham khi dang nhan tin)
class PrivateScreen(host: Host, private val contact: Contact) : Screen(host) {
    override val title = contact.name
    override val railKey = "c:" + contact.publicKey.joinToString("") { "%02x".format(it) }

    private val app = host.app
    private val mesh: Mesh = app.mesh!!
    private val peerId = Crypto.idOf(contact.publicKey)
    private val fmt = SimpleDateFormat("HH:mm dd/MM", Locale.getDefault())

    private lateinit var chat: Chat
    private var shown = 0       // so tin dang hien (de biet co tin moi thi cuon xuong)

    //-------- Ve hoi thoai --------
    // Trang thai 1 tin minh gui
    private fun stateText(m: Outmsg, now: Long): String = when (m.state(now)) {
        OutState.PENDING -> if (m.broadcast == 0) "đang chờ máy gần" else "đã gửi · chờ xác nhận"
        OutState.ACKED -> "đã nhận ✓"
        OutState.FULL -> "ngừng gửi: đã phát đủ $MAX_BROADCAST lượt, chưa có xác nhận"
        OutState.EXPIRED -> "ngừng gửi: quá 48 giờ, chưa có xác nhận"
    }

    // 1 dong tin minh gui
    private fun rowOut(m: Outmsg, now: Long): View =
        bubble(true, null, m.text, "${fmt.format(Date(m.createAt))} · ${stateText(m, now)}")

    // 1 dong tin nhan duoc
    private fun rowIn(m: InMsg): View = bubble(false, null, m.text, fmt.format(Date(m.at)))

    //-------- Cap nhat man hinh --------
    // Gop tin gui va tin nhan cua cuoc tro chuyen nay, xep theo thoi gian (cu tren, moi duoi)
    private fun refresh() {
        val now = app.now()
        val outs = mesh.outBox.all().filter { it.h.type == Type.TEXT && it.h.dst.contentEquals(peerId) }
        val ins = mesh.inBox.all().filter { it.type == Type.TEXT && it.from.contentEquals(contact.publicKey) }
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
            }
        ) { send(it) }
        refresh()
        return chat.root
    }
}