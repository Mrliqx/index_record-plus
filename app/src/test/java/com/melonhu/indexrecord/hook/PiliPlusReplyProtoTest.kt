package com.melonhu.indexrecord.hook

import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.parser.ParserRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class PiliPlusReplyProtoTest {

    private val base = "https://grpc.biliapi.net/"
    private val mainUrl = base + "bilibili.main.community.reply.v1.Reply/MainList"
    private val detailUrl = base + "bilibili.main.community.reply.v1.Reply/DetailList"
    private val host = "com.example.piliplus"

    private fun parse(url: String, envelope: JSONObject) =
        ParserRegistry.parseResult(
            RawData(url = url, hostApp = host, json = envelope.toString(), timestamp = 99L),
            url.substringBefore('?')
        )

    // ---------------------------------------------------------------- protobuf

    private fun varint(value: Long): ByteArray {
        var remaining = value
        val out = ByteArrayOutputStream()
        while (remaining and -128L != 0L) {
            out.write((remaining and 127L).toInt() or 128)
            remaining = remaining ushr 7
        }
        out.write(remaining.toInt())
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (part in parts) out.write(part)
        return out.toByteArray()
    }

    private fun tag(field: Int, wire: Int) = varint((field.toLong() shl 3) or wire.toLong())
    private fun number(field: Int, value: Long) = tag(field, 0) + varint(value)
    private fun bytes(field: Int, value: ByteArray) = tag(field, 2) + varint(value.size.toLong()) + value
    private fun str(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))
    private fun message(field: Int, vararg parts: ByteArray) = bytes(field, concat(*parts))

    private fun gzip(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(payload) }
        return out.toByteArray()
    }

    private fun frame(payload: ByteArray, compressed: Boolean = false): ByteArray {
        val data = if (compressed) gzip(payload) else payload
        val header = byteArrayOf(
            if (compressed) 1 else 0,
            (data.size ushr 24).toByte(),
            (data.size ushr 16).toByte(),
            (data.size ushr 8).toByte(),
            data.size.toByte()
        )
        return header + data
    }

    // --------------------------------------------------------------- fixtures

    private fun content(text: String, pictures: List<String> = emptyList()): ByteArray {
        val parts = mutableListOf(str(1, text))
        for (picture in pictures) parts += message(9, str(1, picture))
        return message(12, *parts.toTypedArray())
    }

    private fun member(name: String, face: String) = message(13, str(2, name), str(4, face))

    private fun memberV2(name: String, face: String) = message(15, message(1, str(2, name), str(4, face)))

    private fun reply(
        id: Long,
        oid: Long? = 9001L,
        type: Long? = 11L,
        root: Long = 0L,
        parent: Long = 0L,
        like: Long = 0L,
        count: Long = 0L,
        ctime: Long = 1700000000L,
        text: String = "评论$id",
        author: String? = "用户$id",
        avatar: String? = "https://i0.hdslb.com/face$id.jpg",
        pictures: List<String> = emptyList(),
        children: List<ByteArray> = emptyList(),
        legacyMember: Boolean = false
    ): ByteArray {
        val parts = mutableListOf(number(2, id))
        oid?.let { parts += number(3, it) }
        type?.let { parts += number(4, it) }
        if (root > 0) parts += number(6, root)
        if (parent > 0) parts += number(7, parent)
        if (like > 0) parts += number(9, like)
        if (ctime > 0) parts += number(10, ctime)
        if (count > 0) parts += number(11, count)
        parts += content(text, pictures)
        if (author != null && avatar != null) {
            if (legacyMember) parts += member(author, avatar) else parts += memberV2(author, avatar)
        }
        for (child in children) parts += bytes(1, child)
        return concat(*parts.toTypedArray())
    }

    @Test
    fun mainListDecodesRepliesPinnedRepliesAuthorAndImages() {
        val nested = reply(103, root = 101, parent = 101, text = "楼中楼", like = 2)
        val root = reply(
            101, like = 7, count = 4, text = "根评论",
            pictures = listOf("//i0.hdslb.com/a.jpg", "https://i0.hdslb.com/b.jpg"),
            children = listOf(nested)
        )
        val otherTopic = reply(102, oid = 7777, type = 11, text = "其它话题")
        val duplicate = reply(101, like = 7, count = 4, text = "根评论")
        val upTop = reply(104, text = "UP 置顶", like = 1)
        val body = frame(
            concat(
                bytes(2, root),
                bytes(2, otherTopic),
                bytes(14, duplicate),
                message(4, upTop)
            )
        )
        val projected = requireNotNull(PiliPlusReplyProto.comments("MainList", body))
        assertEquals("comments", projected.getString("kind"))
        assertEquals(9001L, projected.getLong("topic_id"))
        assertEquals(11L, projected.getLong("topic_type"))

        val rows = projected.getJSONArray("replies")
        assertEquals(
            listOf(101L, 103L, 104L),
            (0 until rows.length()).map { rows.getJSONObject(it).getLong("id") }
        )
        val first = rows.getJSONObject(0)
        assertEquals("用户101", first.getString("author"))
        assertEquals("https://i0.hdslb.com/face101.jpg", first.getString("author_avatar"))
        assertEquals("根评论", first.getString("text"))
        assertEquals(7L, first.getLong("like"))
        assertEquals(4L, first.getLong("reply"))
        assertEquals(1700000000L, first.getLong("published_at"))
        val images = first.getJSONArray("images")
        assertEquals(
            listOf("//i0.hdslb.com/a.jpg", "https://i0.hdslb.com/b.jpg"),
            (0 until images.length()).map { images.getString(it) }
        )

        val records = parse(mainUrl, projected).records.associateBy { it.platformId }
        assertEquals(
            setOf(
                "bilibili_comment_11_9001_101",
                "bilibili_comment_11_9001_103",
                "bilibili_comment_11_9001_104"
            ),
            records.keys
        )
        assertEquals("bilibili_opus_11_9001", records.getValue("bilibili_comment_11_9001_101").parentId)
        assertEquals("bilibili_comment_11_9001_101", records.getValue("bilibili_comment_11_9001_103").parentId)
        assertEquals("用户103", records.getValue("bilibili_comment_11_9001_103").authorName)
        assertEquals(1700000000000L, records.getValue("bilibili_comment_11_9001_101").publishTime)
    }

    @Test
    fun gzipCompressedGrpcFrameIsDecoded() {
        val payload = bytes(2, reply(201, oid = 42, type = 17, text = "压缩的评论", author = "压缩用户"))
        val projected = requireNotNull(PiliPlusReplyProto.comments("MainList", frame(payload, compressed = true)))
        assertEquals(42L, projected.getLong("topic_id"))
        assertEquals(17L, projected.getLong("topic_type"))
        val row = projected.getJSONArray("replies").getJSONObject(0)
        assertEquals("压缩的评论", row.getString("text"))
        assertEquals("压缩用户", row.getString("author"))
    }

    @Test
    fun detailListIncludesRootAndInheritsTopicForChildren() {
        // 子回复不带 oid/type，且只带旧的 member 字段；两者都需要回退处理。
        val child = concat(
            number(2, 202),
            number(6, 201),
            number(7, 201),
            content("楼中楼回复"),
            member("旧字段用户", "//i1.hdslb.com/face202.jpg")
        )
        val root = reply(201, oid = 9001, type = 11, count = 1, text = "根评论", children = listOf(child))
        val projected = requireNotNull(PiliPlusReplyProto.comments("DetailList", frame(message(3, root))))
        val records = parse(detailUrl, projected).records
        assertEquals(
            listOf("bilibili_comment_11_9001_201", "bilibili_comment_11_9001_202"),
            records.map { it.platformId }
        )
        assertEquals("bilibili_opus_11_9001", records[0].parentId)
        assertEquals("bilibili_comment_11_9001_201", records[1].parentId)
        assertEquals("旧字段用户", records[1].authorName)
        assertEquals("https://i1.hdslb.com/face202.jpg", records[1].authorAvatar)
    }

    @Test
    fun dialogListDecodesRepliesAndFiltersOtherTopics() {
        val body = frame(
            concat(
                bytes(3, reply(301, root = 300, parent = 300, text = "对话回复", author = "对话用户")),
                bytes(3, reply(302, oid = 5, type = 11, root = 300, parent = 301, text = "别的视频")),
                bytes(3, reply(303, root = 300, parent = 301, text = "继续回复", author = "对话用户"))
            )
        )
        val projected = requireNotNull(PiliPlusReplyProto.comments("DialogList", body))
        val rows = projected.getJSONArray("replies")
        assertEquals(
            listOf(301L, 303L),
            (0 until rows.length()).map { rows.getJSONObject(it).getLong("id") }
        )
        assertEquals(9001L, projected.getLong("topic_id"))
        assertEquals(11L, projected.getLong("topic_type"))
    }

    @Test
    fun malformedFramesAndUnknownMethodsAreRejectedSafely() {
        assertNull(PiliPlusReplyProto.comments("MainList", null))
        assertNull(PiliPlusReplyProto.comments("MainList", ByteArray(0)))
        assertNull(PiliPlusReplyProto.comments(null, frame(bytes(2, reply(1)))))
        assertNull(PiliPlusReplyProto.comments("FoldList", frame(bytes(2, reply(1)))))
        // 目标长度超过实际长度
        assertNull(PiliPlusReplyProto.comments("MainList", byteArrayOf(0, 0, 0, 0, 10, 1, 2)))
        // 未知压缩标志
        assertNull(PiliPlusReplyProto.comments("MainList", byteArrayOf(2, 0, 0, 0, 1, 0)))
        // 合法帧但没有可用话题/评论
        assertNull(PiliPlusReplyProto.comments("MainList", frame(bytes(2, number(2, 123L)))))
        // 截断的 protobuf
        assertNull(PiliPlusReplyProto.comments("MainList", frame(byteArrayOf(0x12, 0x7F))))
    }

    @Test
    fun hookRoutesGrpcReplyEndpoints() {
        assertTrue(PiliPlusHook.isTargetUrl("https://app.bilibili.com/bilibili.main.community.reply.v1.Reply/MainList"))
        assertTrue(PiliPlusHook.isTargetUrl("https://app.bilibili.com/bilibili.main.community.reply.v1.Reply/DetailList"))
        assertTrue(PiliPlusHook.isTargetUrl("https://app.bilibili.com/bilibili.main.community.reply.v1.Reply/DialogList"))
        assertFalse(PiliPlusHook.isTargetUrl("https://app.bilibili.com/bilibili.main.community.reply.v1.Reply/FoldList"))
        assertFalse(PiliPlusHook.isTargetUrl("https://app.bilibili.com/bilibili.main.community.reply.v1.Reply/MainList/extra"))
        assertFalse(PiliPlusHook.isTargetUrl("https://app.bilibili.com/x/web-interface/view"))
        assertFalse(PiliPlusHook.isTargetUrl("https://api.bilibili.com/bilibili.main.community.reply.v1.Reply/MainList"))
        assertFalse(PiliPlusHook.isTargetUrl("https://app.bilibili.com/bilibili.main.community.reply.v1.Reply/"))
    }
}
