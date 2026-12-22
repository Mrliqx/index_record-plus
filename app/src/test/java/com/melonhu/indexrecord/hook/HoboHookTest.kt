package com.melonhu.indexrecord.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HoboHookTest {

    @Test
    fun targetsOnlyHoboWeiboEndpoints() {
        assertTrue(HoboHook.isTargetUrl("https://m.weibo.cn/statuses/show?id=5000"))
        assertTrue(HoboHook.isTargetUrl("https://m.weibo.cn/comments/hotflow?id=5000&mid=5000&max_id_type=0"))
        assertTrue(HoboHook.isTargetUrl("https://m.weibo.cn/comments/hotFlowChild?cid=6001&max_id=0"))
        assertTrue(HoboHook.isTargetUrl("https://m.weibo.cn/api/comments/show?id=5000&page=1"))
        assertTrue(HoboHook.isTargetUrl("https://weibo.com/ajax/statuses/show?id=5000"))
        assertTrue(HoboHook.isTargetUrl("https://weibo.com/ajax/statuses/buildComments?flow=1&id=5000"))
        assertTrue(HoboHook.isTargetUrl("https://www.weibo.com/statuses/show?id=5000"))
        assertTrue(HoboHook.isTargetUrl("https://m.weibo.cn/api/container/getIndex?containerid=100505123"))
        assertTrue(HoboHook.isTargetUrl("https://weibo.com/ajax/feed/groupstimeline?list_id=1"))

        assertFalse(HoboHook.isTargetUrl("https://m.weibo.cn/api/comments/create"))
        assertFalse(HoboHook.isTargetUrl("https://m.weibo.cn/statuses/show/extra"))
        assertFalse(HoboHook.isTargetUrl("https://api.weibo.cn/2/statuses/show?id=5000"))
        assertFalse(HoboHook.isTargetUrl("https://api.weibo.com/2/statuses/show?id=5000"))
        assertFalse(HoboHook.isTargetUrl("https://weibo.com.evil.invalid/ajax/statuses/show?id=5000"))
        assertFalse(HoboHook.isTargetUrl("https://example.com/statuses/show"))
        assertFalse(HoboHook.isTargetUrl("ftp://m.weibo.cn/statuses/show"))
        assertFalse(HoboHook.isTargetUrl("not a url"))
        assertFalse(HoboHook.isTargetUrl(null))
    }
}
