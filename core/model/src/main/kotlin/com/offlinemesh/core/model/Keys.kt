package com.offlinemesh.core.model

/**
 * Model Dinh danh chinh minh va thong tin nguoi khac
 */
const val PRIV_LEN = 32     // Do dai khoa bi mat
const val PUB_LEN = 65      // Do dai khoa cong khai

// Dinh danh chinh minh, khoa rieng khong doi
class Identity (
    val name : String,
    val privateKey : ByteArray,
    val publicKey : ByteArray
) {
    init {
        require(privateKey.size == PRIV_LEN) {"Do dai khoa rieng sai"}
        require(publicKey.size == PUB_LEN && publicKey[0] == 0x04.toByte()) {
            "Dinh dang khoa cong khai sai"
        }
    }
}

// Thong tin cho nguoi da luu trong danh ban, dinh danh lien he la khoa cong khai
class Contact (
    val name : String,
    val publicKey: ByteArray
) {
    init {
        require(publicKey.size == PUB_LEN && publicKey[0] == 0x04.toByte()) {
            "Dinh dang khoa cong khai sai"
        }
    }
}