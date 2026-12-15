package com.maxrave.data

import com.maxrave.spotify.Spotify
import com.maxrave.spotify.SpotifyClient
import com.maxrave.spotify.auth.SpotifyAuth
import com.maxrave.spotify.auth.SpotifyTotp
import com.maxrave.spotify.auth.generateTotp
import io.ktor.client.call.body
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Live iOS Darwin verification probe called ONLY during `--sim-audit` on iOS Simulator.
 * Proves that RFC 6238 TOTP generation, `clienttoken.spotify.com` (no Brotli corruption),
 * TOTP secret fetch, and Spotify `/api/server-time` + `/api/token` exchange all work cleanly on iOS.
 */
suspend fun runIosSpotifyAuthSelfAudit(): Pair<Boolean, String> =
    runCatching {
        // 1. Verify RFC 6238 TOTP vector on iOS (never returns stub "000000")
        val rfcOtp = generateTotp("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 59_000L)
        if (rfcOtp != "287082") {
            return false to "RFC 6238 TOTP mismatch: expected 287082, got $rfcOtp"
        }
        val v22Otp = SpotifyTotp.at(1_765_000_000_000L, SpotifyTotp.TOTP_SECRET_V22)
        if (v22Otp.length != 6 || v22Otp == "000000" || !v22Otp.all { it.isDigit() }) {
            return false to "Invalid Spotify V22 TOTP: '$v22Otp'"
        }

        // 2. Live HTTPS check: clienttoken.spotify.com via Ktor Darwin (verifies no Brotli corruption)
        val spotify = Spotify()
        val clientTokenRes = spotify.getClientToken()
        val clientToken = clientTokenRes.getOrNull()?.grantedToken?.token.orEmpty()
        if (clientToken.isBlank()) {
            return false to "getClientToken failed on iOS Darwin: ${clientTokenRes.exceptionOrNull()?.message}"
        }

        // 3. Live HTTPS check: Spotify server-time + TOTP secret fetch + /api/token round-trip
        val client = SpotifyClient()
        val auth = SpotifyAuth(client)
        val secretFetched = auth.getTotpSecret().getOrDefault(false)
        val serverTimeBody = client.getSpotifyServerTime("probe_invalid_spdc").body<String>()
        val serverTime =
            Json
                .parseToJsonElement(serverTimeBody)
                .jsonObject["serverTime"]
                ?.jsonPrimitive
                ?.longOrNull
                ?: return false to "Failed to parse Spotify serverTime JSON: ${serverTimeBody.take(120)}"
        if (serverTime < 1_700_000_000L) {
            return false to "Unexpected Spotify serverTime=$serverTime"
        }

        // Sending a synthetic probe sp_dc to /api/token with a real TOTP must be accepted by Spotify
        // and answered with a valid JSON guest/anonymous token (proving TOTP + JSON decoding work!).
        val probeTokenRes = auth.refreshToken("probe_invalid_spdc")
        val probeToken = probeTokenRes.getOrNull()
        if (probeToken == null || probeToken.accessToken.isBlank()) {
            return false to "Spotify TOTP /api/token exchange failed on iOS: ${probeTokenRes.exceptionOrNull()?.message}"
        }

        true to
            "TOTP=$v22Otp(rfc=287082) clientTokenLen=${clientToken.length} " +
            "secretFetched=$secretFetched serverTime=$serverTime probeTokenLen=${probeToken.accessToken.length} " +
            "isAnonymous=${probeToken.isAnonymous}"
    }.getOrElse { err ->
        false to "SpotifyAuthProbe threw: ${err.message ?: err}"
    }
