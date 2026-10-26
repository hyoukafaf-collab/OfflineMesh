package com.offlinemesh.core.model

/**
 * Tin nhan dang nam trong hang doi gui
 *      Trang thai khong luu ma tinh lai tu cac truong va dong ho (ham state)
 *      -> het han khong can bo hen gio nao
 */
const val SEND_TTL_MS = 48L * 60 * 60 * 1000        // thoi gian duy tri gui, qua ma chua ACK thi ngung phat
const val KEEP_MS = 30L * 24 * 60 * 60 * 1000       // thoi gian giu tin da xong viec trong may, qua thi xoa
const val MAX_BROADCAST = 10                        // so luot phat toi da cho nguoi xung quanh

enum class OutState {
    PENDING,        // Duy tri gui
    ACKED,          // Nguoi nhan nhan duoc
    FULL,           // da phat du luong broadcast
    EXPIRED         // qua thoi gian ma chua co ACK
}

class Outmsg (
    val text: String,               // noi dung hien cho nguoi gui
    val frames: List<Frame>,        // tin da cat san dung nhu se truyen: [First, Next, Next, ...]
    val createAt: Long,             // thoi diem tao (ms)
    val expiresAt: Long,            // sau moc nay khong phat nua (ms)
    val broadcast: Int = 0,         // so luot da phat
    val ackedAt: Long = 0           // thoi diem nhan ACK (ms), 0 = chua co
) {
    // tinh moi lan goi (get) nen khong chay truoc khi init kiem tra frames
    val h: FirstH get() = (frames[0] as Frame.First).firstH
    val acked: Boolean get() = ackedAt > 0

    init {
        require(frames.isNotEmpty() && frames[0] is Frame.First) {
            "frames phai bat dau bang FirstH"
        }
    }

    fun state(now: Long): OutState = when {
        acked -> OutState.ACKED
        broadcast >= MAX_BROADCAST -> OutState.FULL
        now >= expiresAt -> OutState.EXPIRED
        else -> OutState.PENDING
    }

    fun copy(broadcast: Int = this.broadcast, ackedAt: Long = this.ackedAt) =
        Outmsg(text, frames, createAt, expiresAt, broadcast, ackedAt)
}