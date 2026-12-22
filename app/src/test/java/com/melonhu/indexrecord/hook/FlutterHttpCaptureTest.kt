package com.melonhu.indexrecord.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream
import java.util.zip.DeflaterOutputStream

class FlutterHttpCaptureTest {

    private data class Captured(val url: String, val status: Int, val contentType: String?, val body: ByteArray)

    private val captured = mutableListOf<Captured>()
    private val logs = mutableListOf<String>()
    private val capture = FlutterHttpCapture(
        { url -> PiliPlusHook.isTargetUrl(url) },
        { url, status, contentType, body -> captured.add(Captured(url, status, contentType, body)) },
        { message -> logs.add(message) }
    )

    private fun outbound(id: Long, text: String) = capture.onData(id, true, text.toByteArray(Charsets.ISO_8859_1), 0, text.length)
    private fun inbound(id: Long, bytes: ByteArray) = capture.onData(id, false, bytes, 0, bytes.size)
    private fun inbound(id: Long, text: String) = inbound(id, text.toByteArray(Charsets.ISO_8859_1))

    @Test
    fun pairsSplitRequestAndResponseAcrossChunks() {
        val request = "GET /x/web-interface/view?aid=42 HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n"
        outbound(1, request.substring(0, 10))
        outbound(1, request.substring(10))
        val body = """{"code":0,"data":{"aid":42}}"""
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.length}\r\n\r\n"
        val response = (head + body).toByteArray(Charsets.ISO_8859_1)
        inbound(1, response.copyOfRange(0, 7))
        inbound(1, response.copyOfRange(7, response.size - 5))
        inbound(1, response.copyOfRange(response.size - 5, response.size))
        assertEquals(1, captured.size)
        assertEquals("https://api.bilibili.com/x/web-interface/view?aid=42", captured[0].url)
        assertEquals(200, captured[0].status)
        assertEquals("application/json; charset=utf-8", captured[0].contentType)
        assertEquals(body, String(captured[0].body, Charsets.UTF_8))
        assertTrue(logs.isEmpty())
    }

    @Test
    fun decodesGzipAndDeflateBodies() {
        val plain = """{"kind":"video","title":"压缩"}""".toByteArray(Charsets.UTF_8)
        for ((encoding, compressed) in listOf(
            "gzip" to gzip(plain),
            "deflate" to deflate(plain)
        )) {
            captured.clear()
            outbound(2, "GET /x/web-interface/wbi/view HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
            val head = "HTTP/1.1 200 OK\r\nContent-Encoding: $encoding\r\nContent-Length: ${compressed.size}\r\n\r\n"
            inbound(2, head.toByteArray(Charsets.ISO_8859_1) + compressed)
            assertEquals("$encoding capture count", 1, captured.size)
            assertArrayEquals(plain, captured[0].body)
        }
    }

    @Test
    fun decodesChunkedBodySplitAcrossWriteBoundaries() {
        outbound(3, "GET /x/v2/reply/main?oid=1&type=1 HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
        val chunks = listOf("""{"code":0,""", """"this is a test chunk","""", """"data":{}}""")
        val wire = buildString {
            append("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n")
            for (chunk in chunks) {
                append(Integer.toHexString(chunk.toByteArray(Charsets.ISO_8859_1).size))
                append("\r\n")
                append(chunk)
                append("\r\n")
            }
            append("0\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        for (byte in wire) inbound(3, byteArrayOf(byte))
        assertEquals(1, captured.size)
        assertEquals(chunks.joinToString(""), String(captured[0].body, Charsets.UTF_8))
    }

    @Test
    fun skipsBodiesForNonTargetRequestsButKeepsKeepAliveInSync() {
        outbound(4, "GET /x/player/wbi/playurl HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
        inbound(
            4,
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nskip" +
                "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nnext!"
        )
        assertTrue(captured.isEmpty())
        outbound(4, "GET /x/web-interface/view HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
        inbound(4, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}")
        assertEquals(1, captured.size)
        assertEquals("https://api.bilibili.com/x/web-interface/view", captured[0].url)
        assertEquals("{}", String(captured[0].body, Charsets.UTF_8))
    }

    @Test
    fun handlesPostBodyHeadNoContentAndInformationalResponses() {
        val requestBody = """{"oid":7}"""
        outbound(
            5,
            "POST /x/v2/reply/main HTTP/1.1\r\nHost: api.bilibili.com\r\nContent-Length: ${requestBody.length}\r\n\r\n$requestBody"
        )
        // 103 early hints followed by 204 must not consume the pending request body confusion or create a capture.
        inbound(5, "HTTP/1.1 103 Early Hints\r\nLink: </a.js>\r\n\r\nHTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n")
        assertTrue(captured.isEmpty())

        outbound(5, "HEAD /x/web-interface/view HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
        inbound(5, "HTTP/1.1 200 OK\r\nContent-Length: 123\r\n\r\n")

        outbound(5, "GET /x/web-interface/view HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
        inbound(5, "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc")
        assertEquals(1, captured.size)
        assertEquals("abc", String(captured[0].body, Charsets.UTF_8))
    }

    @Test
    fun skipsErrorStatusAndUnsupportedEncodingWithoutBreakingConnection() {
        outbound(6, "GET /x/web-interface/view HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
        inbound(6, "HTTP/1.1 412 Precondition Failed\r\nContent-Length: 4\r\n\r\nnope")
        assertTrue(captured.isEmpty())

        outbound(6, "GET /x/web-interface/view HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
        inbound(6, "HTTP/1.1 200 OK\r\nContent-Encoding: zstd\r\nContent-Length: 4\r\n\r\nabcd")
        assertTrue(captured.isEmpty())
        assertTrue(logs.any { it.contains("解压响应失败") && it.contains("zstd") })

        outbound(6, "GET /x/web-interface/view HTTP/1.1\r\nHost: api.bilibili.com\r\n\r\n")
        inbound(6, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
        assertEquals("ok", String(captured.single().body, Charsets.UTF_8))
    }

    @Test
    fun chunkStreamMarksOverflowAndKeepsFrameBoundaries() {
        val stream = FlutterHttpCapture.ChunkStream()
        val out = ByteArrayOutputStream()
        val wire = "5\r\nhello\r\n3\r\nabc\r\n0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val consumed = stream.consume(wire, 0, wire.size, out, 4)
        assertEquals(wire.size, consumed)
        assertTrue(stream.isDone())
        // 超过上限后不再写入，但整帧仍然被完整消费。
        assertEquals(0, out.size())
        val ok = ByteArrayOutputStream()
        val stream2 = FlutterHttpCapture.ChunkStream()
        assertEquals(wire.size, stream2.consume(wire, 0, wire.size, ok, 8))
        assertFalse(stream2.overflowed)
        assertEquals("helloabc", String(ok.toByteArray(), Charsets.ISO_8859_1))
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun deflate(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }
}
