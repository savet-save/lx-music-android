package cn.toside.music.nativeapp.update

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class UpdateTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val url = "https://example.test/update.apk"
    private val apk = ByteArray(32) { it.toByte() }
    private val etag = "\"asset-one\""
    private val firstChunk = 12

    @Test fun resumesSavedBytesWithAnIfRangeRequest() = runBlocking {
        val initial = PartialUpdate(temp.newFolder())
        interrupted(initial, etag)

        val restored = PartialUpdate(initial.directory)
        assertEquals(UpdateResume(12, 32, etag), restored.resume(32))
        val attempts = mutableListOf<Pair<Long, Long>>()
        val transfer = transfer { request ->
            assertResumeRequest(request)
            response(request, 206, apk.copyOfRange(firstChunk, apk.size), etag = etag, range = "bytes 12-31/32")
        }
        transfer.download(restored, url, 32) { current, total -> attempts.add(current to total) }

        assertEquals(12L to 32L, attempts.first())
        assertArrayEquals(apk, restored.file.readBytes())
    }

    @Test fun fullResponseReplacesAnOldRepresentation() = runBlocking {
        val part = PartialUpdate(temp.newFolder())
        interrupted(part, etag)
        val updated = ByteArray(apk.size) { 99 }
        transfer { request ->
            assertResumeRequest(request)
            response(request, 200, updated, etag = "\"asset-two\"")
        }.download(part, url, 32) { _, _ -> }
        assertArrayEquals(updated, part.file.readBytes())
    }

    @Test fun retriesFromZeroWhenThePartialResponseCannotBeVerified() = runBlocking {
        for ((code, range, tag) in listOf(
            Triple(206, "bytes 11-31/32", etag),
            Triple(206, "bytes 12-31/32", "\"different\""),
            Triple(206, "bytes 12-31/32", null),
            Triple(416, "bytes */32", etag),
        )) {
            val part = PartialUpdate(temp.newFolder())
            interrupted(part, etag)
            var requests = 0
            transfer { request ->
                if (++requests == 1) {
                    assertResumeRequest(request)
                    response(request, code, apk.copyOfRange(firstChunk, apk.size), etag = tag, range = range)
                } else {
                    assertNull(request.header("Range"))
                    assertNull(request.header("If-Range"))
                    response(request, 200, apk)
                }
            }.download(part, url, 32) { _, _ -> }
            assertEquals(2, requests)
            assertArrayEquals(apk, part.file.readBytes())
        }
    }

    @Test fun doesNotResumeWithoutAStrongValidator() = runBlocking {
        val part = PartialUpdate(temp.newFolder())
        interrupted(part, "W/$etag")
        assertNull(part.resume(32))
        transfer { request ->
            assertNull(request.header("Range"))
            response(request, 200, apk)
        }.download(part, url, 32) { _, _ -> }
        assertArrayEquals(apk, part.file.readBytes())
    }

    @Test fun temporaryHttpErrorKeepsTheExistingPartialFile() = runBlocking {
        val part = PartialUpdate(temp.newFolder())
        interrupted(part, etag)
        val transfer = transfer { request ->
            assertResumeRequest(request)
            response(request, 503, ByteArray(0))
        }
        val error = runCatching { transfer.download(part, url, 32) { _, _ -> } }.exceptionOrNull() as UpdateHttpFailure
        assertEquals(503, error.code)
        assertEquals(UpdateResume(12, 32, etag), part.resume(32))
    }

    private suspend fun interrupted(part: PartialUpdate, validator: String) {
        val first = transfer { request ->
            assertNull(request.header("Range"))
            response(request, 200, apk.copyOf(firstChunk), length = apk.size.toLong(), etag = validator)
        }
        val error = runCatching { first.download(part, url, 32) { _, _ -> } }.exceptionOrNull()
        assertEquals("Incomplete download", (error as IOException).message)
    }

    private fun assertResumeRequest(request: Request) {
        assertEquals("bytes=12-", request.header("Range"))
        assertEquals(etag, request.header("If-Range"))
        assertEquals("identity", request.header("Accept-Encoding"))
    }

    private fun transfer(respond: (Request) -> Response): UpdateTransfer =
        UpdateTransfer(OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build())

    private fun response(request: Request, code: Int, payload: ByteArray, length: Long = payload.size.toLong(),
                         etag: String? = null, range: String? = null): Response {
        val body = object : ResponseBody() {
            private val buffer = Buffer().write(payload)
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = length
            override fun source() = buffer
        }
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test response")
            .body(body).apply {
                etag?.let { header("ETag", it) }
                range?.let { header("Content-Range", it) }
            }.build()
    }
}
