package com.offlinemesh.app

import android.app.AlertDialog
import android.view.View
import com.offlinemesh.core.mesh.Crypto
import com.offlinemesh.core.mesh.Mesh
import com.offlinemesh.core.mesh.SendResult
import com.offlinemesh.core.model.Contact
import com.offlinemesh.core.model.InMsg
import com.offlinemesh.core.model.MAX_BROADCAST
import com.offlinemesh.core.model.OutState
import com.offlinemesh.core.model.Outmsg
import com.offlinemesh.core.model.SEND_TTL_MS
import com.offlinemesh.core.model.Type
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Gui tin cong khai cho tat ca moi nguoi: co chu ky, khong ma hoa
 *      Nhap chu -> nhan Gui -> Mesh.sendPublic kiem tra, dong goi, luu hang doi, phat thu
 *      Ben duoi la 3 danh sach: dang duy tri gui / da gui (co ACK) / ngung gui (het han hoac du luot)
 */
// Them danh sach "Tin nhan duoc": tin cong khai da kiem chu ky, nguoi la co nut them vao danh ba (so van tay truoc)
// Ban giao dien moi: 1 dong thoi gian kieu ung dung nhan tin (cu tren, moi duoi), tin minh ben phai kem trang thai,
//      tin nguoi khac ben trai: "✔ ten" la ban be, "⚠ ma (chua xac minh)" la nguoi la -> bam de them ban
//      Bam giu 1 tin de sao chep. Da bo cac nut thu nghiem (tua dong ho, phat them, gia lap ACK)
class PublicScreen(host: Host) : Screen(host) {
    override val title = "Công khai"
    override val railKey = "public"

    private val app = host.app
    private val mesh: Mesh = app.mesh!!
    private val fmt = SimpleDateFormat("HH:mm dd/MM", Locale.getDefault())

    private lateinit var chat: Chat
    private var shown = 0       // so tin dang hien (de biet co tin moi thi cuon xuong)

    //-------- Tin nhan duoc --------
    // Lien he co khoa cong khai nay, chua co tra ve null (nguoi la)
    private fun contactOf(pub: ByteArray): Contact? = app.contacts.firstOrNull { it.publicKey.contentEquals(pub) }

    // Bam vao nguoi la: hoi truoc khi them vao ban be (nhac so van tay)
    private fun askAdd(pub: ByteArray) {
        val fp = Crypto.fingerprintOf(pub)
        AlertDialog.Builder(ctx)
            .setTitle("Thêm vào bạn bè?")
            .setMessage("Vân tay: $fp\n\nHãy so vân tay này với màn hình của người đó trước khi thêm.")
            .setPositiveButton("Thêm") { _, _ ->
                app.vault?.addContact(Contact(autoName(pub), pub))
                host.refresh()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    //-------- Ve danh sach tin --------
    // Trang thai 1 tin minh gui
    private fun stateText(m: Outmsg, now: Long): String = when (m.state(now)) {
        OutState.PENDING -> if (m.broadcast == 0) "đang chờ máy gần" else "đã phát"
        OutState.ACKED -> "đã phát"
        OutState.FULL -> "đã phát đủ $MAX_BROADCAST lượt"
        OutState.EXPIRED -> if (m.broadcast == 0) "quá ${SEND_TTL_MS / 3_600_000} giờ, chưa gặp ai" else "đã phát"
    }

    // 1 tin minh gui (ben phai)
    private fun rowOut(m: Outmsg, now: Long): View =
        bubble(true, null, m.text, "${fmt.format(Date(m.createAt))} · ${stateText(m, now)}")

    // 1 tin nhan duoc (ben trai): ban be hien ten, nguoi la hien ma va bam duoc de them ban
    private fun rowIn(m: InMsg): View {
        val c = contactOf(m.from)
        val head = if (c != null) "✔ ${c.name}" else "⚠ ${Crypto.fingerprintOf(m.from).replace(" ", "").take(8).lowercase()} (chưa xác minh)"
        return bubble(false, head, m.text, fmt.format(Date(m.at)), if (c == null) ({ askAdd(m.from) }) else null)
    }

    //-------- Cap nhat man hinh --------
    // Gop tin gui va tin nhan duoc, xep theo thoi gian (cu tren, moi duoi)
    private fun refresh() {
        val now = app.now()   // một mốc thời gian chung để phân loại, tránh một tin lọt giữa hai danh sách
        val outs = mesh.outBox.all().filter { it.h.type == Type.TEXTPUBLIC }.map { Pair(it.createAt, rowOut(it, now)) }
        val ins = mesh.inBox.all().filter { it.type == Type.TEXTPUBLIC }.map { Pair(it.at, rowIn(it)) }
        shown = fill(chat, (outs + ins).sortedBy { it.first }.map { it.second }, "Chưa có tin công khai nào.", shown)
    }

    //-------- Nhan Gui --------
    // Gui noi dung o o nhap; qua dai thi bao, gui duoc thi xoa o nhap
    private fun send(text: String) {
        app.checkBluetooth()    // kiem tra lai Bluetooth moi lan bam Gui
        try {
            when (val r = mesh.sendPublic(text)) {
                is SendResult.Ok -> chat.input.setText("")
                SendResult.Empty -> {}
                is SendResult.TooLong -> toast("Tin dài ${r.bytes} byte, tối đa ${r.max} byte. Hãy rút ngắn.")
            }
        } catch (e: Exception) {
            toast("Lỗi khi gửi: ${e.message}")
        }
        refresh()
    }

    //-------- Vong doi man hinh --------
    override fun onShow() {
        if (::chat.isInitialized) refresh()
    }

    // Cong khai la man chinh: Back thi thoat app
    override fun onBack(): Boolean = false

    override fun build(): View {
        chat = chatView(
            "Gửi cho mọi người, ai cũng đọc được. ✔ là bạn bè, ⚠ là máy chưa xác minh (bấm để thêm bạn). Bấm giữ một tin để sao chép.",
            "Tin công khai: ai cũng đọc được, kèm mã máy của bạn. Không spam, không quấy rối.",
            "Nhắn công khai…",
            Mesh.MAX_PUBLIC_TEXT
        ) { send(it) }
        refresh()
        return chat.root
    }
}