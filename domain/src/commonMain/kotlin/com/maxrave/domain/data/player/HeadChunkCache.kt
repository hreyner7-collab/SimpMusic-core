package com.maxrave.domain.data.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Strictly bounded in-memory LRU cache holding the verified initial byte chunk (`0..N`, up to
 * 128 KiB) captured during stream verification so the media player can decode and start audio
 * output in 0 ms from RAM instead of opening a second connection to re-download byte `0`.
 *
 * Memory budget: capped at [MAX_ENTRIES] (24) × [MAX_CHUNK_BYTES] (128 KiB) = 3.0 MB worst-case.
 * Sized to absorb parallel multi-client stream races (up to 6 probes per song) plus next-track
 * prewarming without evicting the currently playing track's head chunk.
 */
object HeadChunkCache {
    const val MAX_ENTRIES: Int = 24
    const val MAX_CHUNK_BYTES: Int = 131_072
    val DEFAULT_TTL: Duration = 180.seconds
    internal const val URL_EXPIRE_SAFETY_MARGIN_SECONDS: Long = 30L

    private val expireParamRegex = Regex("""[?&]expire=(\d+)""", RegexOption.IGNORE_CASE)

    @OptIn(kotlin.time.ExperimentalTime::class)
    internal var wallClockEpochMs: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() }

    internal fun isUrlExpiredByQueryParam(
        url: String,
        nowEpochSeconds: Long = wallClockEpochMs() / 1000L,
        safetyMarginSeconds: Long = URL_EXPIRE_SAFETY_MARGIN_SECONDS,
    ): Boolean {
        val expireEpoch =
            expireParamRegex.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: return false
        return expireEpoch <= nowEpochSeconds + safetyMarginSeconds
    }

    data class Entry(
        val key: String,
        val bytes: ByteArray,
        val totalLength: Long?,
        val capturedAt: TimeMark,
        val ttl: Duration,
        val capturedAtEpochMs: Long = wallClockEpochMs(),
    ) {
        fun isExpired(): Boolean {
            if (capturedAt.elapsedNow() >= ttl) return true
            val nowMs = wallClockEpochMs()
            // Guard against Android Doze / deep sleep freezing CLOCK_MONOTONIC overnight:
            // if wall-clock moved forward past TTL, never serve yesterday's head chunk.
            if (nowMs > capturedAtEpochMs && (nowMs - capturedAtEpochMs) >= ttl.inWholeMilliseconds) {
                return true
            }
            return isUrlExpiredByQueryParam(key, nowEpochSeconds = nowMs / 1000L)
        }
    }

    @kotlin.concurrent.Volatile
    var onEvict: ((String) -> Unit)? = null

    private val entries = MutableStateFlow<List<Entry>>(emptyList())

    private val dynamicParamRegex = Regex("([?&])(?:cpn|range)=[^&]*(&?)", RegexOption.IGNORE_CASE)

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

    internal fun sanitizeTotalLength(
        headSize: Int,
        totalLength: Long?,
    ): Long? {
        if (totalLength == null || totalLength <= 0L) return null
        if (totalLength < headSize.toLong()) return null
        // Guard against a broken 206 Content-Length that recorded the 128 KiB head cap as EOF.
        if (headSize >= MAX_CHUNK_BYTES && totalLength <= headSize.toLong()) return null
        return totalLength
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
        if (isUrlExpiredByQueryParam(key)) return
        val cappedBytes =
            if (bytes.size > MAX_CHUNK_BYTES) {
                bytes.copyOfRange(0, MAX_CHUNK_BYTES)
            } else {
                bytes
            }
        val validTotal = sanitizeTotalLength(cappedBytes.size, totalLength)
        val fresh =
            Entry(
                key = key,
                bytes = cappedBytes,
                totalLength = validTotal,
                capturedAt = timeSource.markNow(),
                ttl = ttl,
            )
        var evictedKeys: List<String> = emptyList()
        entries.update { current ->
            val expiredKeys = current.filter { it.isExpired() && it.key != key }.map { it.key }
            val live = current.filter { !it.isExpired() && it.key != key }
            val combined = live + fresh
            val overflowCount = (combined.size - MAX_ENTRIES).coerceAtLeast(0)
            val overflowKeys =
                if (overflowCount > 0) {
                    combined.take(overflowCount).map { it.key }
                } else {
                    emptyList()
                }
            evictedKeys = expiredKeys + overflowKeys
            if (overflowCount > 0) combined.drop(overflowCount) else combined
        }
        val hook = onEvict
        if (hook != null && evictedKeys.isNotEmpty()) {
            evictedKeys.forEach { evictedKey -> runCatching { hook(evictedKey) } }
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
        // True LRU: promote accessed entry to most-recently-used end when not already at tail.
        if (snapshot.lastOrNull()?.key != key) {
            entries.update { current ->
                val idx = current.indexOfLast { it.key == key }
                if (idx >= 0 && idx < current.lastIndex) {
                    val item = current[idx]
                    current.filterIndexed { i, _ -> i != idx } + item
                } else {
                    current
                }
            }
        }
        return match
    }

    fun remove(url: String) {
        val key = normalizeUrlKey(url)
        if (key.isEmpty()) return
        var expiredKeys: List<String> = emptyList()
        entries.update { current ->
            expiredKeys = current.filter { it.key != key && it.isExpired() }.map { it.key }
            current.filter { it.key != key && !it.isExpired() }
        }
        val hook = onEvict ?: return
        runCatching { hook(key) }
        expiredKeys.forEach { expiredKey -> runCatching { hook(expiredKey) } }
    }

    fun clear() {
        val evicted = entries.value
        entries.value = emptyList()
        val hook = onEvict ?: return
        evicted.forEach { entry -> runCatching { hook(entry.key) } }
    }

    fun totalBufferedBytes(): Int = entries.value.filter { !it.isExpired() }.sumOf { it.bytes.size }
}
