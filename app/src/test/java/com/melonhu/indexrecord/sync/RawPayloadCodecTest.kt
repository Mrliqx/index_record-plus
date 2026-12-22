package com.melonhu.indexrecord.sync

import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

class RawPayloadCodecTest {
    @Test fun tiebaBinarySurvivesTextOnlyStorage() {
        val bytes = ByteArray(256) { it.toByte() }
        val json = JsonParser.parseString(RawPayloadCodec.encode(bytes, "com.baidu.tieba")).asJsonObject
        assertEquals("base64", json["encoding"].asString)
        assertArrayEquals(bytes, Base64.getDecoder().decode(json["body"].asString))
    }

    @Test fun otherPlatformsKeepTheirOriginalText() {
        val json = "{\"正文\":\"Test🙂\"}"
        for (host in listOf("com.zhihu.android", "com.douban.frodo", "com.twitter.android")) {
            assertEquals(json, RawPayloadCodec.encode(json.toByteArray(Charsets.UTF_8), host))
        }
    }

    @Test fun tiebaFrostedPayloadDecodesThroughTiebaParser() {
        val bytes = javaClass.getResourceAsStream("/tieba/list-149242.bin")!!.use { it.readBytes() }
        val url = "https://tiebac.baidu.com/c/f/pb/list?format=protobuf"
        val json = RawPayloadCodec.encode(bytes, "com.tiebafrosted.app")
        val envelope = JsonParser.parseString(json).asJsonObject
        assertEquals("base64", envelope["encoding"].asString)
        assertArrayEquals(bytes, Base64.getDecoder().decode(envelope["body"].asString))
        val records = com.melonhu.indexrecord.parser.tieba.TiebaParser.parse(
            com.melonhu.indexrecord.data.model.RawData(
                url = url,
                hostApp = "com.tiebafrosted.app",
                json = json,
                timestamp = 7L
            ),
            url.substringBefore('?')
        )
        assertEquals(34, records.size)
        assertEquals(1, records.count { it.recordType == "lou" })
        assertEquals("com.tiebafrosted.app", records.first().sourceApp)
    }
}
