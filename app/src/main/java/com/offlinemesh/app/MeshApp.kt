package com.offlinemesh.app

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.offlinemesh.core.mesh.Crypto
import com.offlinemesh.core.mesh.InBox
import com.offlinemesh.core.mesh.LinkListener
import com.offlinemesh.core.mesh.Mesh
import com.offlinemesh.core.mesh.OutBox
import com.offlinemesh.core.model.Identity
import com.offlinemesh.core.model.Contact
import com.offlinemesh.core.model.InMsg
import com.offlinemesh.core.model.Type
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors

// Khoa trong Intent mo app tu thong bao: khoa cong khai (hex) cua lien he can mo man nhan rieng
const val EXTRA_PEER = "com.offlinemesh.PEER"

/**
 * Lop khoi tao ung dung: Android tao 1 lan khi tien trinh bat dau, truoc moi Activity
 *      1. Mo KeyVault (nap danh ba)
 *      2. Lan dau cai: tao danh tinh, boc khoa rieng roi ghi xuong. Cac lan sau: doc lai
 *      3. Mo hang doi tin di (OutBox) va dung Mesh
 *      4. Bluetooth: chua lam, sau nay thay NoLink / SimLink
 *      Khoi tao loi thi me, mesh = null va error cho biet ly do, KHONG tao danh tinh moi
 */
// Buoc 3-4 hien tai: mo them kho trung chuyen (relay.bin), hop thu den (inbox.bin), dung BleLink lam Link
// Su kien tu Bluetooth duoc chuyen sang 1 luong rieng (worker) roi moi goi Mesh -> luong Bluetooth khong bi cham
// Chay nen: MeshService (cuoi file) giu tien trinh song khi khong mo app, BootReceiver bat lai sau khi khoi dong may
//      BleLink, Mesh van nam o day; tin moi den khi khong mo app thi hien thong bao
class MeshApp : Application() {
    private companion object {
        const val TAG = "OM"                // tag loc Logcat
        const val DEFAULT_NAME = "Nam"      // ten khi tao danh tinh lan dau
        const val NAME_MAX = 32             // ten hien thi toi da (ky tu)
        const val HIDE_BATTERY_FILE = "hide_battery_hint"   // co tep nay = nguoi dung da an goi y tat toi uu pin
        const val CH_SERVICE = "mesh_service"   // kenh thong bao chay nen (muc thap nhat, nguoi dung tat rieng duoc)
        const val CH_MSG = "messages"           // kenh thong bao tin moi
        const val NOTI_SERVICE = 1              // so hieu thong bao chay nen
        const val NOTI_PUBLIC = 2               // so hieu thong bao tin cong khai (tin sau thay tin truoc)
    }

    var vault: KeyVault? = null
        private set

    var me: Identity? = null
        private set

    var mesh: Mesh? = null
        private set

    var link: BleLink? = null
        private set

    var error: Exception? = null
        private set

    val contacts: List<Contact>
        get() = vault?.contacts().orEmpty()

    // true neu la ban debug (cai tu Android Studio)
    var debug = false
        private set

    // man hinh dang mo dang ky de ve lai khi co tin moi / trang thai Bluetooth doi
    var onChange: (() -> Unit)? = null

    // MeshService dang chay (do MeshService ghi): day moi la "dang chay nen", khac voi viec da tat toi uu pin
    @Volatile
    var serviceRunning = false

    // 1 luong xu ly tin den tu Bluetooth (ghep, kiem, giai ma, luu tep)
    private val worker = Executors.newSingleThreadExecutor()

    //-------- Ham ho tro --------
    // In log, chi ban debug
    private fun d(msg: String) {
        if(debug) Log.i(TAG, msg)
    }

    private fun ByteArray.hex() = joinToString ( "" ) {"%02x".format(it)}

    // Dong ho duy nhat cua ung dung (ms)
    fun now(): Long = System.currentTimeMillis()

    // Kiem tra lai Bluetooth (mo app, bam Gui, cap quyen xong)
    fun checkBluetooth(): BleLink.State? = link?.check()

    // Doi ten hien thi (1..32 ky tu). Ten chi di theo the lien he / ma QR:
    // nguoi da luu minh tu truoc van giu ten cu cho den khi dan / quet lai the moi
    fun rename(name: String): Boolean {
        val clean = name.trim().take(NAME_MAX)
        val v = vault ?: return false
        val cur = me ?: return false
        if (clean.isEmpty() || clean == cur.name) return false
        me = v.rename(cur, clean)
        return true
    }

    // Chi de xem thu: doc lai identity.bin va in khoi boc thanh IV / ban ma / the
    private fun logWrapper() {
        DataInputStream(FileInputStream(File(filesDir, "keys/identity.bin"))).use {
                s -> s.readUnsignedByte()
            s.readUTF()
            val blob = ByteArray(s.readUnsignedShort()).also { s.readFully(it) }
            d("     IV: ${blob.copyOfRange(0, 12).hex()}")
            d("     ban ma: ${blob.copyOfRange(12, blob.size - 16).hex()}")
            d("     the: ${blob.copyOfRange(blob.size - 16, blob.size).hex()}")
        }
    }

    //-------- Thong bao --------
    // Tao 2 kenh thong bao (Android 8+): chay nen (khong keu, nam im) va tin moi
    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "Chạy nền", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(CH_MSG, "Tin nhắn", NotificationManager.IMPORTANCE_HIGH))
    }

    // Bam vao thong bao thi mo app; peerHex khac null thi mo thang man nhan rieng voi nguoi do
    private fun openApp(peerHex: String?, code: Int): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (peerHex != null) i.putExtra(EXTRA_PEER, peerHex)
        return PendingIntent.getActivity(this, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    // Thong bao co dinh cua dich vu chay nen
    fun serviceNotification(): Notification = Notification.Builder(this, CH_SERVICE)
        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
        .setContentTitle("OfflineMesh đang chạy nền")
        .setContentText("Nhận và chuyển tiếp tin qua Bluetooth")
        .setOngoing(true)
        .setContentIntent(openApp(null, NOTI_SERVICE))
        .build()

    // Tin moi den khi khong mo app: hien thong bao (dang mo app thi man hinh tu ve lai, khong thong bao)
    // Android 13+ chua cap quyen thong bao thi he thong tu bo qua
    private fun notifyNew(m: InMsg) {
        if (onChange != null) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val c = contacts.firstOrNull { it.publicKey.contentEquals(m.from) }
        val priv = m.type == Type.TEXT || m.type == Type.IMAGE
        val body = if (m.type == Type.IMAGE) "[Ảnh]" else m.text     // tin anh: khong hien byte anh trong thong bao
        val who = c?.name ?: ("người lạ " + Crypto.fingerprintOf(m.from).take(4))
        val id = if (priv) 1000 + (m.from.contentHashCode() and 0xFFFF) else NOTI_PUBLIC
        val n = Notification.Builder(this, CH_MSG)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(if (priv) "Tin riêng từ $who" else "Tin công khai từ $who")
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setVisibility(if (priv) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openApp(if (priv) m.from.hex() else null, id))
            .build()
        try {
            nm.notify(id, n)
        } catch (e: SecurityException) {
            // quyen thong bao vua bi thu hoi: bo qua, tin van nam trong hop thu den
        }
    }

    //-------- Chay nen --------
    // Da duoc bo qua toi uu pin chua (chua thi Samsung / Xiaomi... van co the tat app khi khong mo)
    // Chi la lop bao ve them: dich vu chay nen (serviceRunning) van chay khi chua bo toi uu pin
    fun backgroundAllowed(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    // Nguoi dung da bam an goi y tat toi uu pin chua
    fun batteryHintHidden(): Boolean = File(filesDir, HIDE_BATTERY_FILE).exists()

    // An goi y tat toi uu pin (nho lai bang 1 tep rong)
    fun hideBatteryHint() {
        runCatching { File(filesDir, HIDE_BATTERY_FILE).createNewFile() }
    }

    // Bat dich vu chay nen; chi bat khi da co quyen Bluetooth (Android 14+ bat buoc)
    // Goi khi app dang mo (Android 12+ cam bat tu nen) hoac khi may vua khoi dong xong
    fun startBackground() {
        if (link?.hasPermissions() != true) return
        runCatching { startForegroundService(Intent(this, MeshService::class.java)) }
            .onFailure { Log.e(TAG, "Khong bat duoc chay nen: ", it) }
    }

    //-------- Khoi tao --------
    // Noi Bluetooth voi Mesh: su kien Bluetooth -> luong worker -> Mesh
    private fun wire(ble: BleLink, m: Mesh) {
        m.onChange = { onChange?.invoke() }
        m.onNew = { notifyNew(it) }
        ble.onStatus = { onChange?.invoke() }
        ble.listener = object : LinkListener {
            override fun onPeer(peer: String) {
                d("Ket noi san sang: $peer")
                worker.execute { m.onPeer(peer) }
            }
            override fun onPeerGone(peer: String) {
                d("Ngat ket noi: $peer")
                worker.execute { m.onPeerGone(peer) }
            }
            override fun onFrame(peer: String, raw: ByteArray) {
                worker.execute { m.onFrame(peer, raw) }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        debug = ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        d("OfflineMesh khoi dong")
        runCatching { createChannels() }
        try {
            val v = KeyVault(File(filesDir, "keys"))
            vault = v
            val saved = v.identity()
            val id = if(saved != null) {
                d("=== Da co danh tinh ===")
                d("Khoa rieng sau khi mo khoa khoi boc (${saved.privateKey.size} byte): ${saved.privateKey.hex()}")
                saved
            } else {
                d("== Lan dau cai dat: tao danh tinh ==")
                val fresh = Crypto.newIdentity(DEFAULT_NAME)
                d("Khoa rieng truoc khi boc (${fresh.privateKey.size} byte): ${fresh.privateKey.hex()}")
                v.saveIdentity(fresh)
                runCatching { logWrapper() }
                fresh
            }
            me = id
            d("Khoa cong khai (${id.publicKey.size} byte): ${id.publicKey.hex()}")
            d("id: ${Crypto.idOf(id.publicKey).hex()} | van tay: ${Crypto.fingerprintOf(id.publicKey)}")
            d("Danh ba: ${v.contacts().size} lien he")

            val box = OutBox(File(filesDir, "outbox.bin")) {now()}
            if(box.recovered) d("outbox.bin bi hong")
            val relay = OutBox(File(filesDir, "relay.bin"), 0L) { now() }
            val inbox = InBox(File(filesDir, "inbox.bin")) { now() }

            val ble = BleLink(this, Crypto.idOf(id.publicKey))
            val m = Mesh(id, box, relay, inbox, ble, { v.contacts() }) {now()}
            wire(ble, m)
            mesh = m
            link = ble
            val all = box.all()
            d("Hang doi gui ${all.size} tin voi ${box.pending().size} tin dang day tri gui")
            d("Bluetooth: ${ble.check()}")
        } catch (e : Exception) {
            error = e;
            Log.e(TAG, "Khoi tao that bai: ", e)
        }
    }
}

/**
 * Dich vu chay nen (foreground service, loai connectedDevice)
 *      Chi giu tien trinh o muc uu tien cao de Android khong tat khi khong mo app
 *      Khong xu ly tin, khong dung Bluetooth truc tiep: BleLink va Mesh van nam trong MeshApp (cung tien trinh)
 *      START_STICKY: bi he thong tat thi Android tu bat lai -> MeshApp nap lai moi thu tu dia
 */
class MeshService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as MeshApp
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, app.serviceNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(1, app.serviceNotification())
            }
        } catch (e: Exception) {
            // thieu quyen Bluetooth (Android 14+) hoac bi cam bat tu nen: dung, lan mo app sau se bat lai
            Log.e("OM", "Khong chay nen duoc: ", e)
            app.serviceRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        app.serviceRunning = true
        app.checkBluetooth()
        app.onChange?.invoke()      // man hinh dang mo ve lai dong "chay nen"
        return START_STICKY
    }

    // Dich vu bi tat (he thong hoac stopSelf): danh dau de man hinh bao dung
    override fun onDestroy() {
        (application as MeshApp).apply {
            serviceRunning = false
            onChange?.invoke()
        }
        super.onDestroy()
    }
}

// Khoi dong may xong: bat lai chay nen ma khong can mo app (chi khi da cap quyen Bluetooth)
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        (context.applicationContext as MeshApp).startBackground()
    }
}