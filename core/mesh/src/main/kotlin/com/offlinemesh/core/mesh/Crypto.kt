package com.offlinemesh.core.mesh

import com.offlinemesh.core.model.FirstH
import com.offlinemesh.core.model.ID_LEN
import com.offlinemesh.core.model.Identity
import com.offlinemesh.core.model.MAX_SIZE
import com.offlinemesh.core.model.NONCE_LEN
import com.offlinemesh.core.model.PRIV_LEN
import com.offlinemesh.core.model.PUB_LEN
import com.offlinemesh.core.model.Type
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Tao khoa, ma hoa va ky (chi dung thuat toan chuan co san trong JCA, khong tu che):
 *      Khoa ca nhan: ECDH tren duong cong P-256
 *      Khoa chung 2 nguoi: HKDF-SHA256 tu bi mat ECDH
 *      Tin rieng: ma hoa AES-256-GCM
 *      Tin cong khai: khong ma hoa, ky ECDSA P-256 + SHA-256
 */
object Crypto {

    const val TAG_LEN = 16                          // do dai the xac thuc GCM (byte)
    const val SIG_LEN = 64                          // do dai chu ky tho r (32) || s (32)
    const val PUBLIC_LEN = PUB_LEN + SIG_LEN        // dau body tin cong khai: khoa cong khai (65) || chu ky (64)
    private val rng = SecureRandom()
    private val PAIR_LABEL = "OfflineMesh/PairKey".toByteArray()        // nhan tach mien khi dan xuat khoa chung
    private val SIG_LABEL = "OfflineMeshBasic/SIG_PUB".toByteArray()    // nhan tach mien khi ky tin cong khai

    // Khoi tao tham so duong cong
    private val params: ECParameterSpec by lazy {
        (newPairKey().public as ECPublicKey).params
    }

    /// -------- Cac ham can thiet de tao khoa va ma hoa -------------
    // Bam bao mat mot chieu du lieu
    // Danh cho node trung gian kiem loi/trung
    // Tao ma bam bao mat de kiem tra tin co loi/trung
    private fun sha256(data : ByteArray) : ByteArray {
        return MessageDigest.getInstance("SHA-256").digest(data)
    }

    // Bao mat bam mot chieu kem khoa va du lieu
    // Danh cho ben nhan
    // Tao ma bam bao mat kiem tra nguoi gui + tin co loi/trung
    private fun hmac(key : ByteArray, data : ByteArray) : ByteArray {
        return Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }
    }

    // Tao cap khoa bi mat va khoa cong khai
    private fun newPairKey() : KeyPair {
        return KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"), rng)
            generateKeyPair()
        }
    }

    // Chuyen mang byte tho thanh khoa bi mat
    private fun toPrivate(pridata : ByteArray) : ECPrivateKey {
        return KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, pridata), params)) as ECPrivateKey
    }

    // Chuyen mang byte tho thanh khoa cong khai
    private fun toPublic(pubdata : ByteArray) : ECPublicKey {
        require(pubdata.size == PUB_LEN && pubdata[0] == 0x04.toByte()) {"Khoa cong khai co dinh dang khong dung"}
        val x = BigInteger(1, pubdata.copyOfRange(1, 33))
        val y = BigInteger(1, pubdata.copyOfRange(33, 65))
        val p = (params.curve.field as ECFieldFp).p

        // y^2 = x^3 + ax + b (mod p) chan khoa cong khai gia khong nam tren duong con
        val left = y.multiply(y).mod(p)
        val right = x.multiply(x).multiply(x).add(params.curve.a.multiply(x)).add(params.curve.b).mod(p)
        require(x < p && y < p && left == right) {"Khoa cong khai khong hop le"}
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey
    }

    // Chuyen BigInteger -> ByteArray voi kich thuoc cho truoc (bo byte 0 dau thua hoac dem 0 phia truoc)
    private fun fixed(n : BigInteger, len : Int) : ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == len -> b
            b.size == len + 1 && b[0] == 0.toByte() -> b.copyOfRange(1, len + 1)
            b.size < len -> ByteArray(len - b.size).plus(b)
            else -> throw IllegalArgumentException("So qua lon so voi $len byte")
        }
    }

    //-------------- Danh tinh --------------
    // Tao danh tinh chinh minh
    fun newIdentity(name: String): Identity {
        val kp = newPairKey()
        val priv = kp.private as ECPrivateKey
        val pub = kp.public as ECPublicKey
        return Identity(name, fixed(priv.s, PRIV_LEN), byteArrayOf(4) + fixed(pub.w.affineX, 32) + fixed(pub.w.affineY, 32))
    }

    // Bam khoa cong khai
    fun idOf(pubKey: ByteArray): ByteArray {
        return sha256(pubKey).copyOf(ID_LEN)
    }

    // Kiem tra khoa cong khai hop le (dung dinh dang va nam tren duong cong), dung khi them lien he
    fun isValidPublic(pubKey: ByteArray): Boolean = runCatching { toPublic(pubKey) }.isSuccess

    // Tao van tay (Thuc chat la bam bao mat tu khoa cong khai de doc ~ bam khoa chung)
    fun fingerprintOf(pubKey: ByteArray): String {
        return sha256(pubKey).copyOf(10).joinToString("") {
            "%02X".format(it)
        }.chunked(4).joinToString(" ")
    }

    //-------- Khoa chung cua mot cap ----------
    // Bam an toan du lieu ikm voi salt
    internal fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac(if(salt.isEmpty()) ByteArray(32) else salt, ikm)
        return hmac(prk, info + 1.toByte())
    }

    // Tao khoa chung tu khoa chung cua chinh minh va nguoi khac
    fun pairKey(me: Identity, peerPub: ByteArray): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(toPrivate(me.privateKey))
        ka.doPhase(toPublic(peerPub), true)
        val z = ka.generateSecret()

        val mineFirst = BigInteger(1, me.publicKey) <= BigInteger(1, peerPub)
        val lo = if(mineFirst) me.publicKey else peerPub
        val hi = if(mineFirst) peerPub else me.publicKey
        return hkdf(z, ByteArray(0), PAIR_LABEL + lo + hi)
    }

    //------------------- Ma hoa / Giai ma data
    // Tao du lieu tien ma hoa dam bao khong can thiep header (phan khong ma hoa)
    private fun aad(h : FirstH) : ByteArray {
        return byteArrayOf(h.ver.toByte(), h.type.code.toByte(), (h.msgId shr 8).toByte(), h.msgId.toByte()) + h.src + h.dst
    }

    // Tao nonce cho moi ban tin moi
    fun randomNonce() : ByteArray {
        return ByteArray(NONCE_LEN).also {rng.nextBytes(it)}
    }

    // Ma hoa du lieu voi nonce va khoa chung
    // Tra ve ban ma gom data + auth dam bao khong can thiep header -> cho vao FirstH
    fun seal(key: ByteArray, h: FirstH, plain: ByteArray) : ByteArray {
        require(plain.size + TAG_LEN <= MAX_SIZE) {"Tin qua dai"}
        require(h.size == plain.size + TAG_LEN) {"h.size khong bang do dai ban tin"}
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LEN * 8, h.nonce))
        c.updateAAD(aad(h))
        return c.doFinal(plain)
    }

    // Giai ma ban ma voi nonce va khoa chung
    // Tra ve ban ro data va dam bao header khong bi can thiep
    fun open(key: ByteArray, h: FirstH, cipher: ByteArray) : ByteArray? {
        if(cipher.size != h.size || cipher.size <= TAG_LEN) return null
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LEN * 8, h.nonce))
            c.updateAAD(aad(h))
            c.doFinal(cipher)
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    //--------------- Danh cho tin cong khai -----------
    // Phan duoc ky: nhan || aad || nonce || noi dung (ttl khong duoc ky vi node trung gian phai giam)
    private fun signedPath(h: FirstH, text: ByteArray): ByteArray = SIG_LABEL + aad(h) + h.nonce + text

    // Chu ky dang DER (Java tra ve khi ky) -> dang tho r (32) || s (32)
    private fun derToRaw(der: ByteArray): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte() && der[2] == 0x02.toByte()) {
            "Chu khi DER khong hop le"
        }
        val rlen = der[3].toInt()
        require(der[4 + rlen] == 0x02.toByte()) {"Chu ki DER khong hop le"}
        val slen = der[5 + rlen].toInt()
        val r = BigInteger(1, der.copyOfRange(4, 4 + rlen))
        val s = BigInteger(1, der.copyOfRange(6 + rlen, 6 + rlen + slen))
        return fixed(r, 32) + fixed(s, 32)
    }

    // Chu ky dang tho r (32) || s (32) -> dang DER (Java can khi kiem)
    private fun rawToDer(raw: ByteArray): ByteArray {
        require(raw.size == SIG_LEN) {"Kich thuoc chu ki khong hop le"}
        val r = BigInteger(1, raw.copyOfRange(0, 32)).toByteArray()
        val s = BigInteger(1, raw.copyOfRange(32, 64)).toByteArray()
        val body = byteArrayOf(0x02, r.size.toByte()) + r + byteArrayOf(0x02, s.size.toByte()) + s
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    // Ky tin cong khai
    // Tra ve body = khoa cong khai (65) || chu ky (64) || noi dung
    fun signPublic(me: Identity, h: FirstH, text: ByteArray): ByteArray {
        require(h.type == Type.TEXTPUBLIC) {"Chi ki tin loai public"}
        require(h.size == PUBLIC_LEN + text.size && h.size <= MAX_SIZE) {"Kich thuoc khong hop le"}
        require(h.src.contentEquals(idOf(me.publicKey))) {"src phai la id cua chinh minh"}
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(toPrivate(me.privateKey), rng)
        s.update(signedPath(h, text))
        return me.publicKey + derToRaw(s.sign()) + text
    }

    // Kiem tin cong khai
    // Tra ve noi dung neu khoa khop src va chu ky dung, nguoc lai tra ve null
    fun openPublic(h: FirstH, body: ByteArray): ByteArray? {
        if(h.type != Type.TEXTPUBLIC || body.size != h.size || body.size <= PUBLIC_LEN) return null
        val pub = body.copyOfRange(0, PUB_LEN)
        if(!idOf(pub).contentEquals(h.src)) return null
        val text = body.copyOfRange(PUBLIC_LEN, body.size)
        return try {
            val s = Signature.getInstance("SHA256withECDSA")
            s.initVerify(toPublic(pub))
            s.update(signedPath(h, text))
            if(s.verify(rawToDer(body.copyOfRange(PUB_LEN, PUBLIC_LEN)))) text else null
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}