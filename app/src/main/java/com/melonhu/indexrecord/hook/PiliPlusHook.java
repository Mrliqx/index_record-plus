package com.melonhu.indexrecord.hook;

import android.app.Application;
import android.os.Build;
import com.melonhu.indexrecord.sync.HookCaptureClient;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONObject;

/**
 * PiliPlus（Flutter, dio）适配。明文由 {@link FlutterSslHook} 从 libflutter.so 的
 * BoringSSL 取出并重组为 HTTP/1.1 报文，这里只挑选 B 站接口并投影成官方客户端
 * Hook 使用的归一化信封：视频/动态详情是 api.bilibili.com 的 JSON 接口，评论是
 * app.bilibili.com 上的 gRPC（HTTP/1.1 + protobuf）。
 */
public final class PiliPlusHook implements PlatformHook {

    public static final String HOST_APP = "com.example.piliplus";
    private static final String API_HOST = "api.bilibili.com";
    private static final String GRPC_HOST = "app.bilibili.com";
    private static final String REPLY_SERVICE = "/bilibili.main.community.reply.v1.Reply/";
    private static final String REPLY_CAPTURE_BASE =
        "https://grpc.biliapi.net/bilibili.main.community.reply.v1.Reply/";
    private static final String OPUS_CAPTURE =
        "https://grpc.biliapi.net/bilibili.app.dynamic.v2.Opus/OpusDetail";
    private static final String VIDEO_CAPTURE =
        "https://grpc.biliapi.net/bilibili.app.viewunite.v1.View/View";

    private enum Route {
        VIDEO(VIDEO_CAPTURE, null),
        OPUS(OPUS_CAPTURE, null),
        COMMENTS_MAIN(REPLY_CAPTURE_BASE + "MainList", null),
        COMMENTS_DETAIL(REPLY_CAPTURE_BASE + "DetailList", null),
        GRPC_MAIN(REPLY_CAPTURE_BASE + "MainList", "MainList"),
        GRPC_DETAIL(REPLY_CAPTURE_BASE + "DetailList", "DetailList"),
        GRPC_DIALOG(REPLY_CAPTURE_BASE + "DetailList", "DialogList");

        final String captureUrl;
        final String grpcMethod;

        Route(String captureUrl, String grpcMethod) {
            this.captureUrl = captureUrl;
            this.grpcMethod = grpcMethod;
        }
    }

    @Override
    public void init(HookContext context, ClassLoader classLoader) {
        if (Build.VERSION.SDK_INT >= 28 && !HOST_APP.equals(Application.getProcessName())) {
            return;
        }
        context.onApplicationAttach(attached -> start(context));
    }

    private void start(HookContext context) {
        FlutterSslHook.start(
            context,
            url -> route(url) != null,
            (url, status, contentType, body) -> handle(context, url, body)
        );
    }

    private void handle(HookContext context, String url, byte[] body) {
        Route route = route(url);
        if (route == null) return;
        HookCaptureClient client = context.getCaptureClient();
        if (client == null) return;
        JSONObject projected;
        try {
            if (route.grpcMethod != null) {
                projected = PiliPlusReplyProto.comments(route.grpcMethod, body);
            } else {
                JSONObject root = new JSONObject(new String(body, StandardCharsets.UTF_8));
                Map<String, String> query = queryParams(url);
                switch (route) {
                    case VIDEO:
                        projected = PiliPlusProjection.video(root);
                        break;
                    case OPUS:
                        projected = PiliPlusProjection.opus(root);
                        break;
                    case COMMENTS_DETAIL:
                        projected = PiliPlusProjection.comments(
                            root, query.get("oid"), query.get("type"), true
                        );
                        break;
                    default:
                        projected = PiliPlusProjection.comments(
                            root, query.get("oid"), query.get("type"), false
                        );
                        break;
                }
            }
        } catch (Exception e) {
            context.log("PiliPlus projection failed: " + route + " " + url, e);
            return;
        }
        client.countHit();
        if (projected == null) {
            client.countRejectedEmptyBody();
            return;
        }
        byte[] payload = projected.toString().getBytes(StandardCharsets.UTF_8);
        long capturedAt = System.currentTimeMillis();
        context.getExecutor().submit(() -> {
            try {
                HookCaptureClient enqueueClient = context.getCaptureClient();
                if (enqueueClient == null) return;
                enqueueClient.enqueue(route.captureUrl, payload, "application/json", HOST_APP, capturedAt);
                context.log("PiliPlus captured " + route + " (" + payload.length + " bytes)");
                enqueueClient.sync();
            } catch (Exception e) {
                context.log("PiliPlus capture failed: " + route, e);
            }
        });
    }

    static Route route(String url) {
        String path = path(url);
        if (path == null) return null;
        String host = host(url);
        if (GRPC_HOST.equals(host)) {
            if (!path.startsWith(REPLY_SERVICE)) return null;
            switch (path.substring(REPLY_SERVICE.length())) {
                case "MainList":
                    return Route.GRPC_MAIN;
                case "DetailList":
                    return Route.GRPC_DETAIL;
                case "DialogList":
                    return Route.GRPC_DIALOG;
                default:
                    return null;
            }
        }
        if (!API_HOST.equals(host)) return null;
        switch (path) {
            case "/x/web-interface/wbi/view":
            case "/x/web-interface/view":
                return Route.VIDEO;
            case "/x/polymer/web-dynamic/v1/opus/detail":
                return Route.OPUS;
            case "/x/v2/reply/main":
            case "/x/v2/reply":
                return Route.COMMENTS_MAIN;
            case "/x/v2/reply/reply":
                return Route.COMMENTS_DETAIL;
            default:
                return null;
        }
    }

    static boolean isTargetUrl(String url) {
        return route(url) != null;
    }

    private static String host(String url) {
        try {
            String host = URI.create(url).getHost();
            return host != null ? host.toLowerCase(Locale.ROOT) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String path(String url) {
        try {
            URI uri = URI.create(url);
            return uri.getScheme() != null && uri.getHost() != null ? uri.getPath() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, String> queryParams(String url) {
        Map<String, String> params = new HashMap<>();
        try {
            String query = URI.create(url).getRawQuery();
            if (query == null) return params;
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) continue;
                int equals = pair.indexOf('=');
                String key = equals >= 0 ? pair.substring(0, equals) : pair;
                String value = equals >= 0 ? pair.substring(equals + 1) : "";
                params.put(
                    URLDecoder.decode(key, "UTF-8"),
                    URLDecoder.decode(value, "UTF-8")
                );
            }
        } catch (RuntimeException | java.io.UnsupportedEncodingException ignored) {}
        return params;
    }
}
