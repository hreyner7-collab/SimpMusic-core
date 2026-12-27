package com.simpmusic.nativeaudio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class RustAudioBridgeTest {
    @Test
    fun nativeRustDllLoadsAndServesHeadChunkOverLoopback() {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if (!os.contains("win")) return

        assertTrue("Expected compiled simpmusic_audio.dll to load via JNI", RustAudioBridge.isAvailable)
        val port = RustAudioBridge.startProxy()
        assertTrue("Expected valid loopback port, got $port", port in 1..65535)

        val testUrl = "https://example.invalid/simpmusic-rust-jni-test.m4a"
        val headPayload = ByteArray(16 * 1024) { (it % 251).toByte() }
        RustAudioBridge.putHead(testUrl, headPayload, headPayload.size.toLong(), "audio/mp4")

        val roundTrip = RustAudioBridge.getHead(testUrl)
        assertNotNull(roundTrip)
        assertArrayEquals(headPayload, roundTrip!!.first)
        assertEquals(headPayload.size.toLong(), roundTrip.second)

        val wrapped = RustAudioBridge.wrapUrl(testUrl, "SimpMusic-JniTest/1.0")
        assertNotNull(wrapped)
        assertTrue(wrapped!!.startsWith("http://127.0.0.1:$port/"))

        val conn = URL(wrapped).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 3_000
        conn.readTimeout = 3_000
        try {
            assertEquals(200, conn.responseCode)
            val body = conn.inputStream.readBytes()
            assertArrayEquals(headPayload, body)
        } finally {
            conn.disconnect()
            RustAudioBridge.removeHead(testUrl)
        }
    }
}
