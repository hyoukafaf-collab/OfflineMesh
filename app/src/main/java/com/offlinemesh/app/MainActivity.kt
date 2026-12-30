package com.offlinemesh.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanIntentResult
import com.journeyapps.barcodescanner.ScanOptions

/** Chỉ chế độ dọc (khai báo trong manifest). Mesh tự bật khi đủ điều kiện, không có nút Bắt đầu. */
class MainActivity : ComponentActivity(), Host {
    private companion object {
        const val REQ_BT = 1        // ma yeu cau cap quyen Bluetooth
    }

    override val context: Context get() = this
    override val app: MeshApp get() = application as MeshApp

    // man hinh (trang thai) dang hien
    private var current: Screen? = null

    // khung chung: thanh tren, thanh tab thu gon duoc, dong trang thai (xem Shell)
    private lateinit var shell: Shell

    // mo man quet QR (zxing-android-embedded, tu xin quyen camera), phai dang ky khi tao Activity
    private val scanner = registerForActivityResult(ScanContract()) { onScanned(it) }

    // mo trinh chon anh cua he thong (khong can quyen doc bo nho: he thong chi cap quyen doc dung anh duoc chon)
    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { onPicked(it) }

    //-------- Khung man hinh --------
    // Doi sang man hinh khac (doi trang thai)
    override fun go(next: Screen) {
        current = next
        shell.show(next)
    }

    // Ve lai khung va man hinh hien tai (them ban, doi ten, tin moi, Bluetooth doi trang thai)
    override fun refresh() {
        shell.refresh()
    }

    // Nut Back: chuyen cho man hinh hien tai, man hinh khong xu ly thi thoat app
    private fun back() {
        if (current?.onBack() != true) finish()
    }

    //-------- Mo man hinh tu thong bao --------
    // Thong bao tin rieng mang khoa cong khai (hex) nguoi gui: mo thang man nhan rieng voi nguoi do
    private fun openFrom(i: Intent?) {
        val hex = i?.getStringExtra(EXTRA_PEER) ?: return
        val c = app.contacts.firstOrNull { it.publicKey.joinToString("") { b -> "%02x".format(b) } == hex } ?: return
        go(PrivateScreen(this, c))
    }

    //-------- Quet ma QR --------
    // Mo camera quet ma QR: chi doc ma QR, khong keu bip, xoay theo cach cam may
    override fun scanQr() {
        scanner.launch(ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Đưa mã QR của bạn bè vào khung")
            setBeepEnabled(false)
            setOrientationLocked(false)
        })
    }

    // Quet xong: dua ma ve man Ma QR de kiem tra va them ban (dang o man khac thi mo man Ma QR truoc)
    //      Huy quet thi thoi, bi tu choi quyen camera thi bao
    private fun onScanned(r: ScanIntentResult) {
        val text = r.contents
        if (text == null) {
            if (r.originalIntent?.hasExtra(Intents.Scan.MISSING_CAMERA_PERMISSION) == true)
                Toast.makeText(this, "Chưa có quyền camera, không quét được mã QR", Toast.LENGTH_SHORT).show()
            return
        }
        val s = current as? AccountScreen ?: AccountScreen(this).also { go(it) }
        s.onScanned(text)
    }

    //-------- Chon anh --------
    // Mo trinh chon anh (chi file anh)
    override fun pickImage() {
        picker.launch("image/*")
    }

    // Chon xong: dua anh ve man nhan rieng dang mo de nen va gui; huy chon thi thoi
    private fun onPicked(uri: Uri?) {
        if (uri == null) return
        val s = current as? PrivateScreen
        if (s == null) {
            Toast.makeText(this, "Hãy mở cuộc trò chuyện riêng rồi chọn ảnh lại", Toast.LENGTH_SHORT).show()
            return
        }
        s.onImage(uri)
    }

    //-------- Bluetooth --------
    // Quyen can xin: quyen Bluetooth + quyen thong bao (Android 13+, de bao tin moi khi khong mo app)
    private fun permissionsToAsk(link: BleLink): Array<String> {
        val notify = Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        return if (notify) link.permissions() + Manifest.permission.POST_NOTIFICATIONS else link.permissions()
    }

    // Mo hop thoai bat Bluetooth cua he thong
    // Android 12+ can quyen BLUETOOTH_CONNECT: kiem tra ngay tai cho va bat SecurityException (quyen co the bi thu hoi bat cu luc nao)
    private fun enableBluetooth() {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        try {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (e: SecurityException) {
            // quyen vua bi thu hoi: lan bam sau check() se tra NO_PERMISSION va xin lai
        } catch (e: ActivityNotFoundException) {
            // may khong co hop thoai nay: nguoi dung tu bat trong cai dat
        }
    }

    // Kiem tra lai trang thai roi xu ly dung buoc dang thieu
    override fun askBluetooth() {
        val link = app.link ?: return
        when (link.check()) {
            BleLink.State.NO_PERMISSION -> requestPermissions(permissionsToAsk(link), REQ_BT)
            BleLink.State.BLUETOOTH_OFF -> enableBluetooth()
            BleLink.State.LOCATION_OFF -> runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            else -> {}
        }
        refresh()
    }

    // Dich vu chay nen chua chay: bat lai (app dang mo nen Android cho phep)
    // Dang chay: mo hop thoai cho app khong bi toi uu pin (khong mo duoc thi mo danh sach cai dat pin)
    @Suppress("BatteryLife")
    override fun askBackground() {
        if (!app.serviceRunning) {
            app.startBackground()
            refresh()
            return
        }
        val ok = runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }.isSuccess
        if (!ok) runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    // Cap quyen xong (dong y hay tu choi): kiem tra lai va ve lai
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        app.checkBluetooth()
        app.startBackground()       // du quyen Bluetooth thi bat chay nen ngay
        refresh()
    }

    //-------- Vong doi Activity --------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // nhan nut Back tren moi phien ban Android (ke ca cu chi vuot Back cua Android 13+)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
        shell = Shell(this)
        setContentView(shell.root)
        // man dau: Cong khai (khoi tao loi thi vao man Ma QR, noi hien ly do loi)
        go(if (app.mesh != null) PublicScreen(this) else AccountScreen(this))
        openFrom(intent)
        // xin quyen 1 lan khi mo app; tu choi thi dung nut "Cap quyen" tren thanh trang thai
        app.link?.let { if (!it.hasPermissions()) requestPermissions(permissionsToAsk(it), REQ_BT) }
    }

    // App dang mo ma bam vao thong bao: mo man nhan rieng tuong ung
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFrom(intent)
    }

    // Mo lai app thi man hinh doc lai trang thai (het han 48 gio...)
    // va kiem tra lai Bluetooth, nghe su kien de ve lai khi co tin moi / may moi
    override fun onResume() {
        super.onResume()
        app.onChange = { runOnUiThread { refresh() } }
        app.checkBluetooth()
        app.startBackground()       // bat (hoac giu) chay nen moi lan mo app, Android 12+ chi cho bat khi app dang mo
        refresh()
    }

    // An app: thoi ve lai giao dien (Bluetooth van chay de nhan va chuyen tiep tin)
    override fun onPause() {
        super.onPause()
        app.onChange = null
    }
}