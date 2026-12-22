// Flutter TLS 明文抓取：在宿主进程内 hook libflutter.so 静态链接的 BoringSSL。
//
// Flutter 的 dart:io HttpClient 不走 OkHttp/Java 网络栈，而是用 libflutter.so 内
// 静态编译、符号被 strip 的 BoringSSL 直接收发 TLS。这里按 libflutter.so 的 GNU
// build-id 查表得到 SSL_read / SSL_write 的 RVA（用 BoringSSL ssl_lib.cc 中
// OPENSSL_PUT_ERROR 的行号立即数离线锚定，见 flutter_ssl_offsets.h），
// 用 Dobby 内联 hook 后在回调里把明文交给 Java 侧做 HTTP/1.1 重组。
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <link.h>
#include <pthread.h>
#include <unistd.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

#include "dobby.h"
#include "flutter_ssl_offsets.h"

#define LOG_TAG "IndexRecordFlutterSsl"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char *kFlutterLibSuffix = "libflutter.so";
constexpr int kPollIntervalUs = 100 * 1000;
constexpr int kMaxPollAttempts = 600;  // 60s
constexpr size_t kMaxQueuedBytes = 32 * 1024 * 1024;
constexpr const char *kCallbackClass = "com/melonhu/indexrecord/hook/FlutterSslHook";
constexpr const char *kCallbackMethod = "onNativeSslData";
constexpr const char *kCallbackSignature = "(JZ[B)V";

typedef int (*SslReadFn)(void *ssl, void *buf, int num);
typedef int (*SslWriteFn)(void *ssl, const void *buf, int num);

SslReadFn g_origSslRead = nullptr;
SslWriteFn g_origSslWrite = nullptr;

JavaVM *g_vm = nullptr;
jclass g_callbackClass = nullptr;
jmethodID g_callbackMethod = nullptr;

std::mutex g_queueMutex;
std::condition_variable g_queueCv;
std::deque<std::vector<uint8_t>> g_queue;
std::deque<uintptr_t> g_queueConn;
std::deque<bool> g_queueOutbound;
size_t g_queuedBytes = 0;

std::atomic<bool> g_started{false};

std::string toHex(const uint8_t *bytes, size_t size) {
    static const char kDigits[] = "0123456789abcdef";
    std::string out;
    out.reserve(size * 2);
    for (size_t i = 0; i < size; i++) {
        out.push_back(kDigits[bytes[i] >> 4]);
        out.push_back(kDigits[bytes[i] & 0x0F]);
    }
    return out;
}

struct FlutterModule {
    uintptr_t base = 0;
    std::string path;
    const ElfW(Phdr) *phdr = nullptr;
    size_t phnum = 0;
};

int findFlutterCallback(struct dl_phdr_info *info, size_t, void *data) {
    auto *out = static_cast<FlutterModule *>(data);
    if (info->dlpi_name == nullptr) return 0;
    const size_t nameLen = strlen(info->dlpi_name);
    const size_t suffixLen = strlen(kFlutterLibSuffix);
    if (nameLen < suffixLen) return 0;
    if (strcmp(info->dlpi_name + nameLen - suffixLen, kFlutterLibSuffix) != 0) return 0;
    out->base = static_cast<uintptr_t>(info->dlpi_addr);
    out->path = info->dlpi_name;
    out->phdr = info->dlpi_phdr;
    out->phnum = static_cast<size_t>(info->dlpi_phnum);
    return 1;
}

bool findFlutterModule(FlutterModule &out) {
    return dl_iterate_phdr(findFlutterCallback, &out) != 0;
}

// 从内存中的 PT_NOTE 读出 GNU build-id，用来匹配离线求得的函数偏移表。
std::string readBuildId(const FlutterModule &module) {
    if (module.phdr == nullptr || module.base == 0) return "";
    for (size_t i = 0; i < module.phnum; i++) {
        const ElfW(Phdr) &ph = module.phdr[i];
        if (ph.p_type != PT_NOTE) continue;
        const uint8_t *note = reinterpret_cast<const uint8_t *>(module.base + ph.p_vaddr);
        size_t pos = 0;
        while (pos + sizeof(ElfW(Nhdr)) <= ph.p_memsz) {
            ElfW(Nhdr) nh{};
            memcpy(&nh, note + pos, sizeof(nh));
            pos += sizeof(nh);
            const size_t nameSize = (nh.n_namesz + 3) & ~static_cast<size_t>(3);
            const size_t descSize = (nh.n_descsz + 3) & ~static_cast<size_t>(3);
            if (pos + nameSize + descSize > ph.p_memsz) break;
            const char *name = reinterpret_cast<const char *>(note + pos);
            const uint8_t *desc = note + pos + nameSize;
            if (nh.n_type == NT_GNU_BUILD_ID && nh.n_namesz >= 3 &&
                memcmp(name, "GNU", 3) == 0 && nh.n_descsz > 0) {
                return toHex(desc, nh.n_descsz);
            }
            pos += nameSize + descSize;
        }
    }
    return "";
}

bool lookupOffsets(const std::string &buildId, size_t &sslRead, size_t &sslWrite) {
    for (const FlutterBuildOffsets &entry : kFlutterBuilds) {
        if (buildId == entry.buildId) {
            sslRead = entry.sslRead;
            sslWrite = entry.sslWrite;
            return sslRead != 0 && sslWrite != 0;
        }
    }
    return false;
}

void enqueueChunk(uintptr_t ssl, bool outbound, const void *buf, int len) {
    if (len <= 0) return;
    std::lock_guard<std::mutex> lock(g_queueMutex);
    if (g_queuedBytes + static_cast<size_t>(len) > kMaxQueuedBytes) return;
    std::vector<uint8_t> chunk(static_cast<const uint8_t *>(buf),
                               static_cast<const uint8_t *>(buf) + len);
    g_queuedBytes += chunk.size();
    g_queueConn.push_back(ssl);
    g_queueOutbound.push_back(outbound);
    g_queue.push_back(std::move(chunk));
    g_queueCv.notify_one();
}

void *dispatcherMain(void *) {
    JNIEnv *env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
        LOGE("dispatcher: AttachCurrentThread failed");
        return nullptr;
    }
    for (;;) {
        uintptr_t ssl = 0;
        bool outbound = false;
        std::vector<uint8_t> chunk;
        {
            std::unique_lock<std::mutex> lock(g_queueMutex);
            g_queueCv.wait(lock, [] { return !g_queue.empty(); });
            ssl = g_queueConn.front();
            outbound = g_queueOutbound.front();
            chunk = std::move(g_queue.front());
            g_queue.pop_front();
            g_queueConn.pop_front();
            g_queueOutbound.pop_front();
            g_queuedBytes -= chunk.size();
        }
        if (g_callbackClass == nullptr || g_callbackMethod == nullptr) continue;
        jbyteArray payload = env->NewByteArray(static_cast<jsize>(chunk.size()));
        if (payload == nullptr) {
            env->ExceptionClear();
            continue;
        }
        env->SetByteArrayRegion(payload, 0, static_cast<jsize>(chunk.size()),
                                reinterpret_cast<const jbyte *>(chunk.data()));
        env->CallStaticVoidMethod(g_callbackClass, g_callbackMethod,
                                  static_cast<jlong>(ssl),
                                  static_cast<jboolean>(outbound), payload);
        env->DeleteLocalRef(payload);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }
    return nullptr;
}

int hookSslWrite(void *ssl, const void *buf, int num) {
    const int ret = g_origSslWrite(ssl, buf, num);
    if (ret > 0) enqueueChunk(reinterpret_cast<uintptr_t>(ssl), true, buf, ret);
    return ret;
}

int hookSslRead(void *ssl, void *buf, int num) {
    const int ret = g_origSslRead(ssl, buf, num);
    if (ret > 0) enqueueChunk(reinterpret_cast<uintptr_t>(ssl), false, buf, ret);
    return ret;
}

void *monitorMain(void *) {
    FlutterModule module;
    bool loaded = false;
    for (int attempt = 0; attempt < kMaxPollAttempts; attempt++) {
        if (findFlutterModule(module)) {
            loaded = true;
            break;
        }
        usleep(kPollIntervalUs);
    }
    if (!loaded) {
        LOGW("libflutter.so not loaded after timeout");
        return nullptr;
    }
    const std::string buildId = readBuildId(module);
    size_t sslRead = 0;
    size_t sslWrite = 0;
    if (buildId.empty() || !lookupOffsets(buildId, sslRead, sslWrite)) {
        LOGW("unsupported libflutter.so build: %s (%s)", buildId.c_str(), module.path.c_str());
        return nullptr;
    }
    LOGI("libflutter.so base=0x%zx build=%s ssl_read=0x%zx ssl_write=0x%zx",
         static_cast<size_t>(module.base), buildId.c_str(), sslRead, sslWrite);

    void *volatile readAddr = reinterpret_cast<void *>(module.base + sslRead);
    void *volatile writeAddr = reinterpret_cast<void *>(module.base + sslWrite);
    const int readRc = DobbyHook(readAddr, reinterpret_cast<dobby_dummy_func_t>(hookSslRead),
                                 reinterpret_cast<dobby_dummy_func_t *>(&g_origSslRead));
    const int writeRc = DobbyHook(writeAddr, reinterpret_cast<dobby_dummy_func_t>(hookSslWrite),
                                  reinterpret_cast<dobby_dummy_func_t *>(&g_origSslWrite));
    LOGI("DobbyHook result: read=%d write=%d", readRc, writeRc);
    return nullptr;
}

jboolean nativeStart(JNIEnv *, jclass, jstring) {
    if (g_started.exchange(true)) return JNI_TRUE;
    pthread_t dispatcher;
    if (pthread_create(&dispatcher, nullptr, dispatcherMain, nullptr) != 0) {
        LOGE("cannot start dispatcher thread");
        g_started = false;
        return JNI_FALSE;
    }
    pthread_detach(dispatcher);
    pthread_t monitor;
    if (pthread_create(&monitor, nullptr, monitorMain, nullptr) != 0) {
        LOGE("cannot start monitor thread");
        return JNI_FALSE;
    }
    pthread_detach(monitor);
    return JNI_TRUE;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    jclass callback = env->FindClass(kCallbackClass);
    if (callback == nullptr) {
        env->ExceptionClear();
        LOGE("callback class not found: %s", kCallbackClass);
        return JNI_ERR;
    }
    g_callbackClass = reinterpret_cast<jclass>(env->NewGlobalRef(callback));
    env->DeleteLocalRef(callback);
    g_callbackMethod = env->GetStaticMethodID(g_callbackClass, kCallbackMethod, kCallbackSignature);
    if (g_callbackMethod == nullptr) {
        env->ExceptionClear();
        LOGE("callback method not found");
        return JNI_ERR;
    }

    jclass self = env->FindClass(kCallbackClass);
    if (self == nullptr) {
        env->ExceptionClear();
        return JNI_ERR;
    }
    JNINativeMethod methods[] = {
        {const_cast<char *>("nativeStart"), const_cast<char *>("(Ljava/lang/String;)Z"),
         reinterpret_cast<void *>(nativeStart)},
    };
    if (env->RegisterNatives(self, methods, 1) != JNI_OK) {
        env->ExceptionClear();
        LOGE("RegisterNatives failed");
        return JNI_ERR;
    }
    env->DeleteLocalRef(self);
    return JNI_VERSION_1_6;
}
