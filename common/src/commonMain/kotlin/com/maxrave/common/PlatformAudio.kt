package com.maxrave.common

/**
 * True on platforms whose native media player (iOS AVPlayer) plays MP4/AAC (`audio/mp4`) and HLS
 * natively but rejects WebM (`audio/webm` / Opus-in-WebM) containers.
 *
 * Strictly `false` on Android (Media3) and Desktop JVM (mpv) so their stream selection stays
 * byte-for-byte identical.
 */
expect val preferMp4AudioContainer: Boolean

/** Restores the JVM thread interrupt flag when [t] is `InterruptedException` (no-op on iOS). */
expect fun handleInterruptedIfJvm(t: Throwable): Boolean
