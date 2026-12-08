package com.barrandfarm.podwash.data

/** Wall clock in epoch milliseconds; injected so tests control time. */
fun interface Clock {
    fun now(): Long

    companion object {
        val System = Clock { java.lang.System.currentTimeMillis() }
    }
}
