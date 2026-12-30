package io.github.stopthinkingman.kirok.data.library

import java.io.File

/** A small state file, replaced as a whole. */
internal object AtomicText {
    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(file)) throw java.io.IOException("rename")
    }
}
