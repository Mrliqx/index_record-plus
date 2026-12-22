package com.melonhu.indexrecord.hook;

import android.content.pm.ApplicationInfo;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Flutter 宿主进程的抓包入口。
 *
 * <p>模块 APK 自带 libflutter_ssl_capture.so（Dobby 内联 hook libflutter.so 里的
 * BoringSSL SSL_read / SSL_write）。原生层把每个 TLS 连接的明文片段回调到
 * {@link #onNativeSslData(long, boolean, byte[])}，这里投递到独立线程做 HTTP/1.1
 * 重组，再交给具体平台的 {@link FlutterHttpCapture.Listener}。
 *
 * <p>原生库通过 {@code getModuleApplicationInfo().nativeLibraryDir} 加载，即模块自身
 * 的安装目录；模块使用 useLegacyPackaging，.so 会被解压到该目录。
 */
public final class FlutterSslHook {

    private static final String TAG = "IndexRecordFlutterSsl: ";
    private static final String LIBRARY = "libflutter_ssl_capture.so";

    private static final ExecutorService PARSER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "index-record-flutter-http");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile FlutterHttpCapture capture;
    private static volatile HookContext moduleContext;

    private FlutterSslHook() {}

    public static synchronized void start(
        HookContext context,
        FlutterHttpCapture.TargetFilter filter,
        FlutterHttpCapture.Listener listener
    ) {
        moduleContext = context;
        capture = new FlutterHttpCapture(
            filter,
            (url, status, contentType, body) -> {
                try {
                    listener.onResponse(url, status, contentType, body);
                } catch (Throwable t) {
                    log(context, "response listener failed", t);
                }
            },
            message -> log(context, message, null)
        );
        if (!loadNative(context)) return;
        try {
            if (!nativeStart(context.getTag())) {
                log(context, "nativeStart returned false", null);
            }
        } catch (Throwable t) {
            log(context, "nativeStart failed", t);
        }
    }

    private static boolean loadNative(HookContext context) {
        ApplicationInfo moduleInfo;
        try {
            moduleInfo = context.getXposed().getModuleApplicationInfo();
        } catch (Throwable t) {
            log(context, "getModuleApplicationInfo failed", t);
            return false;
        }
        if (moduleInfo == null || moduleInfo.nativeLibraryDir == null) {
            log(context, "module nativeLibraryDir unavailable", null);
            return false;
        }
        File library = new File(moduleInfo.nativeLibraryDir, LIBRARY);
        if (!library.isFile()) {
            log(context, "native library missing: " + library, null);
            return false;
        }
        try {
            System.load(library.getAbsolutePath());
            context.log(TAG + "loaded " + library);
            return true;
        } catch (Throwable t) {
            log(context, "System.load failed: " + library, t);
            return false;
        }
    }

    /** 原生 dispatcher 线程回调；只做投递，不做解析，避免拖住 SSL 读写线程。 */
    public static void onNativeSslData(long connection, boolean outbound, byte[] data) {
        FlutterHttpCapture current = capture;
        if (current == null || data == null || data.length == 0) return;
        try {
            PARSER.execute(() -> current.onData(connection, outbound, data, 0, data.length));
        } catch (Throwable t) {
            HookContext context = moduleContext;
            if (context != null) log(context, "parser dispatch failed", t);
        }
    }

    private static void log(HookContext context, String message, Throwable error) {
        if (context == null) return;
        if (error != null) {
            context.log(TAG + message, error);
        } else {
            context.log(TAG + message);
        }
    }

    private static native boolean nativeStart(String tag);
}
