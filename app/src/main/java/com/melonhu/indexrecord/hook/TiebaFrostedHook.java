package com.melonhu.indexrecord.hook;

import android.app.Application;
import android.os.Build;
import com.melonhu.indexrecord.sync.HookCaptureClient;
import java.net.URI;
import java.util.Locale;

/**
 * TiebaFrosted（Flutter, dio）适配。
 *
 * <p>它与 TiebaLite / 官方客户端使用同一套贴吧 Protobuf 协议（/c/f/pb/page、
 * /c/f/pb/floor、/c/f/pb/list，信封为 {1: error, 2: data}），因此这里只负责从
 * {@link FlutterSslHook} 取回原始响应字节并按原 URL 入队；RawPayloadCodec 会为
 * tieba 平台做 base64 封装，TiebaParser / TiebaProto 直接复用。
 */
public final class TiebaFrostedHook implements PlatformHook {

    public static final String HOST_APP = "com.tiebafrosted.app";
    private static final int MAX_BYTES = 16 * 1024 * 1024;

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
            TiebaFrostedHook::isTargetUrl,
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
            context.log("Skipped oversized tieba " + endpoint + ": " + body.length);
            return;
        }
        byte[] payload = body.clone();
        long capturedAt = System.currentTimeMillis();
        context.getExecutor().submit(() -> {
            try {
                HookCaptureClient enqueueClient = context.getCaptureClient();
                if (enqueueClient == null) return;
                enqueueClient.enqueue(url, payload, "application/x-protobuf", HOST_APP, capturedAt);
                context.log("TiebaFrosted captured " + endpoint + " protobuf: " + payload.length + " bytes");
                enqueueClient.sync();
            } catch (Exception e) {
                context.log("TiebaFrosted capture failed: " + endpoint, e);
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
            if (!lowerHost.equals("tiebac.baidu.com") && !lowerHost.equals("tieba.baidu.com")) {
                return null;
            }
            String path = uri.getPath();
            if (path == null) return null;
            switch (path) {
                case "/c/f/pb/page":
                    return "page";
                case "/c/f/pb/floor":
                    return "floor";
                case "/c/f/pb/list":
                    return "list";
                default:
                    return null;
            }
        } catch (RuntimeException e) {
            return null;
        }
    }
}
