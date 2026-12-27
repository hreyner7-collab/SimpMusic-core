package com.maxrave.kotlinytmusicscraper

actual object RustYouTubeRacer {
    actual val isAvailable: Boolean = false

    actual fun warmUpVisitor(): Boolean = false

    actual fun racePlayer(
        videoId: String,
        gl: String,
        hl: String,
        timeoutMs: Long,
    ): RustRaceResult? = null

    actual fun getHeadChunk(url: String): Pair<ByteArray, Long?>? = null
}
