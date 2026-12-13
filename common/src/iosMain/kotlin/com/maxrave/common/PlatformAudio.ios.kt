package com.maxrave.common

actual val preferMp4AudioContainer: Boolean = true

actual fun handleInterruptedIfJvm(t: Throwable): Boolean = false
