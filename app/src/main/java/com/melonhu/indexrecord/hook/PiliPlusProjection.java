package com.melonhu.indexrecord.hook;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 把 PiliPlus（Flutter, dio JSON 接口）的原始响应投影成官方 B 站客户端 Hook 使用的
 * 归一化 JSON。投影结果沿用 BilibiliParser 的 video / opus / comments 信封，
 * 这样两个客户端的记录可以按同一 platformId 合并，无需第二套解析器。
 */
final class PiliPlusProjection {

    private PiliPlusProjection() {}

    /** /x/web-interface/view 与 /x/web-interface/wbi/view。 */
    static JSONObject video(JSONObject root) throws JSONException {
        if (root == null || root.optInt("code", -1) != 0) return null;
        JSONObject data = root.optJSONObject("data");
        if (data == null) return null;
        long aid = data.optLong("aid", 0);
        if (aid <= 0) return null;

        JSONObject video = new JSONObject();
        video.put("kind", "video");
        video.put("aid", aid);
        putText(video, "bvid", data.optString("bvid", ""));
        putText(video, "title", data.optString("title", ""));
        putText(video, "cover", data.optString("pic", ""));
        putFirstNumber(video, "duration", data.opt("duration"));
        putText(video, "description", data.optString("desc", ""));
        putFirstNumber(video, "published_at", data.opt("pubdate"));
        JSONObject owner = data.optJSONObject("owner");
        if (owner != null) {
            putText(video, "author", owner.optString("name", ""));
            putText(video, "author_avatar", owner.optString("face", ""));
        }
        JSONObject stat = data.optJSONObject("stat");
        if (stat != null) {
            putFirstNumber(video, "view", stat.opt("view"));
            putFirstNumber(video, "danmaku", stat.opt("danmaku"));
            putFirstNumber(video, "reply", stat.opt("reply"));
            putFirstNumber(video, "like", stat.opt("like"));
            putFirstNumber(video, "coin", stat.opt("coin"));
            putFirstNumber(video, "favorite", stat.opt("favorite"));
            putFirstNumber(video, "share", stat.opt("share"));
        }
        return video;
    }

    /** /x/polymer/web-dynamic/v1/opus/detail。 */
    static JSONObject opus(JSONObject root) throws JSONException {
        if (root == null || root.optInt("code", -1) != 0) return null;
        JSONObject data = root.optJSONObject("data");
        JSONObject item = data != null ? data.optJSONObject("item") : null;
        if (item == null) return null;
        JSONObject basic = item.optJSONObject("basic");
        if (basic == null) return null;

        Long topicId = parseLong(basic.optString("comment_id_str", ""));
        long topicType = optLong(basic, "comment_type");
        // 类型 1 属于视频，与官方链路一致：不能用 opus ID 充当话题。
        if (topicId == null || topicId <= 0 || topicType <= 1) return null;

        JSONObject opus = new JSONObject();
        opus.put("kind", "opus");
        opus.put("topic_id", topicId.longValue());
        opus.put("topic_type", topicType);
        Long opusId = parseLong(item.optString("id_str", ""));
        if (opusId != null && opusId > 0) opus.put("opus_id", opusId.longValue());

        String author = null;
        String avatar = null;
        String title = null;
        Long pubTs = null;
        StringBuilder text = new StringBuilder();
        Set<String> images = new LinkedHashSet<>();

        JSONArray modules = item.optJSONArray("modules");
        if (modules != null) {
            for (int i = 0; i < modules.length(); i++) {
                JSONObject module = modules.optJSONObject(i);
                if (module == null) continue;
                String type = module.optString("module_type", "");
                if ("MODULE_TYPE_AUTHOR".equals(type)) {
                    JSONObject authorObj = module.optJSONObject("module_author");
                    if (authorObj != null) {
                        author = first(author, authorObj.optString("name", ""));
                        avatar = first(avatar, authorObj.optString("face", ""));
                        Long ts = positiveLong(authorObj.opt("pub_ts"));
                        if (ts != null) pubTs = ts;
                    }
                } else if ("MODULE_TYPE_TITLE".equals(type)) {
                    JSONObject titleObj = module.optJSONObject("module_title");
                    if (titleObj != null) title = first(title, titleObj.optString("text", ""));
                } else if ("MODULE_TYPE_STAT".equals(type)) {
                    JSONObject stat = module.optJSONObject("module_stat");
                    if (stat != null) {
                        putCount(opus, "like", stat.optJSONObject("like"));
                        putCount(opus, "reply", stat.optJSONObject("comment"));
                    }
                } else if ("MODULE_TYPE_CONTENT".equals(type)) {
                    JSONObject content = module.optJSONObject("module_content");
                    JSONArray paragraphs = content != null ? content.optJSONArray("paragraphs") : null;
                    if (paragraphs != null) {
                        for (int p = 0; p < paragraphs.length(); p++) {
                            appendParagraph(text, images, paragraphs.optJSONObject(p));
                        }
                    }
                }
            }
        }

        if (!images.isEmpty()) opus.put("images", new JSONArray(images));
        putText(opus, "title", title);
        putText(opus, "text", text.toString());
        putText(opus, "author", author);
        putText(opus, "author_avatar", avatar);
        if (pubTs != null) opus.put("published_at", pubTs.longValue());
        return opus;
    }

    private static void appendParagraph(StringBuilder text, Set<String> images, JSONObject paragraph)
        throws JSONException {
        if (paragraph == null) return;
        int type = paragraph.optInt("para_type", 0);
        if (type == 2) {
            JSONObject pic = paragraph.optJSONObject("pic");
            JSONObject image = pic != null ? pic.optJSONObject("pic") : null;
            collectPics(images, image != null ? image : pic);
            return;
        }
        if (type == 3) {
            JSONObject line = paragraph.optJSONObject("line");
            if (line != null) collectPics(images, line.optJSONObject("pic"));
            return;
        }
        if (type == 5) {
            JSONObject code = paragraph.optJSONObject("code");
            if (code != null) appendParagraphText(text, code.optString("content", ""));
            return;
        }
        if (type == 1 || type == 4) {
            String body = nodeText(paragraph.optJSONObject("text"));
            JSONObject quote = paragraph.optJSONObject("blockquote");
            if (body.isEmpty() && quote != null) {
                JSONArray children = quote.optJSONArray("children");
                if (children != null) {
                    for (int i = 0; i < children.length(); i++) {
                        JSONObject child = children.optJSONObject(i);
                        if (child != null) body = first(body, nodeText(child.optJSONObject("text")));
                    }
                }
            }
            appendParagraphText(text, body);
        }
    }

    private static void appendParagraphText(StringBuilder text, String line) {
        if (line == null || line.isEmpty()) return;
        if (text.length() > 0) text.append("\n\n");
        text.append(line);
    }

    private static void collectPics(Set<String> images, JSONObject pic) {
        if (pic == null) return;
        JSONArray pics = pic.optJSONArray("pics");
        if (pics != null) {
            for (int i = 0; i < pics.length(); i++) {
                JSONObject entry = pics.optJSONObject(i);
                if (entry != null) putText(images, entry.optString("url", ""));
            }
        }
        putText(images, pic.optString("url", ""));
    }

    private static String nodeText(JSONObject textObj) {
        if (textObj == null) return "";
        JSONArray nodes = textObj.optJSONArray("nodes");
        if (nodes == null) return "";
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.optJSONObject(i);
            if (node == null) continue;
            JSONObject word = node.optJSONObject("word");
            if (word != null) joined.append(word.optString("words", ""));
            JSONObject link = node.optJSONObject("link");
            if (link != null && link.optString("show_text", "").isEmpty()) {
                joined.append(link.optString("link", ""));
            }
        }
        return joined.toString();
    }

    /**
     * /x/v2/reply/main、/x/v2/reply（列表）与 /x/v2/reply/reply（楼中楼）。
     * 响应行里的 oid/type 决定话题；首行缺失时回退到请求参数。
     */
    static JSONObject comments(JSONObject root, String oidParam, String typeParam, boolean detail)
        throws JSONException {
        if (root == null || root.optInt("code", -1) != 0) return null;
        JSONObject data = root.optJSONObject("data");
        if (data == null) return null;

        List<JSONObject> sources = new ArrayList<>();
        if (detail) {
            JSONObject replyRoot = data.optJSONObject("root");
            if (replyRoot != null) sources.add(replyRoot);
        }
        addObjects(sources, data.optJSONArray("replies"));
        if (!detail) {
            addObjects(sources, data.optJSONArray("top_replies"));
            JSONObject top = data.optJSONObject("top");
            if (top != null) {
                // top 是 {upper, admin, vote} 外壳；每个字段为一条置顶评论或 null。
                for (String key : new String[]{"upper", "admin", "vote"}) {
                    JSONObject pinned = top.optJSONObject(key);
                    if (pinned != null && optLong(pinned, "rpid") > 0) sources.add(pinned);
                }
            }
        }

        Long oid = null;
        Long type = null;
        for (JSONObject source : sources) {
            long rowOid = optLong(source, "oid");
            long rowType = optLong(source, "type");
            if (rowOid > 0 && rowType > 0 && optLong(source, "rpid") > 0) {
                oid = rowOid;
                type = rowType;
                break;
            }
        }
        if (oid == null) oid = parseLong(oidParam);
        if (type == null) type = parseLong(typeParam);
        if (oid == null || oid <= 0 || type == null || type <= 0) return null;

        JSONArray rows = new JSONArray();
        Set<Long> ids = new LinkedHashSet<>();
        for (JSONObject source : sources) appendReply(rows, ids, source, oid, type, 0);
        if (rows.length() == 0) return null;

        JSONObject envelope = new JSONObject();
        envelope.put("kind", "comments");
        envelope.put("topic_id", oid.longValue());
        envelope.put("topic_type", type.longValue());
        envelope.put("replies", rows);
        return envelope;
    }

    private static void appendReply(
        JSONArray rows, Set<Long> ids, JSONObject reply, long oid, long type, int depth
    ) throws JSONException {
        if (reply == null || depth >= 16) return;
        if (optLong(reply, "oid") != oid || optLong(reply, "type") != type) return;
        long rpid = optLong(reply, "rpid");
        if (rpid <= 0 || !ids.add(rpid)) return;

        JSONObject content = reply.optJSONObject("content");
        JSONObject member = reply.optJSONObject("member");
        JSONObject row = new JSONObject();
        row.put("id", rpid);
        row.put("parent", optLong(reply, "parent"));
        row.put("root", optLong(reply, "root"));
        putText(row, "text", content != null ? content.optString("message", "") : "");
        if (member != null) {
            putText(row, "author", member.optString("uname", ""));
            putText(row, "author_avatar", member.optString("avatar", ""));
        }
        Long ctime = positiveLong(reply.opt("ctime"));
        if (ctime != null) row.put("published_at", ctime.longValue());
        Long like = nonNegativeLong(reply.opt("like"));
        if (like != null) row.put("like", like.longValue());
        Long rcount = nonNegativeLong(reply.opt("rcount"));
        if (rcount == null) rcount = nonNegativeLong(reply.opt("count"));
        if (rcount != null) row.put("reply", rcount.longValue());

        if (content != null) {
            JSONArray pictures = content.optJSONArray("pictures");
            JSONArray images = new JSONArray();
            if (pictures != null) {
                for (int i = 0; i < pictures.length(); i++) {
                    JSONObject picture = pictures.optJSONObject(i);
                    if (picture == null) continue;
                    String url = picture.optString("img_src", "");
                    if (!url.isEmpty()) images.put(url);
                }
            }
            if (images.length() > 0) row.put("images", images);
        }
        rows.put(row);
        appendReplies(rows, ids, reply.optJSONArray("replies"), oid, type, depth + 1);
    }

    private static void appendReplies(
        JSONArray rows, Set<Long> ids, JSONArray children, long oid, long type, int depth
    ) throws JSONException {
        if (children == null || depth >= 16) return;
        for (int i = 0; i < children.length(); i++) {
            appendReply(rows, ids, children.optJSONObject(i), oid, type, depth);
        }
    }

    private static void addObjects(List<JSONObject> out, JSONArray array) {
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item != null) out.add(item);
        }
    }

    private static void putCount(JSONObject target, String key, JSONObject stat) throws JSONException {
        if (stat == null || target.has(key)) return;
        Long count = nonNegativeLong(stat.opt("count"));
        if (count != null) target.put(key, count.longValue());
    }

    private static void putText(JSONObject target, String key, String value) throws JSONException {
        if (value != null && !value.isEmpty()) target.put(key, value);
    }

    private static void putText(Set<String> target, String value) {
        if (value != null && !value.isEmpty()) target.add(value);
    }

    private static void putFirstNumber(JSONObject target, String key, Object value) throws JSONException {
        Long number = nonNegativeLong(value);
        if (number != null) target.put(key, number.longValue());
    }

    private static Long nonNegativeLong(Object value) {
        Long parsed = toLong(value);
        return parsed != null && parsed >= 0 ? parsed : null;
    }

    private static Long positiveLong(Object value) {
        Long parsed = toLong(value);
        return parsed != null && parsed > 0 ? parsed : null;
    }

    private static long optLong(JSONObject obj, String key) {
        Long value = toLong(obj.opt(key));
        return value != null ? value : 0;
    }

    private static Long parseLong(String value) {
        if (value == null) return null;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long toLong(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) return parseLong((String) value);
        return null;
    }

    private static String first(String current, String candidate) {
        return current != null && !current.isEmpty() ? current : candidate;
    }
}
