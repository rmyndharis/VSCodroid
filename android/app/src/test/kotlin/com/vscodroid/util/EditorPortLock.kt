package com.vscodroid.util

import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/**
 * Has one class at a time use the ports [PortFinder] looks through. They are the machine's, and the test JVMs of a run
 * share them: a case that counts on one being free failed where another JVM had it.
 */
class EditorPortLock : BeforeAllCallback {

    override fun beforeAll(context: ExtensionContext) {
        // Once for a class and those nested in it, which see its store, and closed with it.
        context.getStore(ExtensionContext.Namespace.create(EditorPortLock::class.java)).computeIfAbsent("lock") {
            val file = File(System.getProperty("java.io.tmpdir"), "vscodroid-editor-ports.lock")
            FileChannel.open(file.toPath(), CREATE, WRITE).apply { lock() }
        }
    }
}
