package com.brahmadeo.supertonic.tts.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream

internal object PackDownloads {
    // Both packs and the optional teacher can write into these directories.
    // A replacement must wait for the cancelled writer to close its files.
    private val lock = Mutex()
    private val temporary = Regex("""^.+\.part[0-9]*$""")

    suspend fun run(vararg dirs: File, action: suspend () -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            currentCoroutineContext().ensureActive()
            for (dir in dirs) {
                dir.listFiles()?.forEach { file ->
                    if (temporary.matches(file.name) && file.isFile) file.delete()
                }
            }
            action()
        }
    }

    suspend fun copy(input: InputStream, output: OutputStream, report: (Long) -> Unit): Long {
        val context = currentCoroutineContext()
        var received = 0L
        var reported = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            context.ensureActive()
            val n = input.read(buffer)
            context.ensureActive()
            if (n < 0) return received
            output.write(buffer, 0, n)
            received += n
            if (received - reported >= 512_000) {
                reported = received
                report(received)
            }
        }
    }
}
