package com.maxrave.kotlinytmusicscraper

/**
 * Platform-specific DES-ECB (PKCS5Padding) Base64 decryptor used by the official JioSaavn web API
 * to unwrap `encrypted_media_url` directly with zero third-party proxy dependency.
 * Returns `null` on targets without JCA DES (e.g. iOS), which gracefully fall back to mirrors.
 */
internal expect fun desEcbDecryptBase64(
    encryptedBase64: String,
    key: String,
): String?

/**
 * Runs a blocking I/O call on `Dispatchers.IO` with genuine thread interruption on JVM/Android
 * (`runInterruptible`) so cancelled stream racers never stall behind shared locks.
 */
internal expect suspend fun <T> runBlockingIoInterruptible(block: () -> T): T
