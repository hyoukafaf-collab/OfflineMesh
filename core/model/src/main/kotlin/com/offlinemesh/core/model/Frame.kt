package com.offlinemesh.core.model

import java.nio.ByteBuffer

/**
 * Chuyen qua lai giua frame (xu ly) va du lieu tho (truyen / nhan)
 * 2 loai frame truyen di la:
 *      FirstH gom phien ban, loai du lieu, thoi gian song, tong frame, ma dinh danh tin nhan,
 *          ma nguon, ma dich, ma ngau nhien, kich thuoc du lieu.
 *      NextH gom ma dinh danh tin nhan tiep (bang ma tin truoc + 1),
 **/
// Hien tai (VER 2): FirstH 35 byte (them 1 byte: total 8 bit, size 16 bit)
//      FRAME_MAX = co frame nen (MTU nen 64 - 3 byte ATT): tin luon cat duoc voi moi ket noi
//      Moi ket noi BLE cat lai tin theo MTU cua no, frame toi da FRAME_LIMIT
//      MAX_SIZE tinh tu MTU nen va 255 frame: (61 - 35) + 254 x (61 - 2) = 15012 byte
const val VER = 2                   // phien ban
const val ID_LEN = 8                // do dai src, dst
const val NONCE_LEN = 12            // sinh so ngau nhien 12 tao khoa rieng cho moi doan tin nhan
const val FIRST_FLAG = 0x8000       // co xac dinh FirstH hay NextH
const val MSG_ID_MASK = 0x7FFF      // ma dinh danh cho doan tin nhan 15 bit
const val NEXT_SIZE = 2             // kich thuc PreH: co duy msgId -> 2 byte
const val FIRST_SIZE = 35           // Kich thuc FirstH: tong la 34 byte
const val FRAME_MAX = 61            // kich thuoc toi da cua 1 frame
const val FRAME_LIMIT = 512         // frame lon nhat tren 1 ket noi MTU lon (gia tri thuoc tinh GATT toi da 512 byte)
const val MAX_TTL = 63              // thoi gian song toi da cua 1 tin nhan
const val MAX_TOTAL = 255           // tong so frame toi da cua 1 tin nhan
const val MAX_SIZE = (FRAME_MAX - FIRST_SIZE) + (MAX_TOTAL - 1) * (FRAME_MAX - NEXT_SIZE)     // kich thuoc toi da cua 1 tin nhan

// Loai du lieu
enum class Type(val code : Int) {
    TEXT(1),
    TEXTPUBLIC(2),
    ACK(3),         // xac nhan da nhan tin rieng: than tin = nonce cua tin goc, ma hoa bang khoa chung
    IMAGE(4);       // anh rieng: anh da nen (WebP) thanh byte, ma hoa va tra ACK giong TEXT

    // Chuyen doi tham so thanh enum tuong ung, khong co dua ra null
    companion object {
        fun of(code: Int) : Type? = values().firstOrNull { it.code == code }
    }
}

// Hien tai (VER 2): ttl 6 bit + 2 bit du phong, total 8 bit (1..255), size 16 bit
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
// frameMax: co frame cua ket noi (mac dinh FRAME_MAX = MTU nen), ket noi MTU lon thi frame lon, it frame hon
fun frameFor(size : Int, frameMax: Int = FRAME_MAX): Int {
    val first = frameMax - FIRST_SIZE
    val next = frameMax - NEXT_SIZE
    return if(size <= first) 1 else 1 + (size - first + next - 1)/next
}

// Cat body thanh cac frame theo thu tu gui
// Hien tai: total trong header tinh lai theo co frame (moi ket noi co the cat khac nhau, msgId dau va noi dung giu nguyen)
fun split(h: FirstH, body: ByteArray, frameMax: Int = FRAME_MAX) : List<Frame> {
    require(h.size == body.size && frameMax in FRAME_MAX..FRAME_LIMIT && frameFor(body.size, frameMax) <= MAX_TOTAL) {
        "Header khong khop"
    }
    val hh = h.copy(total = frameFor(body.size, frameMax))
    val firstLen = frameMax - FIRST_SIZE
    val nextlen = frameMax - NEXT_SIZE
    val out = ArrayList<Frame>(hh.total)
    out += Frame.First(hh, body.copyOfRange(0, minOf(firstLen, body.size)))
    var pos = firstLen
    var id = h.msgId
    while(pos < body.size) {
        id = nextMsgId(id)
        out += Frame.Next(id, body.copyOfRange(pos, minOf(pos + nextlen, body.size)))
        pos += nextlen
    }
    return out
}

// Ghep lai (header, body) tu cac frame da cat (de cat lai theo co frame cua tung ket noi)
fun join(frames: List<Frame>): Pair<FirstH, ByteArray> {
    val first = frames[0] as Frame.First
    val out = java.io.ByteArrayOutputStream(first.firstH.size)
    out.write(first.data)
    for (f in frames.drop(1)) out.write((f as Frame.Next).data)
    return Pair(first.firstH, out.toByteArray())
}

//-------- Frame <-> du lieu tho --------
// Bo cuc FirstH (34 byte):
//      byte 0-1    co (1 bit) | msgId (15 bit)
//      byte 2      ver (4 bit) | type (4 bit)
//      byte 3-4    ttl (6 bit) | size (10 bit)
//      byte 5      du phong (2 bit) | total (6 bit)
//      byte 6-33   src (8) | dst (8) | nonce (12)
// Bo cuc NextH (2 byte): co = 0 (1 bit) | msgId (15 bit)
// Hien tai (VER 2) bo cuc FirstH (35 byte):
//      byte 0-1    co (1 bit) | msgId (15 bit)
//      byte 2      ver (4 bit) | type (4 bit)
//      byte 3      ttl (6 bit) | du phong (2 bit)
//      byte 4      total (8 bit)
//      byte 5-6    size (16 bit)
//      byte 7-34   src (8) | dst (8) | nonce (12)
//      1 frame tho dai toi da FRAME_LIMIT byte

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
        put((firstH.ttl shl 2).toByte())
        put(firstH.total.toByte())
        putShort(firstH.size.toShort())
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
    if(raw.size < NEXT_SIZE || raw.size > FRAME_LIMIT) return null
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
    val ttl = (b.get().toInt() and 0xFF) shr 2
    val total = b.get().toInt() and 0xFF
    val size = b.short.toInt() and 0xFFFF
    if(ver != VER || total == 0 || size !in 1..MAX_SIZE) return null

    val src = ByteArray(ID_LEN).also {b.get(it)}
    val dst = ByteArray(ID_LEN).also {b.get(it)}
    val nonce = ByteArray(NONCE_LEN).also {b.get(it)}
    val data = ByteArray(b.remaining()).also {b.get(it)}
    if (data.size > size) return null
    return Frame.First(FirstH(ver, type, ttl, total, id, src, dst, nonce, size), data)
}