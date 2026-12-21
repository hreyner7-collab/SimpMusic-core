package com.maxrave.kotlinytmusicscraper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

internal actual fun desEcbDecryptBase64(
    encryptedBase64: String,
    key: String,
): String? = null

internal actual suspend fun <T> runBlockingIoInterruptible(block: () -> T): T =
    withContext(Dispatchers.IO) { block() }
