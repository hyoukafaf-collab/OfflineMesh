package com.offlinemesh.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import com.offlinemesh.core.model.Identity
import com.offlinemesh.core.model.Contact
import com.offlinemesh.core.model.PUB_LEN

// Tham so boc khoa rieng bang khoa AES nam trong Android Keystore
private const val KEYSTORE = "AndroidKeyStore"                  // kho khoa cua Android
private const val KEY_ALIAS = "OfflineMeshBasic"                // ten khoa AES trong kho
private const val WRAP_ALGO = "AES/GCM/NoPadding"               // thuat toan boc khoa
private const val WRAP_IV_LEN = 12                              // do dai IV (byte)
private const val WRAP_TAG_LEN = 16                             // do dai the xac thuc (byte)
private val WRAP_AAD = "OfflineMeshBasic".toByteArray()         // gan khoi boc voi dung muc dich cua no

/**
 * Kho luu tru khoa :
 *      Dinh danh ca nhan: luu tai identity.bin
 *      Danh ban lien he: luu tai contacts.bin
 *
 *      Cac ham thanh phan:
 *          Ma hoa noi dun ghi vao file
 *          Tra ve dinh danh ca nhan Identity
 *          Tra ve danh ba lien he List<Contact>
 *          Tao ma dinh danh vao file identity.bin (1 lan duy nhat)
 *          Them vao lien he vao danh ba file contacts.bin
 */
interface KeyWrap {
    // Lay khoa AES trong Android Keystore, chua co thi tao moi (dung duoc nhung khong doc ra duoc)
    private fun aesKey() : SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let {return it}
        val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    // Boc khoa rieng: tra ve IV (12) || ban ma || the (16)
    fun wrap(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(WRAP_ALGO)
        c.init(Cipher.ENCRYPT_MODE, aesKey())
        c.updateAAD(WRAP_AAD)
        check(c.iv.size == WRAP_IV_LEN) { "IV sai kich thuoc" }
        return c.iv + c.doFinal(plain)
    }

    // Mo khoi boc, sai khoa hoac bi sua thi nem AEADBadTagException
    fun unwrap(blob: ByteArray): ByteArray {
        require(blob.size > WRAP_IV_LEN + WRAP_TAG_LEN) { "Khoi khoa qua ngan" }
        val c = Cipher.getInstance(WRAP_ALGO)
        c.init(Cipher.DECRYPT_MODE, aesKey(), GCMParameterSpec(WRAP_TAG_LEN * 8, blob, 0, WRAP_IV_LEN))
        c.updateAAD(WRAP_AAD)
        return c.doFinal(blob, WRAP_IV_LEN, blob.size - WRAP_IV_LEN)
    }

    object keyWrap : KeyWrap
}

class KeyVault(private val dir: File) : KeyWrap{
    private companion object {
        const val FORMAT = 1        // phien ban dinh dang tep identity.bin va contacts.bin
        const val NAME_MAX = 32     // ten lien he toi da (ky tu)
    }

    private val idFile = File(dir, "identity.bin")
    private val contactsFile = File(dir, "contacts.bin")
    private var list: List<Contact> = emptyList()

    init {
        dir.mkdirs()
        list = readContacts()
    }

    //-------- Doc / ghi tep --------
    // Viet tam vao bo dem
    // Viet hoan chinh thi chuyen vao file dich
    // --> viec chi viet khi viet het, tranh doc trong luc viet
    private fun writeAtomic(target: File, body: (DataOutputStream) -> Unit) {
        val tmp = File(dir, target.name + ".tmp")
        FileOutputStream(tmp).use { fos ->
            val out = DataOutputStream(BufferedOutputStream(fos))
            body(out)
            out.flush()
            fos.fd.sync()
        }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    // Doc  tu file danh ba (contacts.bin)
    // Tra ve null neu chua co file
    // Tra ve danh ba lien he neu co
    private fun readContacts(): List<Contact> {
        if (!contactsFile.exists()) return emptyList()
        return DataInputStream(BufferedInputStream(FileInputStream(contactsFile))).use { s ->
            check(s.readUnsignedByte() == FORMAT) { "contacts.bin sai phien ban" }
            val out = ArrayList<Contact>()
            repeat(s.readInt()) {
                val name = s.readUTF()
                val pub = ByteArray(PUB_LEN).also { s.readFully(it) }
                out += Contact(name, pub)
            }
            out
        }
    }

    // Viet vao file danh ba lien he (contacts.bin)
    private fun writeContact(all: List<Contact>) = writeAtomic(contactsFile) { out ->
        out.writeByte(FORMAT)
        out.writeInt(all.size)
        for (c in all) {
            out.writeUTF(c.name)
            out.write(c.publicKey)
        }
    }

    //-------- Dinh danh --------
    // Doc dinh danh tu file identity.bin
    // Tra ve null neu khong co dinh danh
    // Tra ve doi tuong Identity (trong lop Keys)
    @Synchronized
    fun identity(): Identity? {
        if (!idFile.exists()) return null
        return DataInputStream(BufferedInputStream(FileInputStream(idFile))).use { s ->
            check(s.readUnsignedByte() == FORMAT) { "identity.bin sai phien ban" }
            val name = s.readUTF()
            val blob = ByteArray(s.readUnsignedShort()).also { s.readFully(it) }
            val pub = ByteArray(PUB_LEN).also { s.readFully(it) }
            Identity(name, unwrap(blob), pub)
        }
    }

    // Ham viet dinh danh vao file identity.bin
    // Khong ghi da neu da co
    @Synchronized
    fun saveIdentity(i: Identity) {
        check(!idFile.exists()) { "Da co danh tinh, khong ghi de" }
        val blob = wrap(i.privateKey)
        writeAtomic(idFile) { out ->
            out.writeByte(FORMAT)
            out.writeUTF(i.name)
            out.writeShort(blob.size)
            out.write(blob)
            out.write(i.publicKey)
        }
    }

    // Doi ten hien thi: ghi lai identity.bin voi ten moi, giu nguyen cap khoa
    // (saveIdentity khong cho ghi de nen doi ten dung ham rieng nay)
    @Synchronized
    fun rename(i: Identity, name: String): Identity {
        val next = Identity(name, i.privateKey, i.publicKey)
        val blob = wrap(i.privateKey)
        writeAtomic(idFile) { out ->
            out.writeByte(FORMAT)
            out.writeUTF(next.name)
            out.writeShort(blob.size)
            out.write(blob)
            out.write(next.publicKey)
        }
        return next
    }

    //-------- Danh ba lien he --------
    // Tra ve danh ba lien he
    @Synchronized
    fun contacts(): List<Contact> = list

    // Them vao danh ba lien he
    @Synchronized
    fun addContact(c: Contact): Boolean {
        if (list.any { it.publicKey.contentEquals(c.publicKey) }) return false
        val next = list + c
        writeContact(next)
        list = next
        return true
    }

    // Doi ten 1 lien he (tren may nay, khong gui di dau). Tra ve lien he moi, ten trong / giong ten cu / khong co lien he thi null
    @Synchronized
    fun renameContact(publicKey: ByteArray, name: String): Contact? {
        val clean = name.trim().take(NAME_MAX)
        val old = list.firstOrNull { it.publicKey.contentEquals(publicKey) } ?: return null
        if (clean.isEmpty() || clean == old.name) return null
        val renamed = Contact(clean, old.publicKey)
        val next = list.map { if (it === old) renamed else it }
        writeContact(next)
        list = next
        return renamed
    }

    // Xoa khoi danh ba lien he theo khoa cong khai (khong co thi tra ve false)
    @Synchronized
    fun removeContact(publicKey: ByteArray): Boolean {
        val next = list.filterNot { it.publicKey.contentEquals(publicKey) }
        if (next.size == list.size) return false
        writeContact(next)
        list = next
        return true
    }
}