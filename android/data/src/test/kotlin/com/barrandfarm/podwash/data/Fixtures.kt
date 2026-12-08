package com.barrandfarm.podwash.data

import java.io.File

/** Reads the iOS test fixtures in place (`PodWash/PodWashTests/Fixtures`). */
object Fixtures {
    private val root: File by lazy {
        val path = System.getProperty("podwash.fixtures")
            ?: error("podwash.fixtures system property is not set")
        File(path)
    }

    fun file(relative: String): File = File(root, relative).also {
        check(it.isFile) { "Missing fixture ${it.absolutePath}" }
    }

    fun bytes(relative: String): ByteArray = file(relative).readBytes()

    fun text(relative: String): String = file(relative).readText()
}
