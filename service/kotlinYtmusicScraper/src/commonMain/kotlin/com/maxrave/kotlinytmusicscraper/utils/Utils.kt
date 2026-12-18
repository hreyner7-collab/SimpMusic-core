package com.maxrave.kotlinytmusicscraper.utils

import com.maxrave.kotlinytmusicscraper.models.response.AudioData
import com.maxrave.logger.Logger
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

fun ByteArray.toHex(): String = joinToString(separator = "") { eachByte -> (eachByte.toInt() and 0xFF).toString(16).padStart(2, '0') }

fun sha1(str: String): String {
    val bytes = str.encodeToByteArray()
    val bitLen = bytes.size.toLong() * 8L
    val padLen = ((56 - (bytes.size + 1) % 64) + 64) % 64
    val msg = ByteArray(bytes.size + 1 + padLen + 8)
    bytes.copyInto(msg)
    msg[bytes.size] = 0x80.toByte()
    for (i in 0 until 8) msg[msg.size - 1 - i] = ((bitLen ushr (i * 8)) and 0xff).toByte()
    var h0 = 0x67452301
    var h1 = -0x10325477
    var h2 = -0x67452302
    var h3 = 0x10325476
    var h4 = -0x3c2d1e10
    val w = IntArray(80)
    for (chunk in msg.indices step 64) {
        for (i in 0 until 16) {
            val o = chunk + i * 4
            w[i] = ((msg[o].toInt() and 0xff) shl 24) or ((msg[o + 1].toInt() and 0xff) shl 16) or ((msg[o + 2].toInt() and 0xff) shl 8) or (msg[o + 3].toInt() and 0xff)
        }
        for (i in 16 until 80) w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
        var a = h0
        var b = h1
        var c = h2
        var d = h3
        var e = h4
        for (i in 0 until 80) {
            val (f, k) =
                when (i) {
                    in 0..19 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                    in 20..39 -> (b xor c xor d) to 0x6ED9EBA1
                    in 40..59 -> ((b and c) or (b and d) or (c and d)) to -0x70e44324
                    else -> (b xor c xor d) to -0x359d3e2a
                }
            val tmp = a.rotateLeft(5) + f + e + k + w[i]
            e = d
            d = c
            c = b.rotateLeft(30)
            b = a
            a = tmp
        }
        h0 += a
        h1 += b
        h2 += c
        h3 += d
        h4 += e
    }
    return intArrayOf(h0, h1, h2, h3, h4).joinToString("") { it.toUInt().toString(16).padStart(8, '0') }
}

fun parseCookieString(cookie: String): Map<String, String> =
    cookie
        .split(";")
        .map { it.trim() }
        .filter { it.isNotEmpty() && '=' in it }
        .mapNotNull { entry ->
            val key = entry.substringBefore('=').trim()
            val value = entry.substringAfter('=').trim()
            if (key.isEmpty()) null else key to value
        }.toMap()

fun normalizeCookieString(cookie: String): String =
    parseCookieString(cookie).entries.joinToString("; ") { (k, v) -> "$k=$v" }

fun String.parseTime(): Int? {
    try {
        val parts =
            if (this.contains(":")) split(":").map { it.toInt() } else split(".").map { it.toInt() }
        if (parts.size == 2) {
            return parts[0] * 60 + parts[1]
        }
        if (parts.size == 3) {
            return parts[0] * 3600 + parts[1] * 60 + parts[2]
        }
    } catch (e: Exception) {
        return null
    }
    return null
}

@OptIn(ExperimentalTime::class)
fun generateNetscapeCookies(
    cookies: Map<String, String>,
    domain: String = ".example.com",
    path: String = "/",
    secure: Boolean = false,
    httpOnly: Boolean = false,
    expirationTimeSeconds: Long = Clock.System.now().epochSeconds + 86400 * 365,
): String {
    val header =
        "# Netscape HTTP Cookie File\n" +
            "# This is a generated file! Do not edit.\n\n"

    val cookieLines =
        cookies
            .map { (name, value) ->
                // Netscape format: domain, domainFlag, path, secure, expiration, name, value
                buildString {
                    append(domain)
                    append("\t")
                    append("TRUE") // domain flag - TRUE means domain includes subdomains
                    append("\t")
                    append(path)
                    append("\t")
                    append(if (secure) "TRUE" else "FALSE")
                    append("\t")
                    append(expirationTimeSeconds)
                    append("\t")
                    append(name)
                    append("\t")
                    append(value)
                }
            }.joinToString("\n")

    return header + cookieLines
}

fun String.decodeTidalManifest(): AudioData? {
    val decodedBytes = Base64.decode(this)
    val jsonString = decodedBytes.decodeToString()
    val json =
        Json {
            explicitNulls = false
            ignoreUnknownKeys = true
        }
    return try {
        json.decodeFromString<AudioData?>(jsonString)
    } catch (e: Exception) {
        Logger.e("Utils", "Failed to decode Tidal manifest: ${e.message}")
        e.printStackTrace()
        null
    }
}

fun String.decodeBase64(): String {
    val decodedBytes = Base64.decode(this)
    return decodedBytes.decodeToString()
}