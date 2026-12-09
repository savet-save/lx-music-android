package cn.toside.music.nativeapp.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.coroutineContext

internal data class UpdateResume(val offset: Long, val total: Long, val etag: String)

/** Partial bytes and their HTTP validator live together in a private directory for this download. */
internal class PartialUpdate(val directory: File, private val maxBytes: Long = NativeUpdates.MAX_BYTES) {
    val file = File(directory, "download.part")
    private val validator = File(directory, "validator")

    fun resume(expectedSize: Long): UpdateResume? = runCatching {
        val offset = file.length()
        if (offset <= 0 || !validator.isFile) return null
        validator.bufferedReader().use { reader ->
            val total = reader.readLine()?.toLongOrNull() ?: return null
            val etag = reader.readLine()?.takeIf { it.matches(STRONG_ETAG) } ?: return null
            if (offset < total && total <= maxBytes && (expectedSize == 0L || total == expectedSize)) {
                UpdateResume(offset, total, etag)
            } else null
        }
    }.getOrNull()

    fun remember(etag: String?, total: Long) {
        if (total > 0 && etag != null && etag.matches(STRONG_ETAG)) validator.writeText("$total\n$etag\n")
    }

    fun discard() {
        // Remove the validator first so an interrupted reset can never give old bytes a new identity.
        check(!validator.exists() || validator.delete())
        check(!file.exists() || file.delete())
    }

    private companion object {
        val STRONG_ETAG = Regex("\"[!#-~]*\"")
    }
}

internal class UpdateHttpFailure(val code: Int) : IOException()

internal class UpdateTransfer(
    private val client: Call.Factory,
    private val maxBytes: Long = NativeUpdates.MAX_BYTES,
    private val headers: Map<String, String> = emptyMap(),
) {
    private var activeCall: Call? = null
    private var cancelled = false

    @Synchronized fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    @Synchronized private fun newCall(request: Request): Call {
        if (cancelled) throw CancellationException()
        return client.newCall(request).also { activeCall = it }
    }

    suspend fun download(part: PartialUpdate, url: String, expectedSize: Long, progress: suspend (Long, Long) -> Unit) {
        try {
            transfer(part, url, expectedSize, progress)
        } catch (e: Exception) {
            if (part.resume(expectedSize) == null) runCatching { part.discard() }
            throw e
        }
    }

    private suspend fun transfer(part: PartialUpdate, url: String, expectedSize: Long, progress: suspend (Long, Long) -> Unit) {
        val resume = part.resume(expectedSize)
        val full = Request.Builder().url(url).apply { headers.forEach { (name, value) -> header(name, value) } }
            .header("Accept-Encoding", "identity").build()
        if (resume != null) {
            progress(resume.offset, resume.total)
            val range = full.newBuilder().header("Range", "bytes=${resume.offset}-").header("If-Range", resume.etag).build()
            newCall(range).execute().use { response ->
                when (response.code) {
                    200 -> return receiveFull(response, part, expectedSize, progress)
                    206 -> if (matchesRange(response, resume)) {
                        return receive(response, part, resume.offset, resume.total, progress)
                    }
                    412, 416 -> Unit
                    else -> throw UpdateHttpFailure(response.code)
                }
            }
        }
        part.discard()
        progress(0, expectedSize)
        newCall(full).execute().use { response ->
            if (response.code != 200) throw UpdateHttpFailure(response.code)
            receiveFull(response, part, expectedSize, progress)
        }
    }

    private suspend fun receiveFull(response: Response, part: PartialUpdate, expectedSize: Long, progress: suspend (Long, Long) -> Unit) {
        val length = response.body?.contentLength() ?: throw IOException("Missing update body")
        val total = if (expectedSize > 0) expectedSize else length
        if (total > maxBytes || (length >= 0 && length != total)) throw IOException("Invalid download size")
        part.discard()
        // Commit the validator before writing any bytes of this representation.
        part.remember(response.header("ETag"), total)
        receive(response, part, 0, total, progress)
    }

    private suspend fun receive(response: Response, part: PartialUpdate, offset: Long, total: Long, progress: suspend (Long, Long) -> Unit) {
        val body = response.body ?: throw IOException("Missing update body")
        if (!response.hasIdentityEncoding()) throw IOException("Encoded download body")
        val limit = if (total >= 0) total else maxBytes
        var current = offset
        FileOutputStream(part.file, offset > 0).use { output ->
            val input = body.byteStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                progress(current, total)
                val count = input.read(buffer)
                if (count < 0) {
                    break
                }
                current += count
                if (current > limit) {
                    throw IOException("Download exceeds expected size")
                }
                output.write(buffer, 0, count)
            }
        }
        if (current == 0L || (total >= 0 && current != total)) throw IOException("Incomplete download")
    }

    private fun matchesRange(response: Response, resume: UpdateResume): Boolean {
        if (response.header("ETag") != resume.etag || !response.hasIdentityEncoding()) return false
        val range = response.header("Content-Range")?.let(CONTENT_RANGE::matchEntire) ?: return false
        if (range.groupValues[1].toLongOrNull() != resume.offset ||
            range.groupValues[2].toLongOrNull() != resume.total - 1 ||
            range.groupValues[3].toLongOrNull() != resume.total) return false
        val length = response.body?.contentLength() ?: return false
        return length < 0 || length == resume.total - resume.offset
    }

    private fun Response.hasIdentityEncoding(): Boolean = header("Content-Encoding")?.equals("identity", ignoreCase = true) != false

    private companion object {
        val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)
    }
}
