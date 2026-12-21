package com.maxrave.ktorext

import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttpConfig
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Process-wide warm HTTP/2 + TLS 1.3 connection pool and in-memory DNS cache shared across
 * `Ytmusic` API/probe clients and Desktop's `HeadChunkLoopbackProxy`, so the exact
 * `rr*---sn-*.googlevideo.com` socket warmed during stream verification is immediately reused
 * for playback at 0 ms DNS/TCP/TLS overhead.
 */
object FastOkHttpPool {
    private const val DNS_TTL_MS = 5L * 60L * 1000L

    private data class DnsEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long,
    )

    private val dnsCache = ConcurrentHashMap<String, DnsEntry>()

    val sharedDns: Dns =
        object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val now = System.currentTimeMillis()
                val cached = dnsCache[hostname]
                if (cached != null && cached.expiresAtMs > now && cached.addresses.isNotEmpty()) {
                    return cached.addresses
                }
                val resolved = Dns.SYSTEM.lookup(hostname)
                if (resolved.isNotEmpty()) {
                    if (dnsCache.size > 256) dnsCache.clear()
                    dnsCache[hostname] = DnsEntry(resolved, now + DNS_TTL_MS)
                }
                return resolved
            }
        }

    val sharedConnectionPool: ConnectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    val sharedDispatcher: Dispatcher =
        Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }

    val sharedStreamClient: OkHttpClient by lazy {
        applyFastConfig(
            OkHttpClient
                .Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true),
        ).build()
    }

    fun applyFastConfig(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        builder
            .connectionPool(sharedConnectionPool)
            .dispatcher(sharedDispatcher)
            .dns(sharedDns)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
}

actual fun HttpClientConfig<*>.configureFastEngine() {
    engine {
        if (this is OkHttpConfig) {
            config {
                FastOkHttpPool.applyFastConfig(this)
            }
        }
    }
}
