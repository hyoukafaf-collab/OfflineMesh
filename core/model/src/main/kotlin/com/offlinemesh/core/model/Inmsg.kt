package com.offlinemesh.core.model

/**
 * Tin nhan nhan duoc, nam trong hop thu den
 *      Chi luu tin da kiem chu ky (cong khai) hoac giai ma thanh cong (rieng)
 */
class InMsg (
    val type: Type,             // TEXTPUBLIC hoac TEXT
    val from: ByteArray,        // khoa cong khai nguoi gui (65 byte)
    val text: String,           // noi dung da kiem / da giai ma
    val nonce: ByteArray,       // nonce cua tin, dung de chong trung
    val msgId: Int,             // ma tin luc gui
    val at: Long                // thoi diem nhan (ms)
)