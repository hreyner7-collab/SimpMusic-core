package com.maxrave.spotify.auth

actual fun generateTotp(
    secret: String,
    timestamp: Long,
): String = SpotifyTotp.computeRfc6238Totp(secret, timestamp)
