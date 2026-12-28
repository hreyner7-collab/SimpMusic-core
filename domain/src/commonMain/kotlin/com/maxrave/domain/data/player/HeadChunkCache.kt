package com.maxrave.domain.data.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Strictly bounded in-memory cache holding the verified initial byte chunk (`0..N`, up to 128 KB)
 * captured during stream verification so the media player can decode and start audio output in 0 ms
 * from RAM instead of opening a second connection to re-download byte `0`.
 *
 * Memory budget: capped at [MAX_ENTRIES] (12) × [MAX_CHUNK_BYTES] (128 KB) = 1.5 MB worst-case
 * (~384 KB typical with 32 KB fast-probe chunks).
 */
object HeadChunkCache {
    const val MAX_ENTRIES: Int = 12
    const val MAX_CHUNK_BYTES: Int = 131_072
    val DEFAULT_TTL: Duration = 180.seconds

    data class Entry(
        val key: String,
        val bytes: ByteArray,
        val totalLength: Long?,
        val capturedAt: TimeMark,
        val ttl: Duration,
    ) {
        fun isExpired(): Boolean = capturedAt.elapsedNow() >= ttl
    }

    @kotlin.concurrent.Volatile
    var onEvict: ((String) -> Unit)? = null

    private val entries = MutableStateFlow<List<Entry>>(emptyList())

    private val dynamicParamRegex = Regex("([?&])(?:cpn|range)=[^&]*(&?)")

    /**
     * Normalizes transient per-session query parameters (`cpn=`, `range=`) so a head chunk captured
     * on the raw extractor URL matches after `StreamRepository` / `Media3` appends `cpn` or strips `range`.
     */
    fun normalizeUrlKey(url: String): String {
        if (url.isBlank()) return ""
        var current = url.trim()
        while (true) {
            val next =
                dynamicParamRegex.replace(current) { match ->
                    val leading = match.groupValues[1]
                    val trailing = match.groupValues[2]
                    when {
                        leading == "?" && trailing == "&" -> "?"
                        leading == "&" && trailing == "&" -> "&"
                        else -> ""
                    }
                }
            if (next == current) break
            current = next
        }
        return current.trimEnd('?', '&')
    }

    fun put(
        url: String,
        bytes: ByteArray,
        totalLength: Long?,
        timeSource: TimeSource = TimeSource.Monotonic,
        ttl: Duration = DEFAULT_TTL,
    ) {
        if (bytes.isEmpty()) return
        val key = normalizeUrlKey(url)
        if (key.isEmpty()) return
        val cappedBytes =
            if (bytes.size > MAX_CHUNK_BYTES) {
                bytes.copyOfRange(0, MAX_CHUNK_BYTES)
            } else {
                bytes
            }
        val validTotal = totalLength?.takeIf { it > 0L }
        val fresh =
            Entry(
                key = key,
                bytes = cappedBytes,
                totalLength = validTotal,
                capturedAt = timeSource.markNow(),
                ttl = ttl,
            )
        entries.update { current ->
            val filtered = current.filter { !it.isExpired() && it.key != key }
            (filtered + fresh).takeLast(MAX_ENTRIES)
        }
    }

    fun get(url: String): Entry? {
        val key = normalizeUrlKey(url)
        if (key.isEmpty()) return null
        val snapshot = entries.value
        val match = snapshot.lastOrNull { it.key == key } ?: return null
        if (match.isExpired()) {
            remove(url)
            return null
        }
        return match
    }

    fun remove(url: String) {
        val key = normalizeUrlKey(url)
        if (key.isEmpty()) return
        entries.update { current -> current.filter { it.key != key && !it.isExpired() } }
        runCatching { onEvict?.invoke(key) }
    }

    fun clear() {
        val evicted = entries.value
        entries.value = emptyList()
        val hook = onEvict ?: return
        evicted.forEach { entry -> runCatching { hook(entry.key) } }
    }

    fun totalBufferedBytes(): Int = entries.value.filter { !it.isExpired() }.sumOf { it.bytes.size }
}
