package com.maxrave.ktorext.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.CC_SHA1_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA512_DIGEST_LENGTH
import platform.CoreCrypto.kCCHmacAlgSHA1
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreCrypto.kCCHmacAlgSHA512
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

@OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class)
actual class Hmac actual constructor(
    private val algorithm: String,
    private val secretKey: String,
) {
    private val tokenTtlMs: Long = 300_000L

    actual fun getMacTimestampPair(uri: String): Pair<String, String> {
        val timestamp = Clock.System.now().toEpochMilliseconds().toString()
        val data = "$timestamp$uri"
        val hmac = generateHmac(data)
        return hmac to timestamp
    }

    actual fun generateHmac(data: String): String {
        val (ccAlg, digestLen) =
            when {
                algorithm.equals("HmacSHA1", ignoreCase = true) -> kCCHmacAlgSHA1 to CC_SHA1_DIGEST_LENGTH
                algorithm.equals("HmacSHA512", ignoreCase = true) -> kCCHmacAlgSHA512 to CC_SHA512_DIGEST_LENGTH
                else -> kCCHmacAlgSHA256 to CC_SHA256_DIGEST_LENGTH
            }
        val keyBytes = secretKey.encodeToByteArray()
        val dataBytes = data.encodeToByteArray()
        val output = ByteArray(digestLen)

        // Pin non-empty backing arrays safely (a zero-length ByteArray cannot addressOf(0)).
        val safeKey = if (keyBytes.isEmpty()) ByteArray(1) else keyBytes
        val safeData = if (dataBytes.isEmpty()) ByteArray(1) else dataBytes

        safeKey.usePinned { pinnedKey ->
            safeData.usePinned { pinnedData ->
                output.usePinned { pinnedOut ->
                    CCHmac(
                        algorithm = ccAlg,
                        key = pinnedKey.addressOf(0),
                        keyLength = keyBytes.size.toULong(),
                        data = pinnedData.addressOf(0),
                        dataLength = dataBytes.size.toULong(),
                        macOut = pinnedOut.addressOf(0),
                    )
                }
            }
        }
        return Base64.encode(output)
    }

    actual fun validateHmac(
        data: String,
        hmac: String,
    ): Boolean = generateHmac(data) == hmac

    actual fun isValidTimestamp(timestamp: String): Boolean {
        val requestTime = timestamp.toLongOrNull() ?: return false
        val currentTime = Clock.System.now().toEpochMilliseconds()
        return (currentTime - requestTime) < tokenTtlMs
    }
}
