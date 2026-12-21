package com.maxrave.ktorext

import io.ktor.client.HttpClientConfig

/**
 * Configures the underlying Ktor HTTP engine for minimum playback startup latency:
 * shared HTTP/2 + TLS 1.3 connection pool, higher per-host concurrency, and in-memory DNS caching.
 */
expect fun HttpClientConfig<*>.configureFastEngine()
