package com.offlinemesh.core.mesh

import com.offlinemesh.core.model.Contact
import com.offlinemesh.core.model.FirstH
import com.offlinemesh.core.model.Identity
import com.offlinemesh.core.model.InMsg
import com.offlinemesh.core.model.MAX_SIZE
import com.offlinemesh.core.model.NONCE_LEN
import com.offlinemesh.core.model.Outmsg
import com.offlinemesh.core.model.PUB_LEN
import com.offlinemesh.core.model.SEND_TTL_MS
import com.offlinemesh.core.model.Type
import com.offlinemesh.core.model.VER
import com.offlinemesh.core.model.broadcastTd
import com.offlinemesh.core.model.frameFor
import com.offlinemesh.core.model.parseFrame
import com.offlinemesh.core.model.split

// Ket qua khi bam gui, giao dien chi viec hien lai cho nguoi dung
sealed interface SendResult {
    class Ok(val msg: Outmsg) : SendResult
    object Empty : SendResult
    class TooLong(val bytes: Int, val max: Int) : SendResult
}

/**
 * Loi xu ly tin di (tin nhan, chuyen tiep se them sau)
 *      Gui tin cong khai: kiem tra kich thuoc -> dung header -> ky -> cat frame -> luu hang doi -> phat thu 1 luot
 *      Khong phat duoc (chua co ai xung quanh) thi tin van nam trong hang doi, cho luot sau
 *      Cho den khi co ACK, het han 48 gio hoac du so luot phat
 */
// Them: tin rieng, nhan tin, chuyen tiep
//      Gui tin rieng: giong tin cong khai nhung ma hoa bang khoa chung 2 nguoi, nguoi nhan tra ACK
//      Nhan tin: ghep frame -> chong trung -> tin cho minh thi kiem / giai ma roi luu hop thu den
//          tin cho nguoi khac: luu kho trung chuyen (khong doc duoc) va phat tiep voi ttl - 1
//      Gap may moi: day het tin dang gui va tin trung chuyen cho may do (onPeer)
class Mesh (
    private val me: Identity,
    val outBox: OutBox,                             // tin minh gui
    val relay: OutBox,                              // tin trung chuyen cho nguoi khac + ACK minh gui
    val inBox: InBox,                               // tin nhan duoc
    private val link: Link,
    private val contacts: () -> List<Contact>,      // danh ba hien tai (doc moi lan can)
    private val now: () -> Long
) : LinkListener {
    companion object {
        const val MAX_PUBLIC_TEXT = MAX_SIZE - Crypto.PUBLIC_LEN    // noi dung toi da cua tin cong khai (byte UTF-8)

        const val MAX_PRIVATE_TEXT = MAX_SIZE - Crypto.TAG_LEN      // noi dung toi da cua tin rieng (byte UTF-8)

        const val HOPS = 16                                         // so buoc chuyen tiep toi da khi moi phat (ttl)

        const val SEEN_MAX = 4096                                   // so tin nho de chong trung, qua thi quen tin cu nhat

        const val MAX_PRIVATE_IMAGE = MAX_SIZE - Crypto.TAG_LEN     // anh da nen toi da cua 1 tin anh rieng (byte)

        // Anh luu trong truong text (Outmsg, InMsg) duoi dang ISO-8859-1: 1 ky tu = 1 byte, khong mat du lieu
        //      -> dung chung tep outbox.bin / inbox.bin, khong doi dinh dang tep
        fun imageText(bytes: ByteArray): String = String(bytes, Charsets.ISO_8859_1)

        fun imageBytes(text: String): ByteArray = text.toByteArray(Charsets.ISO_8859_1)
    }

    private val src = Crypto.idOf(me.publicKey)
    private val reasm = Reassembler(now)
    private val keys = HashMap<String, ByteArray>()         // khoa chung theo khoa cong khai (hex), tinh 1 lan
    private val seen = object : LinkedHashMap<String, Boolean>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > SEEN_MAX
    }

    // goi khi co tin moi den hoac trang thai tin doi (giao dien ve lai)
    var onChange: (() -> Unit)? = null

    // goi khi co 1 tin moi vua luu vao hop thu den (app dung de hien thong bao khi khong mo app)
    var onNew: ((InMsg) -> Unit)? = null

    //-------- Ham ho tro --------
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun changed() {
        onChange?.invoke()
    }

    // Khoa chung voi nguoi co khoa cong khai pub (tinh ECDH 1 lan roi nho)
    private fun keyOf(pub: ByteArray): ByteArray = keys.getOrPut(hex(pub)) { Crypto.pairKey(me, pub) }

    // Tim lien he co id (8 byte) khop, khong co tra ve null (nguoi la)
    private fun contactOf(id: ByteArray): Contact? =
        contacts().firstOrNull { Crypto.idOf(it.publicKey).contentEquals(id) }

    //-------- Phat tin --------
    // Phat 1 tin, chi khi phat duoc cho it nhat 1 may moi cong 1 luot
    private fun push(box: OutBox, m: Outmsg, to: String? = null, except: String? = null): Boolean {
        if(!link.send(m.frames, to, except)) return false
        box.markBroadcast(m.h.nonce)
        return true
    }

    // Phat 1 luot cho moi tin dang duy tri gui, tra ve so tin da phat duoc
    // Sau nay tang Bluetooth goi ham nay moi khi gap may moi
    // (hien tai gap may moi do onPeer lo, ham nay con dung cho nut [thu] phat them 1 luot)
    @Synchronized
    fun broadcastPending(): Int = outBox.pending().count() {push(outBox, it)}

    // Co ACK cho tin mang nonce: ngung phat tin do
    @Synchronized
    fun onAck(nonce: ByteArray): Boolean = outBox.markAcked(nonce)

    //-------- Dong goi tin di --------
    // Dung header cho tin moi cua minh
    private fun header(type: Type, dst: ByteArray, size: Int) = FirstH(
        ver = VER,
        type = type,
        ttl = HOPS,
        total = frameFor(size),
        size = size,
        msgId = outBox.freeMsgId(),
        src = src,
        dst = dst,
        nonce = Crypto.randomNonce()
    )

    // Cat frame, luu vao hang doi roi phat thu 1 luot
    private fun queue(clean: String, h: FirstH, body: ByteArray): SendResult {
        val t = now()
        val msg = Outmsg(clean, split(h, body), createAt =  t, expiresAt = t + SEND_TTL_MS)

        // luu truoc roi moi phat: mat dien ngay sau do thi tin van con trong hang doi
        outBox.add(msg)
        push(outBox, msg)
        return SendResult.Ok(msg)
    }

    //-------- Gui tin cong khai --------
    // Kiem tra kich thuoc, dong goi, luu vao hang doi roi phat thu 1 luot
    @Synchronized
    fun sendPublic(text: String): SendResult {
        val clean = text.trim()
        if(clean.isEmpty()) return SendResult.Empty
        val bytes = clean.toByteArray(Charsets.UTF_8)
        if(bytes.size > MAX_PUBLIC_TEXT) return SendResult.TooLong(bytes.size, MAX_PUBLIC_TEXT)
        val h = header(Type.TEXTPUBLIC, broadcastTd(), Crypto.PUBLIC_LEN + bytes.size)
        return queue(clean, h, Crypto.signPublic(me, h, bytes))
    }

    //-------- Gui tin rieng --------
    // Gui tin rieng cho 1 lien he: ma hoa bang khoa chung, chi nguoi do mo duoc
    @Synchronized
    fun sendPrivate(to: Contact, text: String): SendResult {
        val clean = text.trim()
        if(clean.isEmpty()) return SendResult.Empty
        val bytes = clean.toByteArray(Charsets.UTF_8)
        if(bytes.size > MAX_PRIVATE_TEXT) return SendResult.TooLong(bytes.size, MAX_PRIVATE_TEXT)
        val h = header(Type.TEXT, Crypto.idOf(to.publicKey), bytes.size + Crypto.TAG_LEN)
        return queue(clean, h, Crypto.seal(keyOf(to.publicKey), h, bytes))
    }

    //-------- Gui anh rieng --------
    // Gui 1 anh da nen (byte) cho 1 lien he: giong tin rieng (ma hoa bang khoa chung, nguoi nhan tra ACK), chi khac loai IMAGE
    @Synchronized
    fun sendImage(to: Contact, image: ByteArray): SendResult {
        if (image.isEmpty()) return SendResult.Empty
        if (image.size > MAX_PRIVATE_IMAGE) return SendResult.TooLong(image.size, MAX_PRIVATE_IMAGE)
        val h = header(Type.IMAGE, Crypto.idOf(to.publicKey), image.size + Crypto.TAG_LEN)
        return queue(imageText(image), h, Crypto.seal(keyOf(to.publicKey), h, image))
    }

    // Tra ACK cho tin rieng vua nhan: than tin = nonce tin goc ma hoa bang khoa chung
    // (chi nguoi nhan that moi tao duoc ACK hop le), luu vao kho trung chuyen de phat lai den khi toi noi
    private fun sendAck(to: Contact, nonce: ByteArray) {
        val h = header(Type.ACK, Crypto.idOf(to.publicKey), NONCE_LEN + Crypto.TAG_LEN)
        val body = Crypto.seal(keyOf(to.publicKey), h, nonce)
        val t = now()
        val m = Outmsg("", split(h, body), t, t + SEND_TTL_MS)
        relay.add(m)
        push(relay, m)
    }

    //-------- Nhan tin --------
    // Luu tin moi vao hop thu den; tin da co (trung nonce) thi bo qua, tin moi thi bao giao dien va thong bao
    private fun received(m: InMsg) {
        if (!inBox.add(m)) return
        changed()
        onNew?.invoke(m)
    }

    // Tin cua nguoi khac: luu kho trung chuyen va phat tiep (tru may vua gui toi), ttl het thi dung
    private fun forward(peer: String, h: FirstH, body: ByteArray) {
        if (h.ttl <= 0 || relay.has(h.nonce)) return
        val t = now()
        val m = Outmsg("", split(h.copy(ttl = h.ttl - 1), body), t, t + SEND_TTL_MS)
        relay.add(m)
        push(relay, m, except = peer)
    }

    // Tin cong khai: kiem chu ky, dung thi luu va phat tiep, sai thi bo (khong phat tin gia)
    private fun onPublic(peer: String, h: FirstH, body: ByteArray) {
        val text = Crypto.openPublic(h, body) ?: return
        val from = body.copyOfRange(0, PUB_LEN)
        received(InMsg(Type.TEXTPUBLIC, from, String(text, Charsets.UTF_8), h.nonce, h.msgId, now()))
        forward(peer, h, body)
    }

    // Tin rieng: cho minh thi giai ma va tra ACK, cho nguoi khac thi chuyen tiep (khong doc duoc)
    private fun onPrivate(peer: String, h: FirstH, body: ByteArray) {
        if (!h.dst.contentEquals(src)) {
            forward(peer, h, body)
            return
        }
        val from = contactOf(h.src) ?: return      // nguoi la: khong co khoa chung, khong doc duoc
        val text = Crypto.open(keyOf(from.publicKey), h, body) ?: return
        // tin anh (IMAGE): giu nguyen byte anh, giao dien tu giai nen; tin chu (TEXT): doc UTF-8
        val shown = if (h.type == Type.IMAGE) imageText(text) else String(text, Charsets.UTF_8)
        received(InMsg(h.type, from.publicKey, shown, h.nonce, h.msgId, now()))
        sendAck(from, h.nonce)
    }

    // ACK: cho minh thi mo ra nonce tin goc va danh dau da gui xong, cho nguoi khac thi chuyen tiep
    private fun onAckMsg(peer: String, h: FirstH, body: ByteArray) {
        if (!h.dst.contentEquals(src)) {
            forward(peer, h, body)
            return
        }
        val from = contactOf(h.src) ?: return
        val nonce = Crypto.open(keyOf(from.publicKey), h, body) ?: return
        if (outBox.markAcked(nonce)) changed()
    }

    // 1 tin hoan chinh: bo tin cua chinh minh quay ve va tin da xu ly, con lai chia theo loai
    private fun onMessage(peer: String, h: FirstH, body: ByteArray) {
        if (h.src.contentEquals(src)) return
        if (seen.put(hex(h.src) + hex(h.nonce), true) != null) return
        when (h.type) {
            Type.TEXTPUBLIC -> onPublic(peer, h, body)
            Type.TEXT, Type.IMAGE -> onPrivate(peer, h, body)
            Type.ACK -> onAckMsg(peer, h, body)
        }
    }

    //-------- Su kien tu Link --------
    // Gap may moi: day tin minh dang gui va tin trung chuyen cho rieng may do
    @Synchronized
    override fun onPeer(peer: String) {
        var n = 0
        for (m in outBox.pending()) if (push(outBox, m, to = peer)) n++
        for (m in relay.pending()) push(relay, m, to = peer)
        if (n > 0) changed()
    }

    // May ngat ket noi: bo tin dang ghep do
    @Synchronized
    override fun onPeerGone(peer: String) {
        reasm.drop(peer)
    }

    // Nhan 1 frame: ghep cho du tin roi xu ly
    @Synchronized
    override fun onFrame(peer: String, raw: ByteArray) {
        val f = parseFrame(raw) ?: return
        val (h, body) = reasm.push(peer, f) ?: return
        onMessage(peer, h, body)
    }
}