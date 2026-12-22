package com.melonhu.indexrecord.parser.weibo

import com.google.gson.JsonParser
import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.parser.ParserRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hobo（Flutter 客户端）实际请求的 m.weibo.cn / weibo.com 响应结构。 */
class HoboWeiboParserTest {

    private val host = "com.hobo.app"

    private fun parse(url: String, json: String) = ParserRegistry.parse(
        RawData(url = url, json = json, hostApp = host, timestamp = 42L),
        url.substringBefore('?')
    )

    private fun sampleStatus(id: String = "5000", extra: String = "") =
        """{"idstr":"$id","id":$id,"mid":"$id","text":"正文<br>第二行","created_at":"Wed Nov 11 10:00:00 +0800 2026","user":{"id":88,"idstr":"88","screen_name":"作者","description":"简介","avatar_hd":"https://example.invalid/avatar88.jpg","profile_image_url":"https://example.invalid/avatar88_small.jpg"},"attitudes_count":12,"reposts_count":3,"comments_count":4,"pic_ids":["a"],"pic_infos":{"a":{"original":{"url":"https://example.invalid/a.jpg"}}}$extra}"""

    @Test
    fun mobileStatusShowParsesIntoWeiboRecord() {
        val records = parse(
            "https://m.weibo.cn/statuses/show?id=5000",
            """{"ok":1,"data":${sampleStatus()}}"""
        )
        val record = records.single()
        assertEquals("weibo_status_5000", record.platformId)
        assertEquals("status", record.recordType)
        assertEquals("weibo", record.platform)
        assertEquals("com.hobo.app", record.sourceApp)
        assertEquals("作者", record.authorName)
        assertEquals("https://example.invalid/avatar88.jpg", record.authorAvatar)
        assertTrue(record.content.startsWith("正文\n第二行"))
        assertTrue(record.content.contains("https://example.invalid/a.jpg"))
        assertTrue(record.publishTime > 0)
        val meta = JsonParser.parseString(record.extraMetadata).asJsonObject
        assertEquals(12, meta["like_count"].asInt)
        assertEquals(3, meta["retweet_count"].asInt)
        assertEquals(4, meta["comment_count"].asInt)
        assertEquals("https://m.weibo.cn/detail/5000", record.sourceUrl)
    }

    @Test
    fun desktopStatusShowOnWeiboHostIsAccepted() {
        val records = parse(
            "https://weibo.com/ajax/statuses/show?id=5000",
            """{"ok":1,"data":${sampleStatus()}}"""
        )
        assertEquals("weibo_status_5000", records.single().platformId)
        assertTrue(WeiboParser.canHandle("https://weibo.com/ajax/statuses/show?id=5000", RawData()))
        assertTrue(WeiboParser.canHandle("https://www.weibo.com/statuses/show?id=5000", RawData()))
        assertFalse(WeiboParser.canHandle("https://weibo.com.evil.invalid/ajax/statuses/show", RawData()))
    }

    @Test
    fun hotflowCommentsKeepStatusParentAndNestedPreviews() {
        val json = """
            {
              "ok": 1,
              "data": {
                "data": [
                  {
                    "id": "6001",
                    "text": "一级评论<br>第二行",
                    "created_at": "Tue Dec 15 21:39:17 +0800 2026",
                    "like_count": 5,
                    "total_number": 2,
                    "rootidstr": "6001",
                    "user": {
                      "id": 77,"idstr": "77","screen_name": "甲",
                      "profile_image_url": "https://example.invalid/avatar77.jpg"
                    },
                    "pic": {
                      "url": "https://example.invalid/comment-pic.jpg",
                      "large": {"url": "https://example.invalid/comment-pic-large.jpg"}
                    },
                    "comments": [
                      {
                        "id": "6002",
                        "text": "楼中楼",
                        "rootidstr": "6001",
                        "created_at": "Tue Dec 15 21:39:50 +0800 2026",
                        "user": {"id": 78,"idstr": "78","screen_name": "乙"},
                        "reply_comment": {
                          "id": "6001",
                          "text": "一级评论",
                          "user": {"id": 77,"screen_name": "甲"}
                        }
                      }
                    ]
                  }
                ],
                "total_number": 1,
                "max_id": "0",
                "max_id_type": 0
              }
            }
        """.trimIndent()
        val records = parse("https://m.weibo.cn/comments/hotflow?id=5000&mid=5000&max_id_type=0", json)
            .associateBy { it.platformId }
        assertEquals(setOf("weibo_comment_6001", "weibo_comment_6002"), records.keys)
        val root = records.getValue("weibo_comment_6001")
        assertEquals("weibo_status_5000", root.parentId)
        assertEquals("甲", root.authorName)
        assertEquals("https://example.invalid/avatar77.jpg", root.authorAvatar)
        assertTrue(root.content.startsWith("一级评论\n第二行"))
        assertTrue(root.content.contains("https://example.invalid/comment-pic-large.jpg"))
        assertEquals(5, JsonParser.parseString(root.extraMetadata).asJsonObject["like_count"].asInt)
        val child = records.getValue("weibo_comment_6002")
        assertEquals("weibo_comment_6001", child.parentId)
        assertEquals("乙", child.authorName)
        assertEquals("https://m.weibo.cn/detail/5000?cid=6001", root.sourceUrl)
        assertEquals("https://m.weibo.cn/detail/5000?cid=6002", child.sourceUrl)
    }

    @Test
    fun hotFlowChildUsesCidAsParentAndAnalysisExtraAsStatus() {
        val json = """
            {
              "ok": 1,
              "total_number": 2,
              "max_id": 0,
              "max_id_type": 0,
              "data": [
                {
                  "id": "6003",
                  "text": "楼中楼回复",
                  "rootidstr": "6001",
                  "created_at": "Tue Dec 15 21:40:00 +0800 2026",
                  "like_counts": 1,
                  "analysis_extra": "mid:5000|page:1",
                  "user": {"id": 78,"screen_name": "乙"}
                },
                {
                  "id": "6004",
                  "text": "回复乙",
                  "rootidstr": "6001",
                  "created_at": "Tue Dec 15 21:41:00 +0800 2026",
                  "user": {"id": 79,"screen_name": "丙"},
                  "reply_comment": {
                    "id": "6003",
                    "text": "楼中楼回复",
                    "user": {"id": 78,"screen_name": "乙"}
                  }
                }
              ]
            }
        """.trimIndent()
        val records = parse(
            "https://m.weibo.cn/comments/hotFlowChild?cid=6001&max_id=0&max_id_type=0",
            json
        ).associateBy { it.platformId }
        assertEquals(setOf("weibo_comment_6003", "weibo_comment_6004"), records.keys)
        val first = records.getValue("weibo_comment_6003")
        assertEquals("weibo_comment_6001", first.parentId)
        assertEquals("https://m.weibo.cn/detail/5000?cid=6003", first.sourceUrl)
        assertEquals("5000", JsonParser.parseString(first.extraMetadata).asJsonObject["status_id"].asString)
        val second = records.getValue("weibo_comment_6004")
        assertEquals("weibo_comment_6003", second.parentId)
        assertEquals("丙", second.authorName)
    }

    @Test
    fun desktopBuildCommentsFlowAndFlatSubReplies() {
        val flow = """
            {
              "ok": 1,
              "max_id": 5376503424484988,
              "max_id_type": 0,
              "data": [
                {
                  "idstr": "7001",
                  "rootidstr": "7001",
                  "created_at": "Tue Dec 15 21:39:17 +0800 2026",
                  "text": "平安",
                  "source": "广东",
                  "like_counts": 12,
                  "total_number": 10,
                  "user": {"idstr": "77","screen_name": "小鱼","avatar_hd": "https://example.invalid/avatar77.jpg"},
                  "comments": [
                    {
                      "idstr": "7002",
                      "rootidstr": "7001",
                      "created_at": "Tue Dec 15 21:39:50 +0800 2026",
                      "text": "同意你的看法",
                      "user": {"idstr": "78","screen_name": "粉丝乙"},
                      "reply_comment": {
                        "idstr": "7001",
                        "text": "平安",
                        "user": {"idstr": "77","screen_name": "小鱼"}
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val flowRecords = parse(
            "https://weibo.com/ajax/statuses/buildComments?flow=1&is_reload=1&id=5000&count=20",
            flow
        ).associateBy { it.platformId }
        assertEquals(setOf("weibo_comment_7001", "weibo_comment_7002"), flowRecords.keys)
        val root = flowRecords.getValue("weibo_comment_7001")
        assertEquals("weibo_status_5000", root.parentId)
        assertEquals("小鱼", root.authorName)
        assertEquals("https://example.invalid/avatar77.jpg", root.authorAvatar)
        assertEquals("平安", root.content)
        assertEquals(12, JsonParser.parseString(root.extraMetadata).asJsonObject["like_count"].asInt)
        assertEquals("weibo_comment_7001", flowRecords.getValue("weibo_comment_7002").parentId)

        val flat = """
            {
              "ok": 1,
              "data": [
                {
                  "idstr": "7003",
                  "rootidstr": "7001",
                  "text": "子回复",
                  "user": {"idstr": "78","screen_name": "乙","avatar_hd": "https://example.invalid/u78.jpg"},
                  "reply_comment": {
                    "idstr": "7001",
                    "text": "平安",
                    "user": {"idstr": "77","screen_name": "小鱼"}
                  }
                }
              ]
            }
        """.trimIndent()
        val flatRecords = parse(
            "https://weibo.com/ajax/statuses/buildComments?is_reload=1&id=7001&is_mix=1&count=20&fetch_level=1&max_id=0",
            flat
        ).associateBy { it.platformId }
        val sub = flatRecords.getValue("weibo_comment_7003")
        assertEquals("weibo_comment_7001", sub.parentId)
        assertEquals("乙", sub.authorName)
        assertEquals("https://m.weibo.cn/comment/7003", sub.sourceUrl)
        // 楼中楼接口的 id 参数是评论 id，不能被误当成微博 id 写进 status_id。
        assertNull(JsonParser.parseString(sub.extraMetadata).asJsonObject["status_id"])
    }
}
