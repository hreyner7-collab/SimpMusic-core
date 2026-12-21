package com.maxrave.ktorext

import io.ktor.client.HttpClientConfig

actual fun HttpClientConfig<*>.configureFastEngine() {
    // Darwin URLSession already manages HTTP/2 connection pooling and system DNS caching natively.
}
