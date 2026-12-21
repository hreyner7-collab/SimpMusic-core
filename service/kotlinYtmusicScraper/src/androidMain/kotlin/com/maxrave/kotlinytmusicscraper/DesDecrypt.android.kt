package com.maxrave.kotlinytmusicscraper

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

internal actual fun desEcbDecryptBase64(
    encryptedBase64: String,
    key: String,
): String? =
    runCatching {
        val raw = Base64.decode(encryptedBase64.trim(), Base64.DEFAULT)
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.toByteArray(Charsets.US_ASCII), "DES"))
        String(cipher.doFinal(raw), Charsets.UTF_8)
    }.getOrNull()

internal actual suspend fun <T> runBlockingIoInterruptible(block: () -> T): T =
    runInterruptible(Dispatchers.IO, block)
