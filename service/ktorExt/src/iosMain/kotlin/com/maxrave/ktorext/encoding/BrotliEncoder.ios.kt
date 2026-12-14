package com.maxrave.ktorext.encoding

import io.ktor.client.plugins.compression.ContentEncodingConfig
import io.ktor.util.ContentEncoder
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import kotlin.coroutines.CoroutineContext

object BrotliEncoder : ContentEncoder {
    override val name: String
        get() = "br"

    override fun encode(
        source: ByteReadChannel,
        coroutineContext: CoroutineContext,
    ): ByteReadChannel = source

    override fun encode(
        source: ByteWriteChannel,
        coroutineContext: CoroutineContext,
    ): ByteWriteChannel = source

    override fun decode(
        source: ByteReadChannel,
        coroutineContext: CoroutineContext,
    ): ByteReadChannel = source
}

actual fun createBrotliEncoder(): ContentEncoder = BrotliEncoder

/**
 * Intentionally no-op on iOS: Ktor's ContentEncoding plugin overrides NSURLSession's
 * Accept-Encoding header and disables native decompression when `br` is registered, so without a
 * native Brotli decoder advertising `br` would return raw compressed bytes to JSON parsers.
 * Omitting `br` here lets YouTube/Spotify/Lyrics negotiate `gzip` / `deflate` cleanly on iOS.
 */
actual fun ContentEncodingConfig.brotli(quality: Float?) = Unit
