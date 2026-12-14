package com.maxrave.ktorext.encoding

import io.ktor.client.plugins.compression.ContentEncodingConfig
import io.ktor.util.ContentEncoder

expect fun createBrotliEncoder(): ContentEncoder

expect fun ContentEncodingConfig.brotli(quality: Float? = null)