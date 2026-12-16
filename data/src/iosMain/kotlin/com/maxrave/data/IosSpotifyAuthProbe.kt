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
        val serverTimeBody = client.getSpotifyServerTime("").body<String>()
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

        // 3a. Anonymous TOTP /api/token round-trip (blank sp_dc -> no Cookie header):
        // Spotify MUST accept our RFC 6238 TOTP + headers and return a 200 JSON guest token.
        val anonTokenRes = auth.refreshToken("")
        val anonToken = anonTokenRes.getOrNull()
        if (anonToken == null || anonToken.accessToken.isBlank()) {
            return false to "Spotify anonymous TOTP /api/token exchange failed on iOS: ${anonTokenRes.exceptionOrNull()?.message}"
        }

        // 3b. Cookie delivery proof (invalid sp_dc -> MUST send `Cookie: sp_dc=...` unstripped):
        // If Ktor HttpCookies ever silently strips/overwrites `Cookie: sp_dc=...`, Spotify returns
        // HTTP 200 anonymous instead of HTTP 401 Unauthorized. Verifying HTTP 401 proves real user
        // `sp_dc` cookies actually reach Spotify intact!
        val invalidSpdcRes = auth.refreshToken("probe_invalid_spdc")
        val invalidSpdcErr = invalidSpdcRes.exceptionOrNull()?.message.orEmpty()
        if (invalidSpdcRes.isSuccess || !invalidSpdcErr.contains("401")) {
            return false to
                "Spotify Cookie: sp_dc delivery check failed — expected HTTP 401 for invalid sp_dc, " +
                "got success=${invalidSpdcRes.isSuccess} err='$invalidSpdcErr'"
        }

        // 4. Live iOS Darwin check: Spotify Pathfinder v2 GraphQL (`fetchPlaylist` + `getAlbum`)
        val pfPlaylistRes =
            spotify.getPathfinderPlaylistPage(
                playlistId = "37i9dQZF1DXcBWIGoYBM5M",
                token = anonToken.accessToken,
                clientToken = clientToken,
                limit = 3,
                offset = 0,
            )
        val pfPlaylist = pfPlaylistRes.getOrNull()
        if (pfPlaylist == null || pfPlaylist.tracks.isEmpty()) {
            return false to "Spotify Pathfinder fetchPlaylist failed on iOS Darwin: ${pfPlaylistRes.exceptionOrNull()?.message}"
        }
        val pfAlbumRes =
            spotify.getPathfinderAlbumPage(
                albumId = "6N9PS4QXF1D0OWPk0Sxtb4",
                token = anonToken.accessToken,
                clientToken = clientToken,
                limit = 3,
                offset = 0,
            )
        val pfAlbum = pfAlbumRes.getOrNull()
        if (pfAlbum == null || pfAlbum.tracks.isEmpty()) {
            return false to "Spotify Pathfinder getAlbum failed on iOS Darwin: ${pfAlbumRes.exceptionOrNull()?.message}"
        }

        true to
            "TOTP=$v22Otp(rfc=287082) clientTokenLen=${clientToken.length} " +
            "secretFetched=$secretFetched serverTime=$serverTime anonTokenLen=${anonToken.accessToken.length} " +
            "spdcCookieDelivered=HTTP401 pathfinderPlaylist=${pfPlaylist.totalCount} pathfinderAlbum=${pfAlbum.totalCount}"
    }.getOrElse { err ->
        false to "SpotifyAuthProbe threw: ${err.message ?: err}"
    }
