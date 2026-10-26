package com.offlinemesh.core.mesh

import com.offlinemesh.core.model.Frame
import com.offlinemesh.core.model.toBytes

/**
 * Duong phat tin ra ngoai (sau nay la Bluetooth), Mesh chi biet giao dien nay
 *      send: phat cac frame cua 1 tin, lien nhau va dung thu tu
 *          tra ve true neu da phat cho it nhat 1 may xung quanh (tinh 1 luot)
 *          tra ve false neu khong co ai, tin van nam trong hang doi cho luot sau
 */
// Hien tai: BleLink (app) la Link qua Bluetooth
//      to = null: moi may dang ket noi (tru may except), to = ma ket noi: chi may do
//      "phat duoc" = da dua vao hang doi gui cua it nhat 1 may dang ket noi
interface Link {
    fun send(frames: List<Frame>, to: String? = null, except: String? = null): Boolean
}

// Su kien Link bao len cho Mesh (peer = ma ket noi, vd "c:AA:BB:..")
interface LinkListener {
    fun onPeer(peer: String)                        // co may moi san sang nhan tin
    fun onPeerGone(peer: String)                    // may ngat ket noi
    fun onFrame(peer: String, raw: ByteArray)       // nhan 1 frame tho tu may peer
}

// Chua co Bluetooth: khong co ai xung quanh nen khong phat duoc
object NoLink : Link {
    override fun send(frames: List<Frame>, to: String?, except: String?) = false
}

// Chi de thu: coi nhu luon co nguoi nghe, ghi kich thuoc tung frame ra log
class SimLink(private val log: (String) -> Unit) : Link {
    override fun send(frames: List<Frame>, to: String?, except: String?): Boolean {
        log("Send: ${frames.size} frame: " + frames.joinToString( " + " ){"${it.toBytes().size} Bytes"})
        return true
    }
}