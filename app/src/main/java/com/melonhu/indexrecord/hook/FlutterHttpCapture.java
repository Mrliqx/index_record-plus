package com.melonhu.indexrecord.hook;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;

/**
 * 将 Flutter（dart:io）连接上由 SSL_write / SSL_read 交出的明文按 HTTP/1.1 重组。
 *
 * <p>每个 TLS 连接（原生层用 SSL* 指针标识）一条状态：出站方向解析请求行与请求体，
 * 入站方向解析响应状态、响应体（Content-Length 或 chunked），再按 FIFO 与请求配对。
 * 仅对 {@link TargetFilter} 命中的请求保留响应体，其余连接只推进帧边界，不缓存正文。
 * 明文为 gzip / deflate / br 压缩时在这里解压后再交给平台 Hook。
 */
public final class FlutterHttpCapture {

    public interface TargetFilter {
        boolean isTarget(String url);
    }

    public interface Listener {
        void onResponse(String url, int status, String contentType, byte[] body);
    }

    public interface Logger {
        void log(String message);
    }

    private static final int MAX_CONNECTIONS = 64;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_CAPTURE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_DECODED_BYTES = 16 * 1024 * 1024;

    private static final int IN_HEADERS = 0;
    private static final int IN_FIXED = 1;
    private static final int IN_CHUNKED = 2;
    private static final int IN_UNTIL_CLOSE = 3;

    private final TargetFilter filter;
    private final Listener listener;
    private final Logger logger;
    private final LinkedHashMap<Long, Connection> connections =
        new LinkedHashMap<>(16, 0.75f, true);

    public FlutterHttpCapture(TargetFilter filter, Listener listener, Logger logger) {
        this.filter = filter;
        this.listener = listener;
        this.logger = logger;
    }

    public synchronized void onData(long connectionId, boolean outbound, byte[] data, int offset, int length) {
        if (data == null || length <= 0) return;
        Connection connection = connections.get(connectionId);
        if (connection == null) {
            if (connections.size() >= MAX_CONNECTIONS) {
                Long eldest = connections.keySet().iterator().next();
                connections.remove(eldest);
            }
            connection = new Connection();
            connections.put(connectionId, connection);
        }
        try {
            if (outbound) {
                processOutbound(connection, data, offset, length);
            } else {
                processInbound(connection, data, offset, length);
            }
        } catch (RuntimeException e) {
            log("HTTP 重组异常，重置连接: " + e);
            connection.dead = true;
        }
        if (connection.dead) connections.remove(connectionId);
    }

    // ---------------------------------------------------------------- outbound

    private void processOutbound(Connection c, byte[] data, int offset, int length) {
        c.out = append(c.out, c.outLen, data, offset, length);
        c.outLen += length;
        while (!c.dead) {
            if (c.outChunked != null || c.outRemaining > 0) {
                if (c.outChunked != null) {
                    int consumed = c.outChunked.consume(c.out, 0, c.outLen, null);
                    if (consumed < 0) {
                        c.dead = true;
                        return;
                    }
                    consumeOut(c, consumed);
                    if (!c.outChunked.isDone()) return;
                    c.outChunked = null;
                } else {
                    int take = (int) Math.min(c.outRemaining, c.outLen);
                    consumeOut(c, take);
                    c.outRemaining -= take;
                    if (c.outRemaining > 0) return;
                }
                continue;
            }
            int headerEnd = indexOfHeaderEnd(c.out, 0, c.outLen);
            if (headerEnd < 0) {
                if (c.outLen > MAX_HEADER_BYTES) c.dead = true;
                return;
            }
            String head = new String(c.out, 0, headerEnd, StandardCharsets.ISO_8859_1);
            consumeOut(c, headerEnd + 4);
            String[] lines = head.split("\r\n");
            String[] requestLine = lines[0].split(" ");
            if (requestLine.length < 3 || !requestLine[2].startsWith("HTTP/")) {
                c.dead = true;
                return;
            }
            String method = requestLine[0].toUpperCase(Locale.ROOT);
            if ("CONNECT".equals(method)) {
                c.dead = true;
                return;
            }
            Headers headers = Headers.parse(lines, 1);
            if (headers.has("transfer-encoding", "chunked")) {
                c.outChunked = new ChunkStream();
            } else {
                long contentLength = headers.contentLength();
                if (contentLength > 0) c.outRemaining = contentLength;
            }
            String url = absoluteUrl(requestLine[1], headers.get("host"));
            boolean target = url != null && isTarget(url);
            c.pending.addLast(new PendingRequest(method, url, target));
        }
    }

    private boolean isTarget(String url) {
        try {
            return filter.isTarget(url);
        } catch (RuntimeException e) {
            log("URL 过滤失败: " + e);
            return false;
        }
    }

    private static String absoluteUrl(String requestTarget, String host) {
        if (requestTarget == null || requestTarget.isEmpty()) return null;
        String lower = requestTarget.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) return requestTarget;
        if (host == null || host.isEmpty()) return null;
        if (!requestTarget.startsWith("/")) return null;
        return "https://" + host + requestTarget;
    }

    // ----------------------------------------------------------------- inbound

    private void processInbound(Connection c, byte[] data, int offset, int length) {
        if (c.inState == IN_UNTIL_CLOSE) return; // 无长度边界的响应不参与抓取
        c.in = append(c.in, c.inLen, data, offset, length);
        c.inLen += length;
        while (!c.dead) {
            if (c.inState == IN_HEADERS) {
                int headerEnd = indexOfHeaderEnd(c.in, 0, c.inLen);
                if (headerEnd < 0) {
                    if (c.inLen > MAX_HEADER_BYTES) c.dead = true;
                    return;
                }
                String head = new String(c.in, 0, headerEnd, StandardCharsets.ISO_8859_1);
                consumeIn(c, headerEnd + 4);
                String[] lines = head.split("\r\n");
                int status = parseStatus(lines[0]);
                if (status < 0) {
                    c.dead = true;
                    return;
                }
                if (status >= 100 && status < 200) {
                    // 101 之后不再是 HTTP/1.1 报文（如 WebSocket）；其余 1xx 是过渡响应。
                    if (status == 101) c.dead = true;
                    continue;
                }
                Headers headers = Headers.parse(lines, 1);
                c.current = c.pending.pollFirst();
                c.status = status;
                c.contentType = headers.get("content-type");
                c.encoding = headers.get("content-encoding");
                c.capture = c.current != null && c.current.target && status >= 200 && status < 300;
                c.body = c.capture ? new ByteArrayOutputStream() : null;
                boolean noBody =
                    (c.current != null && "HEAD".equals(c.current.method)) ||
                    status == 204 ||
                    status == 304;
                if (noBody) {
                    // HEAD / 204 没有响应体，交给 hook 只会得到空 body，直接跳过回调。
                    c.capture = false;
                    c.body = null;
                    finishResponse(c);
                    continue;
                }
                if (headers.has("transfer-encoding", "chunked")) {
                    c.inState = IN_CHUNKED;
                    c.inChunked = new ChunkStream();
                    continue;
                }
                long contentLength = headers.contentLength();
                if (contentLength >= 0) {
                    c.inRemaining = contentLength;
                    c.inState = IN_FIXED;
                    if (contentLength == 0) {
                        finishResponse(c);
                        continue;
                    }
                    continue;
                }
                // 没有长度也没有 chunked：只能读到连接关闭，拿不到完成时刻，放弃该响应。
                c.inState = IN_UNTIL_CLOSE;
                c.current = null;
                c.capture = false;
                c.body = null;
                c.inLen = 0;
                return;
            }
            if (c.inState == IN_FIXED) {
                int take = (int) Math.min(c.inRemaining, c.inLen);
                if (take > 0 && c.capture && acceptBody(c, take)) {
                    c.body.write(c.in, 0, take);
                }
                consumeIn(c, take);
                c.inRemaining -= take;
                if (c.inRemaining > 0) return;
                finishResponse(c);
                continue;
            }
            if (c.inState == IN_CHUNKED) {
                int consumed = c.inChunked.consume(
                    c.in, 0, c.inLen, c.capture ? c.body : null, MAX_CAPTURE_BYTES
                );
                if (consumed < 0) {
                    c.dead = true;
                    return;
                }
                consumeIn(c, consumed);
                if (!c.inChunked.isDone()) return;
                if (c.inChunked.overflowed && c.capture) {
                    log("分块响应体超过抓取上限，丢弃: " + c.current.url);
                    c.capture = false;
                    c.body = null;
                }
                finishResponse(c);
                continue;
            }
            return;
        }
    }

    private boolean acceptBody(Connection c, int incoming) {
        if (c.body.size() + incoming > MAX_CAPTURE_BYTES) {
            // 超过上限：本响应不再抓取，但仍把帧读完，保持连接同步。
            log("响应体超过抓取上限，丢弃: " + c.current.url);
            c.capture = false;
            c.body = null;
            return false;
        }
        return true;
    }

    private void finishResponse(Connection c) {
        byte[] decoded = null;
        if (c.capture && c.body != null) {
            byte[] raw = c.body.toByteArray();
            try {
                decoded = decodeBody(raw, c.encoding);
            } catch (IOException | RuntimeException e) {
                log("解压响应失败 (" + c.encoding + "): " + c.current.url + " " + e);
            }
            if (decoded != null) {
                try {
                    listener.onResponse(c.current.url, c.status, c.contentType, decoded);
                } catch (Throwable t) {
                    log("响应回调失败: " + t);
                }
            }
        }
        c.resetResponse();
    }

    static byte[] decodeBody(byte[] raw, String contentEncoding) throws IOException {
        if (contentEncoding == null || contentEncoding.isEmpty()) return raw;
        String[] encodings = contentEncoding.split(",");
        byte[] current = raw;
        for (int i = encodings.length - 1; i >= 0; i--) {
            String encoding = encodings[i].trim().toLowerCase(Locale.ROOT);
            if (encoding.isEmpty() || encoding.equals("identity")) continue;
            byte[] decoded;
            if (encoding.equals("gzip") || encoding.equals("x-gzip")) {
                decoded = readLimited(new java.util.zip.GZIPInputStream(new ByteArrayInputStream(current)));
            } else if (encoding.equals("deflate")) {
                decoded = readLimited(new java.util.zip.InflaterInputStream(new ByteArrayInputStream(current)));
            } else if (encoding.equals("br")) {
                decoded = readLimited(new org.brotli.dec.BrotliInputStream(new ByteArrayInputStream(current)));
            } else {
                throw new IOException("Unsupported content-encoding " + encoding);
            }
            current = decoded;
        }
        return current;
    }

    private static byte[] readLimited(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (out.size() + count > MAX_DECODED_BYTES) throw new IOException("decoded body too large");
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }
    }

    // ------------------------------------------------------------------ utils

    private static int parseStatus(String statusLine) {
        String[] parts = statusLine.split(" ");
        if (parts.length < 2 || !parts[0].startsWith("HTTP/")) return -1;
        try {
            return Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int indexOfHeaderEnd(byte[] buf, int from, int len) {
        for (int i = from; i + 3 < len; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static byte[] append(byte[] buf, int len, byte[] data, int offset, int length) {
        if (len + length > buf.length) {
            byte[] grown = new byte[Math.max(buf.length * 2, len + length)];
            System.arraycopy(buf, 0, grown, 0, len);
            buf = grown;
        }
        System.arraycopy(data, offset, buf, len, length);
        return buf;
    }

    private static void consumeOut(Connection c, int count) {
        if (count <= 0) return;
        int remaining = c.outLen - count;
        if (remaining > 0) System.arraycopy(c.out, count, c.out, 0, remaining);
        c.outLen = remaining;
        if (c.outLen == 0 && c.out.length > 64 * 1024) c.out = new byte[0];
    }

    private static void consumeIn(Connection c, int count) {
        if (count <= 0) return;
        int remaining = c.inLen - count;
        if (remaining > 0) System.arraycopy(c.in, count, c.in, 0, remaining);
        c.inLen = remaining;
        if (c.inLen == 0 && c.in.length > 64 * 1024) c.in = new byte[0];
    }

    private void log(String message) {
        if (logger != null) logger.log(message);
    }

    // ------------------------------------------------------------------ model

    private static final class Connection {
        byte[] out = new byte[0];
        int outLen = 0;
        long outRemaining = 0;
        ChunkStream outChunked = null;
        final Deque<PendingRequest> pending = new ArrayDeque<>();

        byte[] in = new byte[0];
        int inLen = 0;
        int inState = IN_HEADERS;
        long inRemaining = 0;
        ChunkStream inChunked = null;
        PendingRequest current = null;
        int status = 0;
        boolean capture = false;
        String contentType = null;
        String encoding = null;
        ByteArrayOutputStream body = null;
        boolean dead = false;

        void resetResponse() {
            inState = IN_HEADERS;
            inRemaining = 0;
            inChunked = null;
            current = null;
            status = 0;
            capture = false;
            contentType = null;
            encoding = null;
            body = null;
        }
    }

    private static final class PendingRequest {
        final String method;
        final String url;
        final boolean target;

        PendingRequest(String method, String url, boolean target) {
            this.method = method;
            this.url = url;
            this.target = target;
        }
    }

    private static final class Headers {
        private final String[][] entries;

        private Headers(String[][] entries) {
            this.entries = entries;
        }

        static Headers parse(String[] lines, int start) {
            String[][] entries = new String[Math.max(0, (lines.length - start) * 2)][];
            int count = 0;
            for (int i = start; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon <= 0) continue;
                entries[count++] = new String[]{
                    lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    lines[i].substring(colon + 1).trim()
                };
            }
            String[][] trimmed = new String[count][];
            System.arraycopy(entries, 0, trimmed, 0, count);
            return new Headers(trimmed);
        }

        String get(String name) {
            for (String[] entry : entries) {
                if (entry[0].equals(name)) return entry[1];
            }
            return null;
        }

        boolean has(String name, String token) {
            String value = get(name);
            return value != null && value.toLowerCase(Locale.ROOT).contains(token);
        }

        long contentLength() {
            String value = get("content-length");
            if (value == null) return -1;
            try {
                long length = Long.parseLong(value.trim());
                return length >= 0 ? length : -1;
            } catch (NumberFormatException e) {
                return -1;
            }
        }
    }

    /** 流式 chunked 解码器：不完整输入返回已消费字节数，协议错误返回 -1。 */
    static final class ChunkStream {
        private static final int SIZE = 0;
        private static final int DATA = 1;
        private static final int DATA_CRLF = 2;
        private static final int TRAILERS = 3;
        private static final int DONE = 4;

        private int state = SIZE;
        private long remaining = 0;
        boolean overflowed = false;

        boolean isDone() {
            return state == DONE;
        }

        int consume(byte[] buf, int offset, int length, ByteArrayOutputStream out) {
            return consume(buf, offset, length, out, Integer.MAX_VALUE);
        }

        int consume(byte[] buf, int offset, int length, ByteArrayOutputStream out, int maxCapture) {
            int pos = offset;
            int end = offset + length;
            while (pos < end) {
                if (state == SIZE) {
                    int lineEnd = indexOfCrlf(buf, pos, end);
                    if (lineEnd < 0) {
                        return pos - offset;
                    }
                    String line = new String(buf, pos, lineEnd - pos, StandardCharsets.ISO_8859_1);
                    int semicolon = line.indexOf(';');
                    if (semicolon >= 0) line = line.substring(0, semicolon);
                    long size;
                    try {
                        size = Long.parseLong(line.trim(), 16);
                    } catch (NumberFormatException e) {
                        return -1;
                    }
                    if (size < 0) return -1;
                    pos = lineEnd + 2;
                    if (size == 0) {
                        state = TRAILERS;
                    } else {
                        remaining = size;
                        state = DATA;
                    }
                } else if (state == DATA) {
                    int take = (int) Math.min(remaining, end - pos);
                    if (take > 0) {
                        if (out != null && !overflowed) {
                            if (out.size() + take > maxCapture) {
                                overflowed = true;
                            } else {
                                out.write(buf, pos, take);
                            }
                        }
                        pos += take;
                        remaining -= take;
                    }
                    if (remaining == 0) state = DATA_CRLF;
                    if (pos >= end) return pos - offset;
                } else if (state == DATA_CRLF) {
                    if (end - pos < 2) return pos - offset;
                    if (buf[pos] != '\r' || buf[pos + 1] != '\n') return -1;
                    pos += 2;
                    state = SIZE;
                } else if (state == TRAILERS) {
                    // trailer 段以空行结束；逐行跳过。
                    if (end - pos >= 2 && buf[pos] == '\r' && buf[pos + 1] == '\n') {
                        pos += 2;
                        state = DONE;
                        return pos - offset;
                    }
                    int lineEnd = indexOfCrlf(buf, pos, end);
                    if (lineEnd < 0) return pos - offset;
                    pos = lineEnd + 2;
                } else {
                    return pos - offset;
                }
            }
            return pos - offset;
        }

        private static int indexOfCrlf(byte[] buf, int from, int end) {
            for (int i = from; i + 1 < end; i++) {
                if (buf[i] == '\r' && buf[i + 1] == '\n') return i;
            }
            return -1;
        }
    }
}
