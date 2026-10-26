package com.offlinemesh.core.mesh

import com.offlinemesh.core.model.KEEP_MS
import com.offlinemesh.core.model.MSG_ID_MASK
import com.offlinemesh.core.model.OutState
import com.offlinemesh.core.model.Outmsg
import com.offlinemesh.core.model.idAfter
import com.offlinemesh.core.model.parseFrame
import com.offlinemesh.core.model.toBytes
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/** Luu hang doi tin nhan
 * Tep luu: outbox.bin
 * Cau truc : byte format(1) | so tin | lap | createAt | expiredAt | broadcast | ackedAt | so frame |
 */
// Dung cho 2 kho: tin minh gui (outbox.bin) va tin trung chuyen cho nguoi khac (relay.bin)

class OutBox (
    private val file: File,
    private val keepMs: Long = KEEP_MS,     // giu tin da xong viec bao lau (kho trung chuyen dung 0: xong la xoa)
    private val now: () -> Long
) {
    private companion object {
        const val FORMAT = 1        // phien ban dinh dang tep outbox.bin
    }

    // true neu outbox.bin bi hong: da doi ten thanh outbox.bin.bad, hang doi bat dau lai trong
    // phai khai bao truoc list vi load() gan gia tri cho bien nay
    var recovered = false
        private set

    private var list: List<Outmsg> = load()

    init {
        purge()
    }

    //-------- Doc / ghi tep --------
    // Ghi ra tep tam, ep xuong dia roi doi ten -> mat dien giua chung van con ban cu hoac ban moi
    private fun write(all: List<Outmsg>) {
        file.absoluteFile.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { fos ->
            val out = DataOutputStream(BufferedOutputStream(fos))
            out.writeByte(FORMAT)
            out.writeInt(all.size)
            for(m in all) {
                out.writeUTF(m.text)
                out.writeLong(m.createAt)
                out.writeLong(m.expiresAt)
                out.writeInt(m.broadcast)
                out.writeLong(m.ackedAt)
                out.writeByte(m.frames.size)
                for(f in m.frames) {
                    val raw = f.toBytes()
                    out.writeShort(raw.size)
                    out.write(raw)
                }
            }
            out.flush()
            fos.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    // Doc toan bo tin tu tep, sai dinh dang thi nem loi
    private fun read(): List<Outmsg> {
        return DataInputStream(BufferedInputStream(FileInputStream(file))).use { s ->
            check(s.readUnsignedByte() == FORMAT) { "outbox.bin sai phien ban" }
            val out = ArrayList<Outmsg>()
            repeat(s.readInt()) {
                val text = s.readUTF()
                val createAt = s.readLong()
                val expiredAt = s.readLong()
                val broadcast = s.readInt()
                val ackedAt = s.readLong()
                val frames = List(s.readUnsignedByte()) {
                    val raw = ByteArray(s.readUnsignedShort()).also { s.readFully(it) }
                    parseFrame(raw) ?: error("Frame sai dinh dang")
                }
                val m = Outmsg(text, frames, createAt, expiredAt, broadcast, ackedAt)
                check(m.h.total == frames.size) {"So frame khong khop"}

                out += m
            }
            out
        }
    }

    // Nap hang doi khi khoi dong, tep hong thi giu lai thanh .bad va bat dau trong
    private fun load(): List<Outmsg> {
        if(!file.exists()) return emptyList()
        return try {
            read()
        } catch (e : Exception) {
            runCatching {
                Files.move(file.toPath(), File(file.path + ".bad").toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            recovered = true
            emptyList()
        }
    }

    //-------- Cap nhat danh sach --------
    // Ghi xong moi doi bo nho, ghi loi thi danh sach van nguyen
    private fun save(next : List<Outmsg>) {
        write(next)
        list = next
    }

    // Thay 1 tin (tim theo nonce) bang ban moi, change tra ve null = khong doi
    private fun update(nonce: ByteArray, change: (Outmsg) -> Outmsg?): Boolean {
        val i = list.indexOfFirst { it.h.nonce.contentEquals(nonce) }
        if(i < 0) return false
        val next = change(list[i]) ?: return false
        save(list.toMutableList().also { it[i] = next })
        return true
    }

    // Xoa tin da xong viec ma qua KEEP_MS, chi ghi dia khi co tin bi xoa
    private fun purge() {
        val t = now()
        val keep = list.filter { it.state(t) == OutState.PENDING || t - it.createAt < keepMs }
        if(keep.size != list.size) save(keep)
    }

    //-------- Ham goi tu ben ngoai --------
    // Cac tin dang duy tri gui
    @Synchronized
    fun pending() : List<Outmsg> {
        purge()
        return list.filter {it.state(now()) == OutState.PENDING}
    }

    // Toan bo tin trong may (cu truoc, moi sau)
    @Synchronized
    fun all() : List<Outmsg> {
        purge()
        return list
    }

    // Da co tin mang nonce nay chua (kho trung chuyen dung de khong luu 1 tin 2 lan)
    @Synchronized
    fun has(nonce: ByteArray): Boolean = list.any { it.h.nonce.contentEquals(nonce) }

    // Tim/Tao msgId cho tin moi
    @Synchronized
    fun freeMsgId(): Int = list.lastOrNull()?.let { idAfter(it.h)} ?: SecureRandom().nextInt(MSG_ID_MASK + 1)

    // Them tin moi vao hang doi va luu xuong dia
    @Synchronized
    fun add(m: Outmsg) {
        purge()
        save(list + m)
    }

    // Cong 1 luot phat, chi tin dang PENDING moi duoc cong
    @Synchronized
    fun markBroadcast(nonce: ByteArray): Boolean {
        return update(nonce) { if (it.state(now()) == OutState.PENDING) it.copy(broadcast = it.broadcast + 1) else null}
    }

    // Danh dau da co ACK (ACK den muon sau khi het han van ghi nhan)
    @Synchronized
    fun markAcked(nonce: ByteArray): Boolean {
        return update(nonce) {if(it.acked) null else it.copy(ackedAt = now())}
    }
}