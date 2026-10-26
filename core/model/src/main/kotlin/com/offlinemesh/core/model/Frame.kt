package com.offlinemesh.core.model

import java.nio.ByteBuffer

/**
 * Chuyen qua lai giua frame (xu ly) va du lieu tho (truyen / nhan)
 * 2 loai frame truyen di la:
 *      FirstH gom phien ban, loai du lieu, thoi gian song, tong frame, ma dinh danh tin nhan,
 *          ma nguon, ma dich, ma ngau nhien, kich thuoc du lieu.
 *      NextH gom ma dinh danh tin nhan tiep (bang ma tin truoc + 1),
 **/
const val VER = 1                   // phien ban
const val ID_LEN = 8                // do dai src, dst
const val NONCE_LEN = 12            // sinh so ngau nhien 12 tao khoa rieng cho moi doan tin nhan
const val FIRST_FLAG = 0x8000       // co xac dinh FirstH hay NextH
const val MSG_ID_MASK = 0x7FFF      // ma dinh danh cho doan tin nhan 15 bit
const val NEXT_SIZE = 2             // kich thuc PreH: co duy msgId -> 2 byte
const val FIRST_SIZE = 34           // Kich thuc FirstH: tong la 34 byte
const val FRAME_MAX = 61            // kich thuoc toi da cua 1 frame
const val MAX_SIZE = 500            // kich thuoc toi da cua 1 tin nhan
const val MAX_TTL = 63              // thoi gian song toi da cua 1 tin nhan
const val MAX_TOTAL = 63            // tong so frame toi da cua 1 tin nhan

// Loai du lieu
enum class Type(val code : Int) {
    TEXT(1),
    TEXTPUBLIC(2),
    ACK(3);         // xac nhan da nhan tin rieng: than tin = nonce cua tin goc, ma hoa bang khoa chung

    // Chuyen doi tham so thanh enum tuong ung, khong co dua ra null
    companion object {
        fun of(code: Int) : Type? = values().firstOrNull { it.code == code }
    }
}

@Suppress ("ArrayInDataClass")
data class FirstH (
    val ver: Int,           // 4 bit
    val type: Type,         // 4 bit
    val ttl: Int,           // 6 bit
    val total: Int,         // 6 bit + 2 bit du phong
    val msgId: Int,         // 15 bit + 1 bit flag
    val src: ByteArray,     // 8 byte
    val dst: ByteArray,     // 8 byte
    val nonce: ByteArray,   // 12 byte
    val size: Int           // 10 bit
)

sealed interface Frame {
    class First(val firstH: FirstH, val data: ByteArray) : Frame
    class Next(val msgId: Int, val data: ByteArray) : Frame
}

//-------- Ma tin nhan va dia chi --------
// tang msgId va vong lai sau khi qua 15 bit
fun nextMsgId(id : Int) : Int = id + 1 and MSG_ID_MASK

// id cua ban tin ke tiep sau ban tin hien tai
fun idAfter(h: FirstH) : Int = (h.msgId + h.total) and MSG_ID_MASK

// tao danh tinh broadcast 0xFFFFFFFFFFFFFFFF
fun broadcastTd(): ByteArray = ByteArray(ID_LEN) {0xFF.toByte()}

//-------- Cat tin thanh frame --------
// So frame can thiet cho noi dung size
fun frameFor(size : Int): Int {
    val first = FRAME_MAX - FIRST_SIZE
    val next = FRAME_MAX - NEXT_SIZE
    return if(size <= first) 1 else 1 + (size - first + next - 1)/next
}

// Cat body thanh cac frame theo thu tu gui
fun split(h: FirstH, body: ByteArray) : List<Frame> {
    require(h.size == body.size && h.total == frameFor(body.size)) {
        "Header khong khop"
    }
    val firstLen = FRAME_MAX - FIRST_SIZE
    val nextlen = FRAME_MAX - NEXT_SIZE
    val out = ArrayList<Frame>(h.total)
    out += Frame.First(h, body.copyOfRange(0, minOf(firstLen, body.size)))
    var pos = firstLen
    var id = h.msgId
    while(pos < body.size) {
        id = nextMsgId(id)
        out += Frame.Next(id, body.copyOfRange(pos, minOf(pos + nextlen, body.size)))
        pos += nextlen
    }
    return out
}

//-------- Frame <-> du lieu tho --------
// Bo cuc FirstH (34 byte):
//      byte 0-1    co (1 bit) | msgId (15 bit)
//      byte 2      ver (4 bit) | type (4 bit)
//      byte 3-4    ttl (6 bit) | size (10 bit)
//      byte 5      du phong (2 bit) | total (6 bit)
//      byte 6-33   src (8) | dst (8) | nonce (12)
// Bo cuc NextH (2 byte): co = 0 (1 bit) | msgId (15 bit)

// chuyen tu frame thanh du lieu tho (raw) (truyen di)
fun Frame.toBytes(): ByteArray = when (this) {
    is Frame.First -> ByteBuffer.allocate(FIRST_SIZE + data.size).apply {
        require(
            firstH.ver in 0..15 && firstH.ttl in 0..MAX_TTL && firstH.total in 1..MAX_TOTAL &&
                    firstH.size in 1..MAX_SIZE && firstH.msgId in 0..MSG_ID_MASK &&
                    firstH.src.size == ID_LEN && firstH.dst.size == ID_LEN && firstH.nonce.size == NONCE_LEN
        ) { "FirstH vượt giới hạn bit hoặc độ dài" }

        putShort((FIRST_FLAG or firstH.msgId).toShort())
        put(((firstH.ver shl 4) or firstH.type.code).toByte())
        putShort(((firstH.ttl shl 10) or firstH.size).toShort())
        put(firstH.total.toByte())
        put(firstH.src)
        put(firstH.dst)
        put(firstH.nonce)
        put(data)
    }.array()
    is Frame.Next -> ByteBuffer.allocate(NEXT_SIZE + data.size).apply {
        putShort(msgId.toShort())
        put(data)
    }.array()
}

// chuyen du lieu tho (nhan duoc) thanh frame
// tra ve frame neu du lieu dung dinh dang, nguoc lai tra ve null
fun parseFrame(raw : ByteArray) : Frame? {
    if(raw.size < NEXT_SIZE) return null
    val b = ByteBuffer.wrap(raw)
    val word = b.short.toInt() and 0xFFFF
    val id = word and MSG_ID_MASK

    if ((word and FIRST_FLAG) == 0) {
        return Frame.Next(id, raw.copyOfRange(NEXT_SIZE, raw.size))
    }
    if (raw.size < FIRST_SIZE) return null

    val vt = b.get().toInt() and 0xFF
    val ver = vt shr 4
    val type = Type.of(vt and 0x0F) ?: return null
    val ts = b.short.toInt() and 0xFFFF
    val ttl = ts shr 10
    val size = ts and 0x03FF
    val total = b.get().toInt() and 0x3F
    if(ver != VER || total == 0 || size !in 1..MAX_SIZE) return null

    val src = ByteArray(ID_LEN).also {b.get(it)}
    val dst = ByteArray(ID_LEN).also {b.get(it)}
    val nonce = ByteArray(NONCE_LEN).also {b.get(it)}
    val data = ByteArray(b.remaining()).also {b.get(it)}
    if (data.size > size) return null
    return Frame.First(FirstH(ver, type, ttl, total, id, src, dst, nonce, size), data)
}