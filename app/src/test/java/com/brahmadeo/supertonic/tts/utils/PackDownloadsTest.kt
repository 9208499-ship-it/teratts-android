package com.brahmadeo.supertonic.tts.utils

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class PackDownloadsTest {
    @Test fun cancellationStopsFurtherReads() = runBlocking {
        val output = ByteArrayOutputStream()
        val input = ByteArray(2 * 1024 * 1024).inputStream()
        val job = launch {
            PackDownloads.run {
                PackDownloads.copy(input, output) { cancel() }
                fail("Cancelled download completed")
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(512 * 1024, output.size())
        assertEquals(1536 * 1024, input.available())
    }

    @Test fun nextPackWaitsForPreviousCleanup() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = launch {
            PackDownloads.run {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    closing.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
            }
        }
        started.await()
        first.cancel()
        closing.await()
        val second = async {
            PackDownloads.run { assertTrue(release.isCompleted) }
        }
        yield()
        release.complete(Unit)
        second.await()
    }

    @Test fun onlyAbandonedPartsAreRemovedBeforeDownload() = runBlocking {
        val deleted = mutableListOf<String>()
        fun entry(name: String, regular: Boolean = true) = object : File(name) {
            override fun isFile() = regular
            override fun delete() = deleted.add(name)
        }
        val dir = object : File("onnx") {
            override fun listFiles() = arrayOf<File>(
                entry("voice.onnx.part123"), entry("other.onnx.part"), entry("voice.onnx"),
                entry("voice.partial"), entry("settings.json"), entry("folder.part3", false)
            )
        }
        PackDownloads.run(dir) {
            assertEquals(listOf("voice.onnx.part123", "other.onnx.part"), deleted)
        }
    }
}
