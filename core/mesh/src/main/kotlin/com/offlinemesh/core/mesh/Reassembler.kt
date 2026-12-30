package com.offlinemesh.core.mesh

import com.offlinemesh.core.model.FirstH
import com.offlinemesh.core.model.Frame
import com.offlinemesh.core.model.nextMsgId

/**
 * Ghep cac frame thanh tin hoan chinh, rieng cho tung ket noi (peer)
 *      Frame cua 1 tin luon den lien nhau tren 1 ket noi (Link dam bao) nen moi peer chi nho 1 tin dang ghep
 *      Gap FirstH: bat dau tin moi (bo tin dang ghep do neu co)
 *      Gap NextH: msgId phai bang msgId truoc + 1, sai thi bo ca tin
 *      Du size byte va du total frame: tra ve (header, body)
 *      Khong co bo hen gio: tin ghep do qua TIMEOUT_MS bi bo khi frame tiep theo den
 */
// Hien tai: TIMEOUT_MS tinh tu frame gan nhat (tin dai toi 255 frame qua ket noi MTU 64 co the mat hon 10 giay)
//      frame moi ket noi co the dai ngan khac nhau (cat theo MTU), chi can du size byte va du total frame
class Reassembler(private val now: () -> Long) {
    companion object {
        const val TIMEOUT_MS = 10_000L      // tin ghep do qua thoi gian nay thi bo
    }

    // 1 tin dang ghep
    private class Part(val h: FirstH, val startAt: Long) {
        val body = ByteArray(h.size)
        var len = 0                 // so byte da co
        var lastId = h.msgId        // msgId cua frame vua nhan
        var frames = 1              // so frame da nhan
        var lastAt = startAt        // thoi diem nhan frame gan nhat
    }

    private val parts = HashMap<String, Part>()

    //-------- Ghep frame --------
    // Them data vao tin dang ghep, du byte thi tra ve tin hoan chinh
    private fun fill(peer: String, p: Part, data: ByteArray): Pair<FirstH, ByteArray>? {
        data.copyInto(p.body, p.len)
        p.len += data.size
        if (p.len < p.h.size) {
            parts[peer] = p
            return null
        }
        parts.remove(peer)
        return if (p.frames == p.h.total) Pair(p.h, p.body) else null
    }

    // Nhan 1 frame tu peer, tra ve (header, body) khi du tin, nguoc lai null
    @Synchronized
    fun push(peer: String, f: Frame): Pair<FirstH, ByteArray>? = when (f) {
        is Frame.First -> {
            parts.remove(peer)
            fill(peer, Part(f.firstH, now()), f.data)
        }
        is Frame.Next -> {
            val p = parts[peer]
            if (p == null || now() - p.lastAt > TIMEOUT_MS || f.msgId != nextMsgId(p.lastId) || p.len + f.data.size > p.h.size) {
                parts.remove(peer)
                null
            } else {
                p.lastId = f.msgId
                p.lastAt = now()
                p.frames++
                fill(peer, p, f.data)
            }
        }
    }

    // May ngat ket noi: bo tin dang ghep do
    @Synchronized
    fun drop(peer: String) {
        parts.remove(peer)
    }
}