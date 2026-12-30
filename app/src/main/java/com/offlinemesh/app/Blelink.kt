package com.offlinemesh.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import com.offlinemesh.core.mesh.Link
import com.offlinemesh.core.mesh.LinkListener
import com.offlinemesh.core.model.FRAME_LIMIT
import com.offlinemesh.core.model.FRAME_MAX
import com.offlinemesh.core.model.Frame
import com.offlinemesh.core.model.join
import com.offlinemesh.core.model.split
import com.offlinemesh.core.model.toBytes
import java.util.ArrayDeque
import java.util.UUID

/**
 * Link qua Bluetooth Low Energy, moi may vua la may chu vua la may khach:
 *      May chu (GATT server): quang ba ma dich vu, goi tra loi quet chua ma may (8 byte)
 *          nhan frame qua lenh ghi, gui frame qua thong bao (notify)
 *      May khach (GATT client): quet tim may co ma dich vu, chi ket noi khi ma may minh nho hon ma may kia
 *          -> moi cap may chi co 1 ket noi. Gui frame qua lenh ghi, nhan frame qua thong bao
 *      Moi ket noi co 1 hang doi: frame cua 1 tin vao lien nhau, frame truoc xong moi gui frame sau
 *      Moi thao tac Bluetooth chay tren 1 luong rieng (ble) nen trang thai ket noi khong can khoa
 *      Khong quet trang thai dinh ky: kiem tra lai khi mo app, khi bam Gui va khi Bluetooth bat / tat
 */
// Hien tai: gap nhau la may khach xin MTU lon nhat (517), may kia tra ve muc ho tro, 2 ben dung chung MTU do
//      Moi ket noi cat lai tin theo MTU cua no: co frame = MTU - 3 (toi da FRAME_LIMIT 512), MTU nen 64 -> frame 61
//      Mesh van luu ban cat nen 61 byte; ket noi MTU lon gui it frame hon, nhanh hon
@SuppressLint("MissingPermission")      // quyen duoc kiem trong check() truoc khi bat
class BleLink(private val ctx: Context, private val myId: ByteArray) : Link {
    companion object {
        val SERVICE: UUID = UUID.fromString("6f6d0001-7c2a-4b5e-9a3d-1f2e3c4b5a69")    // ma dich vu OfflineMesh
        val DATA: UUID = UUID.fromString("6f6d0002-7c2a-4b5e-9a3d-1f2e3c4b5a69")       // dac tinh truyen frame (ghi + thong bao)
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")       // mo ta bat thong bao (chuan Bluetooth)
        const val MIN_MTU = FRAME_MAX + 3       // 1 frame (61 byte) + 3 byte ATT
        const val WANT_MTU = 517                // xin MTU lon nhat, may kia tra ve muc ho tro
        const val OP_TIMEOUT_MS = 5_000L        // 1 lenh ghi / thong bao khong xong trong thoi gian nay thi ngat ket noi
        const val RETRY_MS = 5_000L             // ket noi loi thi cho chung nay moi thu lai may do
    }

    // Trang thai de giao dien hien
    enum class State { NO_BLUETOOTH, NO_PERMISSION, BLUETOOTH_OFF, LOCATION_OFF, RUNNING }

    // 1 ket noi dang mo: gatt != null la vai tro may khach, gatt == null la vai tro may chu
    private class Peer(val key: String, val device: BluetoothDevice, val gatt: BluetoothGatt?, val idHex: String?) {
        var ch: BluetoothGattCharacteristic? = null     // dac tinh DATA cua may kia (chi may khach)
        var mtu = 23                                    // MTU mac dinh cua BLE
        var ready = false                               // da san sang nhan frame
        var busy = false                                // dang cho 1 frame gui xong
        val queue = ArrayDeque<ByteArray>()             // frame cho gui
    }

    private val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = manager.adapter
    private val thread = HandlerThread("ble").apply { start() }
    private val handler = Handler(thread.looper)
    private val myHex = myId.joinToString("") { "%02x".format(it) }

    private val peers = HashMap<String, Peer>()         // theo ma ket noi: "s:" + dia chi (may chu), "c:" + dia chi (may khach)
    private val linked = HashSet<String>()              // ma may (hex) dang / da ket noi toi, tranh ket noi 2 lan
    private val retryAt = HashMap<String, Long>()       // ma may (hex) -> thoi diem duoc thu lai
    @Volatile private var server: BluetoothGattServer? = null
    private var serverChar: BluetoothGattCharacteristic? = null
    private var advFailed = false                       // khong quang ba duoc: ket noi toi moi may, khong doi luot
    private var running = false

    @Volatile var state = State.BLUETOOTH_OFF
        private set
    @Volatile var readyKeys: Set<String> = emptySet()   // cac ket noi san sang (doc tu luong khac)
        private set
    var listener: LinkListener? = null                  // Mesh nhan su kien
    var onStatus: (() -> Unit)? = null                  // giao dien ve lai khi trang thai / so may doi

    // Bluetooth bat / tat: kiem tra lai ngay (su kien tu he thong, khong quet dinh ky)
    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            check()
        }
    }

    init {
        val f = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(btReceiver, f, Context.RECEIVER_EXPORTED)
        else ctx.registerReceiver(btReceiver, f)
    }

    //-------- Ham ho tro --------
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // So sanh 2 ma may theo tung byte (khong dau)
    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (i in a.indices) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return 0
    }

    // Cap nhat danh sach ket noi san sang va bao giao dien
    private fun updateReady() {
        readyKeys = peers.values.filter { it.ready }.map { it.key }.toSet()
        onStatus?.invoke()
    }

    //-------- Kiem tra dieu kien --------
    // Cac quyen can theo phien ban Android
    fun permissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT
        )
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasPermissions(): Boolean =
        permissions().all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    // Android 11 tro xuong: phai bat Vi tri thi quet Bluetooth moi thay may khac
    private fun locationOn(): Boolean {
        if (Build.VERSION.SDK_INT >= 31) return true
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

    // Kiem tra lai trang thai he thong: du dieu kien ma chua chay thi bat, mat dieu kien thi tat
    // Goi khi mo app, khi bam Gui, khi cap quyen xong va khi Bluetooth bat / tat
    fun check(): State {
        val a = adapter
        val s = when {
            a == null -> State.NO_BLUETOOTH
            !hasPermissions() -> State.NO_PERMISSION
            !a.isEnabled -> State.BLUETOOTH_OFF
            !locationOn() -> State.LOCATION_OFF        // van mo may chu de may khac tim thay minh
            else -> State.RUNNING
        }
        state = s
        handler.post { if (s == State.RUNNING || s == State.LOCATION_OFF) start() else stop() }
        onStatus?.invoke()
        return s
    }

    //-------- Ket noi: dong va xu ly loi --------
    // Dong 1 ket noi, retry = true thi cho RETRY_MS moi thu ket noi lai may do
    private fun drop(key: String, retry: Boolean) {
        val p = peers.remove(key) ?: return
        handler.removeCallbacksAndMessages(p)
        p.queue.clear()
        if (p.gatt != null) {
            runCatching { p.gatt.disconnect() }
            runCatching { p.gatt.close() }
        } else {
            runCatching { server?.cancelConnection(p.device) }
        }
        p.idHex?.let {
            linked -= it
            if (retry) retryAt[it] = SystemClock.elapsedRealtime() + RETRY_MS
        }
        if (p.ready) {
            listener?.onPeerGone(key)
            updateReady()
        }
    }

    // Ket noi san sang nhan frame: bao Mesh day tin cho may nay
    private fun ready(key: String) {
        val p = peers[key] ?: return
        if (p.ready) return
        p.ready = true
        updateReady()
        listener?.onPeer(key)
    }

    // Frame den tu may khac (goi tu luong Bluetooth, raw da duoc chep)
    private fun received(key: String, raw: ByteArray) {
        handler.post { if (peers.containsKey(key)) listener?.onFrame(key, raw) }
    }

    //-------- Hang doi gui --------
    // Gui 1 frame qua lenh ghi (vai tro may khach)
    @Suppress("DEPRECATION")
    private fun writeClient(p: Peer, raw: ByteArray): Boolean {
        val g = p.gatt ?: return false
        val ch = p.ch ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(ch, raw, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = raw
            g.writeCharacteristic(ch)
        }
    }

    // Gui 1 frame qua thong bao (vai tro may chu)
    @Suppress("DEPRECATION")
    private fun notifyServer(p: Peer, raw: ByteArray): Boolean {
        val s = server ?: return false
        val ch = serverChar ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            s.notifyCharacteristicChanged(p.device, ch, false, raw) == BluetoothStatusCodes.SUCCESS
        } else {
            ch.value = raw
            s.notifyCharacteristicChanged(p.device, ch, false)
        }
    }

    // Gui frame tiep theo trong hang doi, kem hen gio: khong xong trong OP_TIMEOUT_MS thi ngat ket noi
    private fun pump(p: Peer) {
        val raw = p.queue.poll()
        if (raw == null) {
            p.busy = false
            return
        }
        p.busy = true
        val ok = if (p.gatt != null) writeClient(p, raw) else notifyServer(p, raw)
        if (!ok) {
            drop(p.key, retry = true)
            return
        }
        handler.postAtTime({ drop(p.key, retry = true) }, p, SystemClock.uptimeMillis() + OP_TIMEOUT_MS)
    }

    // 1 frame da gui xong: huy hen gio, gui frame tiep; loi thi ngat (tin do se phat lai o lan gap sau)
    private fun sent(key: String, ok: Boolean) {
        val p = peers[key] ?: return
        handler.removeCallbacksAndMessages(p)
        if (ok) pump(p) else drop(key, retry = true)
    }

    // Dua cac frame cua 1 tin vao hang doi lien nhau
    private fun enqueue(key: String, raws: List<ByteArray>) {
        val p = peers[key] ?: return
        if (!p.ready) return
        p.queue.addAll(raws)
        if (!p.busy) pump(p)
    }

    // Co frame cua 1 ket noi: MTU - 3 byte ATT, khong qua FRAME_LIMIT (ket noi san sang luon co MTU >= MIN_MTU)
    private fun frameSize(p: Peer): Int = minOf(p.mtu - 3, FRAME_LIMIT)

    // Link.send: chon cac ket noi san sang, dua vao hang doi tren luong ble, tra ve ngay
    // Hien tai: ghep lai noi dung tin roi cat lai theo co frame cua tung ket noi (cung co frame thi chi cat 1 lan)
    override fun send(frames: List<Frame>, to: String?, except: String?): Boolean {
        val targets = readyKeys.filter { (to == null || it == to) && it != except }
        if (targets.isEmpty()) return false
        val (h, body) = join(frames)
        handler.post {
            val cut = HashMap<Int, List<ByteArray>>()
            for (k in targets) {
                val p = peers[k] ?: continue
                enqueue(k, cut.getOrPut(frameSize(p)) { split(h, body, frameSize(p)).map { it.toBytes() } })
            }
        }
        return true
    }

    //-------- May chu (GATT server) --------
    private val serverCb = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            handler.post { if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising() else advFailed = true }
        }

        // Luu y: Android bao ca ket noi do minh chu dong (vai tro may khach) o day,
        // nhung ket noi do chi san sang khi may kia bat thong bao (CCCD) nen khong gui nham
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                val key = "s:" + device.address
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!peers.containsKey(key)) peers[key] = Peer(key, device, null, null)
                } else {
                    drop(key, retry = false)
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            handler.post { peers["s:" + device.address]?.mtu = mtu }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (value != null && !preparedWrite && characteristic.uuid == DATA) received("s:" + device.address, value.clone())
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            val on = descriptor.uuid == CCCD && value != null && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            handler.post {
                val key = "s:" + device.address
                val p = peers[key] ?: return@post
                if (!on) return@post
                if (p.mtu < MIN_MTU) drop(key, retry = false) else ready(key)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post { sent("s:" + device.address, status == BluetoothGatt.GATT_SUCCESS) }
        }
    }

    // Mo may chu voi 1 dich vu, 1 dac tinh DATA (ghi + thong bao); quang ba bat dau khi dich vu da them xong
    private fun openServer() {
        val s = manager.openGattServer(ctx, serverCb) ?: return
        val ch = BluetoothGattCharacteristic(
            DATA,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        ch.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        val svc = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(ch)
        server = s
        serverChar = ch
        s.addService(svc)
    }

    //-------- Quang ba --------
    private val advCb = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            handler.post { advFailed = false }
        }

        override fun onStartFailure(errorCode: Int) {
            handler.post { advFailed = true }
        }
    }

    // Goi quang ba: ma dich vu (de may khac loc khi quet); goi tra loi quet: ma may 8 byte (de chia luot ket noi)
    private fun startAdvertising() {
        val adv = adapter?.bluetoothLeAdvertiser
        if (adv == null) {      // may khong lam may chu duoc: van quet va ket noi toi may khac
            advFailed = true
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE))
            .build()
        val reply = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(ParcelUuid(SERVICE), myId)
            .build()
        adv.startAdvertising(settings, data, reply, advCb)
    }

    //-------- May khach (GATT client) --------
    // Trinh tu: ket noi -> xin MTU -> tim dich vu -> bat thong bao -> san sang
    private inner class ClientCb(val key: String) : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!gatt.requestMtu(WANT_MTU)) drop(key, retry = true)
                } else {
                    drop(key, retry = status != BluetoothGatt.GATT_SUCCESS)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                val p = peers[key] ?: return@post
                p.mtu = mtu
                if (status != BluetoothGatt.GATT_SUCCESS || mtu < MIN_MTU || !gatt.discoverServices()) drop(key, retry = true)
            }
        }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                val p = peers[key] ?: return@post
                val ch = gatt.getService(SERVICE)?.getCharacteristic(DATA)
                val d = ch?.getDescriptor(CCCD)
                if (status != BluetoothGatt.GATT_SUCCESS || ch == null || d == null || !gatt.setCharacteristicNotification(ch, true)) {
                    drop(key, retry = true)
                    return@post
                }
                p.ch = ch
                val ok = if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                } else {
                    d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(d)
                }
                if (!ok) drop(key, retry = true)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post { if (status == BluetoothGatt.GATT_SUCCESS) ready(key) else drop(key, retry = true) }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handler.post { sent(key, status == BluetoothGatt.GATT_SUCCESS) }
        }

        // Android 13+: gia tri di kem
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            received(key, value.clone())
        }

        // Android 12 tro xuong: doc gia tri ngay (lan thong bao sau se ghi de)
        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val v = characteristic.value ?: return
            received(key, v.clone())
        }
    }

    // Thay 1 may khi quet: ket noi neu dung luot (ma minh nho hon), chua ket noi va het thoi gian cho thu lai
    private fun found(device: BluetoothDevice, id: ByteArray) {
        val idHex = hex(id)
        if (!running || id.size != myId.size || idHex == myHex) return
        if (!advFailed && compare(myId, id) > 0) return     // ma minh lon hon: cho may kia ket noi toi
        if (idHex in linked || SystemClock.elapsedRealtime() < (retryAt[idHex] ?: 0L)) return
        val key = "c:" + device.address
        if (peers.containsKey(key)) return
        val gatt = device.connectGatt(ctx, false, ClientCb(key), BluetoothDevice.TRANSPORT_LE) ?: return
        linked += idHex
        peers[key] = Peer(key, device, gatt, idHex)
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val id = result.scanRecord?.getServiceData(ParcelUuid(SERVICE)) ?: return     // chua co goi tra loi quet: doi lan sau
            val device = result.device
            handler.post { found(device, id) }
        }
    }

    // Quet lien tuc, loc theo ma dich vu (loc trong phan cung, van chay khi tat man hinh)
    private fun startScan(a: BluetoothAdapter) {
        val sc = a.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        sc.startScan(listOf(filter), settings, scanCb)
    }

    //-------- Bat / tat --------
    // Mo may chu, quang ba va quet (chay tren luong ble)
    private fun start() {
        if (running) return
        val a = adapter ?: return
        running = true
        advFailed = false
        runCatching { openServer() }
        runCatching { startScan(a) }
    }

    // Tat het: dung quet, dung quang ba, dong moi ket noi
    private fun stop() {
        if (!running) return
        running = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCb) }
        runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCb) }
        for (key in peers.keys.toList()) drop(key, retry = false)
        linked.clear()
        retryAt.clear()
        runCatching { server?.close() }
        server = null
        serverChar = null
        updateReady()
    }
}