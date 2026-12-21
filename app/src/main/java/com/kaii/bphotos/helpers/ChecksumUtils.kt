package com.kaii.bphotos.helpers

import android.os.CancellationSignal
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "CHECKSUM_UTILS"

@OptIn(ExperimentalStdlibApi::class)
fun calculateSha1Checksum(file: File): String {
    if (!file.exists() || !file.isFile) {
        Log.d(TAG, "Checksum for ${file.absolutePath} failed, file does not exist!")
        return ""
    }

    return try {
        val digest = MessageDigest.getInstance("SHA-1")

        val buffer = ByteArray(1024 * 16)
        var bytesRead: Int

        file.inputStream().buffered().use { fis ->
            while (fis.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }

        digest.digest().toHexString()
    } catch (e: Exception) {
        Log.d(TAG, "Error reading ${file.absolutePath}: ${e.message}")
        ""
    }
}

suspend fun calculateSha1Checksum(
    files: List<File>,
    cancellationSignal: CancellationSignal
): Map<String, String> = coroutineScope {
    if (files.isEmpty() || cancellationSignal.isCanceled) return@coroutineScope emptyMap()

    val results = ConcurrentHashMap<String, String>()
    val jobs = mutableListOf<Job>()

    val cancelListener = CancellationSignal.OnCancelListener {
        jobs.forEach { job ->
            if (job.isActive) job.cancel()
        }
    }
    cancellationSignal.setOnCancelListener(cancelListener)

    try {
        files.chunked(32).forEach { chunk ->
            if (cancellationSignal.isCanceled) return@coroutineScope emptyMap()

            val chunkJobs = chunk.map { file ->
                launch(Dispatchers.IO) {
                    ensureActive()
                    try {
                        val checksum = calculateSha1Checksum(file)
                        if (!cancellationSignal.isCanceled && checksum.isNotEmpty()) {
                            results[file.absolutePath] = checksum
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.d(TAG, "Error calculating checksum for ${file.absolutePath}: ${e.message}")
                    }
                }
            }
            jobs.addAll(chunkJobs)
            chunkJobs.joinAll()
        }
    } finally {
        if (cancellationSignal.isCanceled) results.clear()
    }

    if (cancellationSignal.isCanceled) emptyMap() else results
}