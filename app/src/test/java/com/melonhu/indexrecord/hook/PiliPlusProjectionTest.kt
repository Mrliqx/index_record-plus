package com.melonhu.indexrecord.hook

import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.data.model.identity
import com.melonhu.indexrecord.parser.ParserRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiliPlusProjectionTest {

    private val base = "https://grpc.biliapi.net/"
    private val videoUrl = base + "bilibili.app.viewunite.v1.View/View"
    private val opusUrl = base + "bilibili.app.dynamic.v2.Opus/OpusDetail"
    private val mainUrl = base + "bilibili.main.community.reply.v1.Reply/MainList"
    private val detailUrl = base + "bilibili.main.community.reply.v1.Reply/DetailList"
    private val host = "com.example.piliplus"

    private fun parse(url: String, envelope: JSONObject) =
        ParserRegistry.parseResult(
            RawData(url = url, hostApp = host, json = envelope.toString(), timestamp = 99L),
            url.substringBefore('?')
        )

    private fun reply(
        rpid: Long, oid: Long = 9001L, type: Long = 11L, parent: Long = 0L, root: Long = 0L,
        message: String = "reply", rcount: Long = 0L, replies: JSONArray? = null
    ): JSONObject = JSONObject().apply {
        put("rpid", rpid)
        put("oid", oid)
        put("type", type)
        put("parent", parent)
        put("root", root)
        put("ctime", 1700000000L)
        put("like", 3L)
        put("rcount", rcount)
        put("content", JSONObject().put("message", message))
        put("member", JSONObject().put("uname", "用户$rpid").put("avatar", "https://i0.hdslb.com/face$rpid.jpg"))
        if (replies != null) put("replies", replies)
    }

    @Test
    fun videoProjectionFeedsBilibiliParser() {
        val root = JSONObject(
            """{
              "code":0,
              "data":{
                "aid":9007199254740993,"bvid":"BV1xx411c7mD","title":"标题","pic":"http://i0.hdslb.com/cover.jpg",
                "desc":"简介","duration":125,"pubdate":1700000000,
                "owner":{"mid":1,"name":"UP主","face":"https://i1.hdslb.com/face.jpg"},
                "stat":{"view":1200,"danmaku":30,"reply":4,"like":50,"coin":2,"favorite":6,"share":1}
              }
            }"""
        )
        val projected = requireNotNull(PiliPlusProjection.video(root))
        assertEquals("video", projected.getString("kind"))
        val record = parse(videoUrl, projected).records.single()
        assertEquals("bilibili", record.platform)
        assertEquals("video", record.recordType)
        assertEquals("bilibili_video_9007199254740993", record.identity.contentId)
        assertEquals("标题", record.title)
        assertEquals("简介", record.content)
        assertEquals("UP主", record.authorName)
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD", record.sourceUrl)
        assertEquals(1700000000000L, record.publishTime)
        assertNull(PiliPlusProjection.video(JSONObject("""{"code":-404}""")))
        assertNull(PiliPlusProjection.video(JSONObject("""{"code":0,"data":{"aid":0}}""")))
    }

    @Test
    fun opusProjectionCollectsTextImagesAndTopic() {
        val text = JSONObject().put(
            "nodes",
            JSONArray()
                .put(JSONObject().put("word", JSONObject().put("words", "第一段")))
                .put(JSONObject().put("word", JSONObject().put("words", "正文")))
        )
        val paragraphs = JSONArray()
            .put(JSONObject().put("para_type", 1).put("text", text))
            .put(
                JSONObject().put("para_type", 2).put(
                    "pic",
                    JSONObject().put(
                        "pics",
                        JSONArray()
                            .put(JSONObject().put("url", "https://i0.hdslb.com/a.jpg"))
                            .put(JSONObject().put("url", "https://i0.hdslb.com/b.jpg"))
                    )
                )
            )
            .put(
                JSONObject().put("para_type", 4).put(
                    "blockquote",
                    JSONObject().put(
                        "children",
                        JSONArray().put(JSONObject().put("text", text))
                    )
                )
            )
            .put(JSONObject().put("para_type", 5).put("code", JSONObject().put("content", "code();")))
        val modules = JSONArray()
            .put(
                JSONObject().put("module_type", "MODULE_TYPE_AUTHOR").put(
                    "module_author",
                    JSONObject().put("name", "作者").put("face", "https://i0.hdslb.com/face.jpg").put("pub_ts", 1700000100)
                )
            )
            .put(JSONObject().put("module_type", "MODULE_TYPE_TITLE").put("module_title", JSONObject().put("text", "图文标题")))
            .put(
                JSONObject().put("module_type", "MODULE_TYPE_STAT").put(
                    "module_stat",
                    JSONObject()
                        .put("like", JSONObject().put("count", 12))
                        .put("comment", JSONObject().put("count", 5))
                )
            )
            .put(
                JSONObject().put("module_type", "MODULE_TYPE_CONTENT").put(
                    "module_content",
                    JSONObject().put("paragraphs", paragraphs)
                )
            )
        val root = JSONObject().put("code", 0).put(
            "data",
            JSONObject().put(
                "item",
                JSONObject()
                    .put("id_str", "777777777")
                    .put("basic", JSONObject().put("comment_id_str", "123456").put("comment_type", 17))
                    .put("modules", modules)
            )
        )
        val projected = requireNotNull(PiliPlusProjection.opus(root))
        assertEquals("opus", projected.getString("kind"))
        assertEquals(123456L, projected.getLong("topic_id"))
        assertEquals(17L, projected.getLong("topic_type"))
        assertEquals("第一段正文\n\n第一段正文\n\ncode();", projected.getString("text"))
        assertEquals(2, projected.getJSONArray("images").length())
        assertEquals(12L, projected.getLong("like"))
        assertEquals(5L, projected.getLong("reply"))

        val record = parse(opusUrl, projected).records.single()
        assertEquals("bilibili_opus_17_123456", record.platformId)
        assertEquals("图文标题", record.title)
        assertEquals("作者", record.authorName)
        assertEquals("https://www.bilibili.com/opus/777777777", record.sourceUrl)
        assertEquals(listOf("https://i0.hdslb.com/a.jpg", "https://i0.hdslb.com/b.jpg"), com.melonhu.indexrecord.presentation.recordBodyPresentation(record).images)

        // type <= 1 属于视频话题，不能把 opus id 当作评论根。
        root.getJSONObject("data").getJSONObject("item").getJSONObject("basic").put("comment_type", 1)
        assertNull(PiliPlusProjection.opus(root))
    }

    @Test
    fun mainListMergesPinnedRepliesWithoutDuplicatesAndKeepsAncestry() {
        val nested = reply(103, parent = 101, root = 101, message = "楼中楼", rcount = 2)
        val root = JSONObject().put("code", 0).put(
            "data",
            JSONObject()
                .put(
                    "replies",
                    JSONArray()
                        .put(reply(101, rcount = 4, replies = JSONArray().put(nested)))
                        .put(reply(102, oid = 7777, message = "其它话题"))
                )
                .put("top_replies", JSONArray().put(reply(101, rcount = 4)))
                .put(
                    "top",
                    JSONObject()
                        .put("upper", reply(104, message = "UP 置顶"))
                        .put("admin", JSONObject.NULL)
                        .put("vote", reply(105, message = "投票置顶"))
                )
        )
        val projected = requireNotNull(PiliPlusProjection.comments(root, "9001", "11", false))
        val rows = projected.getJSONArray("replies")
        assertEquals(listOf(101L, 103L, 104L, 105L), (0 until rows.length()).map { rows.getJSONObject(it).getLong("id") })
        val parsed = parse(mainUrl, projected).records.associateBy { it.platformId }
        assertEquals(
            setOf(
                "bilibili_comment_11_9001_101",
                "bilibili_comment_11_9001_103",
                "bilibili_comment_11_9001_104",
                "bilibili_comment_11_9001_105"
            ),
            parsed.keys
        )
        assertEquals("bilibili_opus_11_9001", parsed.getValue("bilibili_comment_11_9001_101").parentId)
        assertEquals("bilibili_comment_11_9001_101", parsed.getValue("bilibili_comment_11_9001_103").parentId)
        assertEquals(4L, JSONObject(parsed.getValue("bilibili_comment_11_9001_101").extraMetadata).getLong("reply"))
    }

    @Test
    fun commentsFallBackToQueryTopicAndDetailIncludesRoot() {
        val nested = reply(202, parent = 201, root = 201, message = "回复")
        val detail = JSONObject().put("code", 0).put(
            "data",
            JSONObject().put("root", reply(201, rcount = 1, replies = JSONArray().put(nested)))
        )
        val projected = requireNotNull(PiliPlusProjection.comments(detail, "9001", "11", true))
        assertEquals(9001L, projected.getLong("topic_id"))
        assertEquals(11L, projected.getLong("topic_type"))
        val records = parse(detailUrl, projected).records
        assertEquals(
            listOf("bilibili_comment_11_9001_201", "bilibili_comment_11_9001_202"),
            records.map { it.platformId }
        )
        assertEquals("bilibili_comment_11_9001_201", records[1].parentId)

        assertNull(PiliPlusProjection.comments(JSONObject().put("code", 0).put("data", JSONObject()), null, null, false))
        assertNull(PiliPlusProjection.comments(JSONObject().put("code", -1), "1", "1", false))
        assertTrue(parse(detailUrl, projected).records.all { it.platform == "bilibili" })
    }

    @Test
    fun hookTargetsOnlyBilibiliJsonRoutes() {
        assertTrue(PiliPlusHook.isTargetUrl("https://api.bilibili.com/x/web-interface/view?aid=1"))
        assertTrue(PiliPlusHook.isTargetUrl("https://api.bilibili.com/x/web-interface/wbi/view?aid=1"))
        assertTrue(PiliPlusHook.isTargetUrl("https://api.bilibili.com/x/polymer/web-dynamic/v1/opus/detail?id=1"))
        assertTrue(PiliPlusHook.isTargetUrl("https://api.bilibili.com/x/v2/reply/main?oid=1&type=1"))
        assertTrue(PiliPlusHook.isTargetUrl("https://api.bilibili.com/x/v2/reply?oid=1&type=1"))
        assertTrue(PiliPlusHook.isTargetUrl("https://api.bilibili.com/x/v2/reply/reply?oid=1&root=2"))
        assertFalse(PiliPlusHook.isTargetUrl("https://api.bilibili.com/x/player/wbi/playurl?aid=1"))
        assertFalse(PiliPlusHook.isTargetUrl("https://app.bilibili.com/x/web-interface/view"))
        assertFalse(PiliPlusHook.isTargetUrl("https://api.bilibili.com/x/web-interface/view/extra"))
        assertFalse(PiliPlusHook.isTargetUrl(null))
    }

    @Test
    fun tiebaFrostedTargetsOnlyPbEndpoints() {
        assertTrue(TiebaFrostedHook.isTargetUrl("https://tiebac.baidu.com/c/f/pb/page?cmd=302001&format=protobuf"))
        assertTrue(TiebaFrostedHook.isTargetUrl("https://tiebac.baidu.com/c/f/pb/floor?cmd=302002&format=protobuf"))
        assertTrue(TiebaFrostedHook.isTargetUrl("https://tieba.baidu.com/c/f/pb/list?format=protobuf"))
        assertFalse(TiebaFrostedHook.isTargetUrl("https://tiebac.baidu.com/c/f/frs/page?cmd=301001"))
        assertFalse(TiebaFrostedHook.isTargetUrl("https://c.tieba.baidu.com/c/f/pb/page"))
        assertFalse(TiebaFrostedHook.isTargetUrl("https://example.com/c/f/pb/page"))
        assertFalse(TiebaFrostedHook.isTargetUrl(null))
    }
}
