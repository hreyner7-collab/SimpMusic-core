package com.maxrave.common

actual val preferMp4AudioContainer: Boolean = false

actual fun handleInterruptedIfJvm(t: Throwable): Boolean {
    if (t is InterruptedException) {
        Thread.currentThread().interrupt()
        return true
    }
    return false
}
