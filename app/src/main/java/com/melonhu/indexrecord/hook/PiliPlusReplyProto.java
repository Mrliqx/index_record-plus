package com.melonhu.indexrecord.hook;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 解码 PiliPlus 评论区使用的 gRPC 响应。
 *
 * <p>PiliPlus 的视频/动态评论走 {@code app.bilibili.com/bilibili.main.community.reply.v1.Reply/}
 * 下的 MainList、DetailList、DialogList（默认 HTTP/1.1，Content-Type: application/grpc）。
 * 响应体是 gRPC 帧（1 字节压缩标志 + 4 字节大端长度 + protobuf，可能 gzip），
 * 这里解出 MainListReply / DetailListReply / DialogListReply 并投影成与
 * {@link PiliPlusProjection#comments} 相同的 {@code kind=comments} 信封。
 */
final class PiliPlusReplyProto {

    private static final int MAX_DEPTH = 16;
    private static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

    private PiliPlusReplyProto() {}

    static JSONObject comments(String method, byte[] body) throws JSONException {
        if (method == null || body == null) return null;
        byte[] payload = grpcPayload(body);
        if (payload == null) return null;
        Map<Integer, List<Object>> root = parse(payload, 0);
        if (root == null) return null;

        List<byte[]> sources = new ArrayList<>();
        switch (method) {
            case "MainList":
                addMessages(sources, root, 2);   // replies
                addMessages(sources, root, 14);  // topReplies
                addFirst(sources, root, 4);      // upTop
                addFirst(sources, root, 5);      // adminTop
                addFirst(sources, root, 6);      // voteTop
                break;
            case "DetailList":
                addFirst(sources, root, 3);      // root（子评论在其 Replies 字段）
                break;
            case "DialogList":
                addMessages(sources, root, 3);   // replies
                break;
            default:
                return null;
        }
        if (sources.isEmpty()) return null;

        long[] topic = new long[2];
        if (!findTopic(sources, topic, 0)) return null;

        JSONArray rows = new JSONArray();
        Set<Long> ids = new LinkedHashSet<>();
        for (byte[] source : sources) appendReply(rows, ids, source, topic[0], topic[1], 0);
        if (rows.length() == 0) return null;

        JSONObject envelope = new JSONObject();
        envelope.put("kind", "comments");
        envelope.put("topic_id", topic[0]);
        envelope.put("topic_type", topic[1]);
        envelope.put("replies", rows);
        return envelope;
    }

    // ------------------------------------------------------------- gRPC framing

    private static byte[] grpcPayload(byte[] body) {
        if (body.length < 5) return null;
        int compressed = body[0] & 0xFF;
        long length = ((body[1] & 0xFFL) << 24) | ((body[2] & 0xFFL) << 16)
            | ((body[3] & 0xFFL) << 8) | (body[4] & 0xFFL);
        if (length <= 0 || length > body.length - 5 || length > MAX_MESSAGE_BYTES) return null;
        byte[] payload = Arrays.copyOfRange(body, 5, 5 + (int) length);
        if (compressed == 0) return payload;
        if (compressed != 1) return null;
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(payload))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = gzip.read(buffer)) != -1) {
                if (out.size() + count > MAX_MESSAGE_BYTES) return null;
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    // ----------------------------------------------------------- protobuf wire

    /** 解析一层 protobuf 字段：varint -> Long，length-delimited -> byte[]。 */
    private static Map<Integer, List<Object>> parse(byte[] data, int depth) {
        if (data == null || depth > MAX_DEPTH) return null;
        Map<Integer, List<Object>> fields = new LinkedHashMap<>();
        Reader reader = new Reader(data);
        while (reader.pos < data.length) {
            long tag = reader.varint();
            if (reader.failed) return null;
            int wire = (int) (tag & 7);
            int field = (int) (tag >>> 3);
            if (field <= 0) return null;
            Object value;
            switch (wire) {
                case 0:
                    long number = reader.varint();
                    if (reader.failed) return null;
                    value = number;
                    break;
                case 1:
                    if (!reader.skip(8)) return null;
                    value = null;
                    break;
                case 2:
                    long size = reader.varint();
                    if (reader.failed || size < 0 || size > data.length - reader.pos) return null;
                    int start = reader.pos;
                    reader.pos += (int) size;
                    value = Arrays.copyOfRange(data, start, reader.pos);
                    break;
                case 5:
                    if (!reader.skip(4)) return null;
                    value = null;
                    break;
                default:
                    return null;
            }
            if (value == null) continue;
            List<Object> list = fields.get(field);
            if (list == null) {
                list = new ArrayList<>(1);
                fields.put(field, list);
            }
            list.add(value);
        }
        return fields;
    }

    private static final class Reader {
        final byte[] data;
        int pos;
        boolean failed;

        Reader(byte[] data) {
            this.data = data;
        }

        boolean skip(int count) {
            if (count < 0 || pos + count > data.length) return false;
            pos += count;
            return true;
        }

        /** 读取 varint；格式错误时置 failed 并返回 0。 */
        long varint() {
            long result = 0;
            int shift = 0;
            for (int i = 0; i < 10; i++) {
                if (pos >= data.length) {
                    failed = true;
                    return 0;
                }
                int b = data[pos++] & 0xFF;
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
                shift += 7;
            }
            failed = true;
            return 0;
        }
    }

    private static List<Object> values(Map<Integer, List<Object>> msg, int field) {
        List<Object> list = msg.get(field);
        return list != null ? list : Collections.emptyList();
    }

    private static long number(Map<Integer, List<Object>> msg, int field) {
        for (Object value : values(msg, field)) {
            if (value instanceof Long) return (Long) value;
        }
        return 0;
    }

    private static byte[] firstBytes(Map<Integer, List<Object>> msg, int field) {
        for (Object value : values(msg, field)) {
            if (value instanceof byte[]) return (byte[]) value;
        }
        return null;
    }

    private static Map<Integer, List<Object>> message(Map<Integer, List<Object>> msg, int field, int depth) {
        byte[] bytes = firstBytes(msg, field);
        return bytes != null ? parse(bytes, depth) : null;
    }

    private static String text(Map<Integer, List<Object>> msg, int field) {
        byte[] bytes = firstBytes(msg, field);
        return bytes != null ? new String(bytes, StandardCharsets.UTF_8) : "";
    }

    private static void addMessages(List<byte[]> out, Map<Integer, List<Object>> msg, int field) {
        for (Object value : values(msg, field)) {
            if (value instanceof byte[]) out.add((byte[]) value);
        }
    }

    private static void addFirst(List<byte[]> out, Map<Integer, List<Object>> msg, int field) {
        byte[] bytes = firstBytes(msg, field);
        if (bytes != null) out.add(bytes);
    }

    // ------------------------------------------------------------------ project

    private static boolean findTopic(List<byte[]> replies, long[] topic, int depth) {
        if (depth > MAX_DEPTH) return false;
        for (byte[] bytes : replies) {
            Map<Integer, List<Object>> reply = parse(bytes, 0);
            if (reply == null) continue;
            long oid = number(reply, 3);
            long type = number(reply, 4);
            if (oid > 0 && type > 0) {
                topic[0] = oid;
                topic[1] = type;
                return true;
            }
            List<byte[]> children = new ArrayList<>();
            addMessages(children, reply, 1);
            if (findTopic(children, topic, depth + 1)) return true;
        }
        return false;
    }

    private static void appendReply(
        JSONArray rows, Set<Long> ids, byte[] bytes, long oid, long type, int depth
    ) throws JSONException {
        if (depth >= MAX_DEPTH) return;
        Map<Integer, List<Object>> reply = parse(bytes, 0);
        if (reply == null) return;
        long rowOid = number(reply, 3);
        long rowType = number(reply, 4);
        if ((rowOid > 0 && rowOid != oid) || (rowType > 0 && rowType != type)) return;
        long id = number(reply, 2);
        if (id <= 0 || !ids.add(id)) return;

        JSONObject row = new JSONObject();
        row.put("id", id);
        row.put("parent", Math.max(0, number(reply, 7)));
        row.put("root", Math.max(0, number(reply, 6)));

        byte[] contentBytes = firstBytes(reply, 12);
        Map<Integer, List<Object>> content = contentBytes != null ? parse(contentBytes, 0) : null;
        String text = content != null ? text(content, 1) : "";
        if (!text.isEmpty()) row.put("text", text);
        JSONArray images = new JSONArray();
        if (content != null) {
            for (Object pictureBytes : values(content, 9)) {
                if (!(pictureBytes instanceof byte[])) continue;
                Map<Integer, List<Object>> picture = parse((byte[]) pictureBytes, 0);
                if (picture == null) continue;
                String url = text(picture, 1);
                if (!url.isEmpty()) images.put(url);
            }
        }
        if (images.length() > 0) row.put("images", images);

        Map<Integer, List<Object>> memberV2 = message(reply, 15, 0);
        Map<Integer, List<Object>> basic = memberV2 != null ? message(memberV2, 1, 0) : null;
        Map<Integer, List<Object>> member = message(reply, 13, 0);
        String author = basic != null ? text(basic, 2) : "";
        String avatar = basic != null ? text(basic, 4) : "";
        if (author.isEmpty() && member != null) author = text(member, 2);
        if (avatar.isEmpty() && member != null) avatar = text(member, 4);
        if (!author.isEmpty()) row.put("author", author);
        if (!avatar.isEmpty()) row.put("author_avatar", avatar);

        long ctime = number(reply, 10);
        if (ctime > 0) row.put("published_at", ctime);
        row.put("like", Math.max(0, number(reply, 9)));
        row.put("reply", Math.max(0, number(reply, 11)));
        rows.put(row);

        for (Object child : values(reply, 1)) {
            if (child instanceof byte[]) appendReply(rows, ids, (byte[]) child, oid, type, depth + 1);
        }
    }
}
