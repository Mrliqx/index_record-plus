package com.melonhu.indexrecord.hook;

import android.app.Application;
import android.os.Build;
import com.melonhu.indexrecord.sync.HookCaptureClient;
import java.net.URI;
import java.util.Locale;

/**
 * Hobo（Flutter 微博客户端）适配。
 *
 * <p>网络层是 Dart 的 dio / HttpClient，明文由 {@link FlutterSslHook} 从 libflutter.so 的
 * BoringSSL 取出并重组为 HTTP/1.1 报文。Hobo 读取的 m.weibo.cn / weibo.com 接口（详情
 * statuses/show、评论 hotflow / hotFlowChild / api/comments/show、桌面端
 * ajax/statuses/buildComments 等）与 WeiboParser 已支持的微博 JSON 结构一致，这里只做
 * 路径筛选并把原始响应字节按原 URL 入队，由 WeiboParser 统一解析。
 */
public final class HoboHook implements PlatformHook {

    public static final String HOST_APP = "com.hobo.app";
    private static final int MAX_BYTES = 5 * 1024 * 1024;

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
            HoboHook::isTargetUrl,
            (url, status, contentType, body) -> handle(context, url, body)
        );
    }

    private void handle(HookContext context, String url, byte[] body) {
        String endpoint = endpoint(url);
        if (endpoint == null) return;
        HookCaptureClient client = context.getCaptureClient();
        if (client == null) return;
        client.countHit();
        if (body == null || body.length == 0) {
            client.countRejectedEmptyBody();
            return;
        }
        if (body.length > MAX_BYTES) {
            context.log("Skipped oversized weibo " + endpoint + ": " + body.length);
            client.countRejectedEmptyBody();
            return;
        }
        byte[] payload = body.clone();
        long capturedAt = System.currentTimeMillis();
        context.getExecutor().submit(() -> {
            try {
                HookCaptureClient enqueueClient = context.getCaptureClient();
                if (enqueueClient == null) return;
                enqueueClient.enqueue(url, payload, "application/json; charset=utf-8", HOST_APP, capturedAt);
                context.log("Hobo captured " + endpoint + " (" + payload.length + " bytes)");
                enqueueClient.sync();
            } catch (Exception e) {
                context.log("Hobo capture failed: " + endpoint, e);
            }
        });
    }

    public static boolean isTargetUrl(String url) {
        return endpoint(url) != null;
    }

    private static String endpoint(String url) {
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if (scheme == null || !scheme.equalsIgnoreCase("https") && !scheme.equalsIgnoreCase("http")) {
                return null;
            }
            String host = uri.getHost();
            if (host == null) return null;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if (!lowerHost.equals("m.weibo.cn") && !lowerHost.equals("weibo.com") && !lowerHost.equals("www.weibo.com")) {
                return null;
            }
            String path = uri.getPath();
            if (path == null) return null;
            switch (path) {
                case "/statuses/show":
                    return "statuses/show";
                case "/ajax/statuses/show":
                    return "ajax/statuses/show";
                case "/comments/hotflow":
                    return "comments/hotflow";
                case "/comments/hotFlowChild":
                    return "comments/hotFlowChild";
                case "/api/comments/show":
                    return "api/comments/show";
                case "/ajax/statuses/buildComments":
                    return "ajax/statuses/buildComments";
                case "/api/container/getIndex":
                    return "container/getIndex";
                case "/ajax/feed/groupstimeline":
                    return "ajax/feed/groupstimeline";
                default:
                    return null;
            }
        } catch (RuntimeException e) {
            return null;
        }
    }
}
