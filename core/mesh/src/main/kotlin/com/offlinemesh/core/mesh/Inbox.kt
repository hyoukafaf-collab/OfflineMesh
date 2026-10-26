package com.offlinemesh.core.mesh

import com.offlinemesh.core.model.InMsg
import com.offlinemesh.core.model.KEEP_MS
import com.offlinemesh.core.model.NONCE_LEN
import com.offlinemesh.core.model.PUB_LEN
import com.offlinemesh.core.model.Type
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Luu tin nhan nhan duoc
 * Tep luu: inbox.bin
 * Cau truc : byte format(1) | so tin | lap: type | khoa cong khai (65) | text | nonce (12) | msgId | at |
 */

class InBox (
    private val file: File,
    private val now: () -> Long
) {
    private companion object {
        const val FORMAT = 1        // phien ban dinh dang tep inbox.bin
    }

    // true neu inbox.bin bi hong: da doi ten thanh inbox.bin.bad, hop thu bat dau lai trong
    // phai khai bao truoc list vi load() gan gia tri cho bien nay
    var recovered = false
        private set

    private var list: List<InMsg> = load()

    init {
        purge()
    }

    //-------- Doc / ghi tep --------
    // Ghi ra tep tam, ep xuong dia roi doi ten -> mat dien giua chung van con ban cu hoac ban moi
    private fun write(all: List<InMsg>) {
        file.absoluteFile.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { fos ->
            val out = DataOutputStream(BufferedOutputStream(fos))
            out.writeByte(FORMAT)
            out.writeInt(all.size)
            for (m in all) {
                out.writeByte(m.type.code)
                out.write(m.from)
                out.writeUTF(m.text)
                out.write(m.nonce)
                out.writeShort(m.msgId)
                out.writeLong(m.at)
            }
            out.flush()
            fos.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    // Doc toan bo tin tu tep, sai dinh dang thi nem loi
    private fun read(): List<InMsg> {
        return DataInputStream(BufferedInputStream(FileInputStream(file))).use { s ->
            check(s.readUnsignedByte() == FORMAT) { "inbox.bin sai phien ban" }
            val out = ArrayList<InMsg>()
            repeat(s.readInt()) {
                val type = Type.of(s.readUnsignedByte()) ?: error("Loai tin khong hop le")
                val from = ByteArray(PUB_LEN).also { s.readFully(it) }
                val text = s.readUTF()
                val nonce = ByteArray(NONCE_LEN).also { s.readFully(it) }
                val msgId = s.readUnsignedShort()
                val at = s.readLong()
                out += InMsg(type, from, text, nonce, msgId, at)
            }
            out
        }
    }

    // Nap hop thu khi khoi dong, tep hong thi giu lai thanh .bad va bat dau trong
    private fun load(): List<InMsg> {
        if (!file.exists()) return emptyList()
        return try {
            read()
        } catch (e: Exception) {
            runCatching {
                Files.move(file.toPath(), File(file.path + ".bad").toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            recovered = true
            emptyList()
        }
    }

    //-------- Cap nhat danh sach --------
    // Ghi xong moi doi bo nho, ghi loi thi danh sach van nguyen
    private fun save(next: List<InMsg>) {
        write(next)
        list = next
    }

    // Xoa tin nhan duoc qua KEEP_MS, chi ghi dia khi co tin bi xoa
    private fun purge() {
        val t = now()
        val keep = list.filter { t - it.at < KEEP_MS }
        if (keep.size != list.size) save(keep)
    }

    //-------- Ham goi tu ben ngoai --------
    // Toan bo tin nhan duoc (cu truoc, moi sau)
    @Synchronized
    fun all(): List<InMsg> {
        purge()
        return list
    }

    // Them tin moi, tin da co (cung nonce) thi bo qua va tra ve false
    @Synchronized
    fun add(m: InMsg): Boolean {
        purge()
        if (list.any { it.nonce.contentEquals(m.nonce) }) return false
        save(list + m)
        return true
    }
}