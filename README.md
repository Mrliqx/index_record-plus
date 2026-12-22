<div align="center">
  <img alt="小茵记录" src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" height="108">
  <h1>小茵记录 · Index Record</h1>
  <p>
    <a href="LICENSE"><img alt="GPL-3.0" src="https://img.shields.io/github/license/Mrliqx/index_record-plus"></a>
    <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84">
    <img alt="LibXposed API 102" src="https://img.shields.io/badge/LibXposed-API%20102-green">
    <img alt="Flutter clients" src="https://img.shields.io/badge/Flutter-PiliPlus%20%7C%20TiebaFrosted%20%7C%20Hobo-54C5F8">
  </p>
</div>

小茵记录是一个基于 LSPosed（LibXposed API 102）的 Android 内容归档工具。模块在所选应用进程内筛选网络响应，把帖子、回答、博文和评论写入本地队列；小茵客户端负责离线阅读、全文检索、图片 OCR 和向量检索。

本仓库基于 [pixelbrook-lab/index_record](https://github.com/pixelbrook-lab/index_record) 的 `feat/custom-enhancements` 分支（已包含小红书、Stage1st、知乎回答分享、NAS 服务等定制功能），在此基础上**新增了三个 Flutter 客户端的适配**：

| 应用 | 包名 | 适配版本 | 对应平台 | 收录内容 |
| --- | --- | --- | --- | --- |
| PiliPlus | `com.example.piliplus` | 2.2.1（Flutter 3.50.3） | 哔哩哔哩 | 视频详情、图文动态、评论区（主评论、置顶、楼中楼、配图） |
| TiebaFrosted | `com.tiebafrosted.app` | 1.6.0 | 百度贴吧 | 主帖、楼层、楼中楼 |
| Hobo | `com.hobo.app` | 1.21.0 | 微博 | 博文详情、评论与楼中楼；PUSH 模式另含信息流 |

> 上述版本号是偏移表已收录并验证过的客户端版本；客户端升级后若 `libflutter.so` 的 build-id 变化，模块会安全跳过该应用的抓取并在日志中提示，不影响宿主应用运行。

## 为什么需要原生适配

PiliPlus、TiebaFrosted 和 Hobo 都是 Flutter 应用，网络请求由 Dart 的 `dart:io`（`HttpClient` / dio）发出，最终进入静态链接在 `libflutter.so` 里的 BoringSSL，不经过 Java/Kotlin 的 OkHttp 或 HttpURLConnection。因此现有的 Java 层 Hook 对它们完全无效。

本仓库新增了一个独立原生库 `libflutter_ssl_capture.so`：在目标应用进程内找到 `libflutter.so`，读取其 GNU build-id 查表得到 `SSL_read` / `SSL_write` 的文件内偏移，再用 Dobby 做内联 hook，把 TLS 明文交回 Java 层重组为 HTTP/1.1 请求/响应。

## 各应用适配说明

### PiliPlus（B 站第三方客户端）

- **视频详情**：`api.bilibili.com` 的 `/x/web-interface/view`、`/x/web-interface/wbi/view` JSON，投影为 B 站解析器使用的 `video` 信封。
- **图文动态**：`/x/polymer/web-dynamic/v1/opus/detail` JSON，解析正文段落、图片、代码块、引用，投影为 `opus` 信封。
- **评论区**：PiliPlus 2.2.1 的评论走 gRPC（默认 HTTP/1.1，`Content-Type: application/grpc`），请求发往 `app.bilibili.com/bilibili.main.community.reply.v1.Reply/{MainList,DetailList,DialogList}`，响应是 gRPC 帧包裹的 protobuf，可能 gzip。模块内置的 `PiliPlusReplyProto` 负责拆帧、解压、解析 `MainListReply` / `DetailListReply` / `DialogListReply`，再输出统一的 `kind=comments` 信封；保留置顶评论（UP / 管理员 / 投票）、楼中楼父子关系、作者与头像、点赞/回复数、评论配图。
- 旧的 REST 评论接口 `/x/v2/reply/main`、`/x/v2/reply`、`/x/v2/reply/reply` 仍兼容。
- **注意**：请保持 PiliPlus「设置」中的 **HTTP/2 开关为关闭**（默认关闭）。开启后请求会切换到 HTTP/2 传输，当前的 HTTP/1.1 重组逻辑无法解析，评论区与依赖 gRPC 的内容将不会入库。

### TiebaFrosted（TiebaLite 重写版）

- 与官方贴吧 / TiebaLite 共用同一套 protobuf 协议：`/c/f/pb/page`（帖子页）、`/c/f/pb/floor`（楼层与楼中楼）、`/c/f/pb/list`，直接复用现有的 `TiebaParser` / `TiebaProto`，不另建解析器。
- 修复了头像空白问题：TiebaFrosted 的用户 protobuf 只带 `portrait` 标识（如 `tb.1.xxx`），现在会按客户端同款格式拼成 `https://gss0.bdstatic.com/6LZ1dD3d1sgCo2Kml5_Y_D3/sys/portrait/item/<portrait>`；已有旧记录不会自动补头像，重新打开一次对应帖子/楼层即可更新。

### Hobo（微博客户端）

- 网络层为 dio `HttpClient`（HTTP/1.1），读取 `m.weibo.cn` 与 `weibo.com` 的接口。筛选并原样入队的接口包括：
  - 微博详情：`/statuses/show`（移动端）、`/ajax/statuses/show`（桌面端）
  - 评论：`/comments/hotflow`、`/comments/hotFlowChild`、`/api/comments/show`、`/ajax/statuses/buildComments`
  - 信息流（PUSH 模式）：`/api/container/getIndex`、`/ajax/feed/groupstimeline`
- `WeiboParser` 为此补充了 `weibo.com` / `www.weibo.com` 来源，以及 `buildComments`（`data[]` 或 `data.data[]`，含 `flow=1` 时间流、`fetch_level=1` 平铺楼中楼）、`comments/hotflow`、`comments/hotFlowChild`、`api/comments/show` 的解析分支，并处理了楼中楼接口里 `id` 参数是评论 id 而不是微博 id 的情况。
- 与官方微博客户端一致，默认的微博记录模式是 **READ**：只记录点进详情后的博文和评论。把「设置 → 记录 → 微博记录模式」切换为 **PUSH** 后，信息流接口（`container/getIndex`、`groupstimeline`）也会入库。

## 实现原理

```text
宿主应用 libflutter.so（静态 BoringSSL）
        │  Dobby 内联 hook SSL_read / SSL_write
        ▼
libflutter_ssl_capture.so（monitor 线程按 GNU build-id 查偏移表）
        │  JNI: FlutterSslHook.onNativeSslData(long, boolean, byte[])
        ▼
FlutterHttpCapture（按 SSL* 连接重组 HTTP/1.1）
        │
        ├─ PiliPlusHook      → REST JSON 投影 / gRPC protobuf 解码
        ├─ TiebaFrostedHook  → 原始 protobuf 字节（base64 封装）
        └─ HoboHook          → 原始 JSON 字节
        ▼
HookCaptureClient.enqueue / sync → 现有平台解析器 → ObjectBox
```

### 原生抓取细节

- **偏移定位**：不依赖符号表（release 版 `libflutter.so` 的 `SSL_read` / `SSL_write` 已被 strip）。通过 BoringSSL `ssl_lib.cc` 中 `OPENSSL_PUT_ERROR` 展开出的行号立即数（`ERR_put_error` 的 `__LINE__` 参数）唯一锚定函数位置，并用 Dart `SecureSocket` 的调用点交叉验证。
- **加载时机**：monitor 线程每 100 ms 轮询 `dl_iterate_phdr` 查找 `libflutter.so`（最多 60 秒），从 `PT_NOTE` 读取 build-id 后查表 hook；不认识 build-id 时只记录警告并退出。
- **连接重组**：`FlutterHttpCapture` 以 `SSL*` 指针为连接 ID，分别解析出站请求行/请求头/请求体（`Content-Length` 或 chunked）与入站响应状态/响应体（`Content-Length`、chunked、1xx、HEAD/204/304）。仅对目标 URL 且状态码 2xx 的响应保留正文；支持 `gzip` / `x-gzip` / `deflate` / `br` 以及多重编码的逆序解压。
- **资源上限**：单响应抓取上限 8 MiB、解码后上限 16 MiB、原生队列上限 32 MiB、单模块连接状态最多保留 64 条；超过上限会丢弃该响应但保持连接帧同步，不影响后续请求。

### 已收录的 libflutter.so 偏移表

偏移表位于 [flutter_ssl_offsets.h](app/src/main/cpp/flutter_ssl_capture/flutter_ssl_offsets.h)，按 GNU build-id 精确匹配：

| 应用 | 版本 | ABI | GNU build-id | `SSL_read` RVA | `SSL_write` RVA |
| --- | --- | --- | --- | --- | --- |
| PiliPlus | 2.2.1 | arm64-v8a | `5c0a941bda2b55bfb68e94a27d703b0b75a24c0c` | `0x77e0d8` | `0x77e8d8` |
| TiebaFrosted | 1.6.0 | arm64-v8a | `3042c18dd243797671f94adc831f8ada24daec26` | `0x77a418` | `0x77ac20` |
| Hobo | 1.21.0 | arm64-v8a | `3042c18dd243797671f94adc831f8ada24daec26`（与 TiebaFrosted 的 `libflutter.so` 字节一致） | `0x77a418` | `0x77ac20` |

> 三个应用的 release APK 都只包含 arm64-v8a 的 `libflutter.so`（Hobo 的 universal 包虽带 armeabi-v7a / x86_64 的 Flutter 库，但尚未分析其偏移）。其他 ABI 上模块会记录 `unsupported libflutter.so build` 并跳过。

## 安装与启用

1. Android 8.0 及以上。模块 APK 与客户端是同一个应用。
   - 推荐安装 **release 包**（`app-*-release.apk`，不可调试）：在 Android 15/16 的 16 KB 页面大小设备上，debug 包启动时系统会弹出「Android 应用兼容性」警告；release 包不会弹。
   - 64 位手机选 `arm64-v8a`，不确定选 `universal`（含 arm64-v8a 与 armeabi-v7a）。
2. 在支持 LibXposed API 102 的框架（如 LSPosed Next、JingMatrix Vector）中启用「小茵记录」，并勾选需要记录的应用：`PiliPlus`、`TiebaFrosted`、`Hobo` 等。
3. 完全退出并重新打开被勾选的应用。更新模块后也需要重启目标应用。

> 本仓库构建的 APK 使用本地 debug keystore 签名。如果手机上装的是签名不同的其他发行包，覆盖安装会失败；卸载前请先在小茵内备份本地记录。

## 验证与排查

查看原生抓取日志：

```bash
adb logcat -s IndexRecordFlutterSsl
```

正常流程示例：

```text
libflutter.so base=0x... build=3042c18d... ssl_read=0x77a418 ssl_write=0x77ac20
DobbyHook result: read=0 write=0
```

- `DobbyHook result: read=0 write=0` 表示两个 hook 都安装成功（0 为成功）。
- 随后按应用查看平台日志（日志 TAG 前缀 `PiliPlusRecord: `、`TiebaFrostedRecord: `、`HoboRecord: `）：
  ```bash
  adb logcat | grep -E "PiliPlus|TiebaFrosted|Hobo|IndexRecordFlutterSsl"
  ```
  命中抓取时会看到 `PiliPlus captured GRPC_MAIN (N bytes)`、`PiliPlus captured VIDEO (...)`、`TiebaFrosted captured page protobuf: N bytes`、`Hobo captured comments/hotflow (N bytes)` 等。
- 如果出现 `unsupported libflutter.so build: <build-id>`，说明目标应用的 `libflutter.so` 版本变了：需要在 `flutter_ssl_offsets.h` 中按新的 build-id 补一条 `SSL_read` / `SSL_write` RVA（可用 BoringSSL `ssl_lib.cc` 行号立即数锚定后，再用 `llvm-objdump` 反汇编核对函数序言）。
- PiliPlus 评论抓不到时，先确认 PiliPlus 设置里的 HTTP/2 开关处于关闭状态。
- Hobo 只有打开详情/评论才有记录是 READ 模式的预期行为；需要信息流入库请切到 PUSH 模式。

## 构建与测试

源码在 [app/](app/)，使用 Kotlin、Java、Jetpack Compose，原生部分用 CMake + NDK 构建 Dobby 与 `libflutter_ssl_capture.so`。构建环境：JDK 21、Android SDK 34、NDK `27.2.12479018`、CMake `3.22.1`（`local.properties` 中配置 `sdk.dir`）。

```bash
./gradlew :app:testDebugUnitTest      # 全量单元测试
./gradlew :app:assembleDebug          # debug 包（可调试）
./gradlew :app:assembleRelease        # release 包（推荐分发）
```

- 与本次适配相关的单测：
  - `FlutterHttpCaptureTest`：HTTP/1.1 请求/响应跨分片配对、chunked 逐字节喂入、gzip/deflate 解压、非目标请求、1xx/HEAD/204、异常编码恢复、ChunkStream 超限边界
  - `PiliPlusProjectionTest`：REST 视频/动态/评论投影与 URL 路由
  - `PiliPlusReplyProtoTest`：gRPC 帧与 gzip、MainList 置顶去重、DetailList 根评论与话题继承、DialogList 过滤、畸形帧
  - `HoboHookTest`、`HoboWeiboParserTest`：Hobo 路径白名单与热评/楼中楼/桌面端评论解析
  - `TiebaParserTest`、`PlatformCatalogTest`、`WeiboRecordModeTest`、`RawPayloadCodecTest` 等同步补充了三个新包的断言
- `versionCode` 取 `git rev-list --count HEAD`，且不低于 `178`（上游 `v0.13.0-custom` 发布时提交数为 177）。没有 `.git` 的源码快照构建也不会退化成 `1`，避免 LSPosed 仓库把本地构建误判为旧版本而提示更新。
- `libflutter_ssl_capture.so` 链接时加入了 `-Wl,-z,max-page-size=16384`，ELF LOAD 段按 16 KB 对齐。其余第三方依赖（objectbox、mlkit、litertlm、sqlite、raxtex、usearch 等）仍为 4 KB 对齐；当前 `targetSdk = 34`，在 16 KB 页面设备上由系统以兼容模式运行，如日后升级 `targetSdk` 到 35+，需要替换或升级这些依赖。
- release 构建若未配置 `SIGNING_KEYSTORE_PATH` 等签名环境变量或 `local.properties` 中的 `signing.*`，会回退使用 debug keystore 签名。R8 混淆规则已保留 `com.melonhu.indexrecord.hook.**`（包含 JNI 回调类 `FlutterSslHook`）。

## 已知限制

- **仅 arm64-v8a** 的 `libflutter.so` 偏移表；32 位或 x86_64 设备上原生 hook 会安全跳过。
- 抓取只覆盖 Dart `dart:io` / dio 的 HTTP/1.1 流量；WebView、系统下载、应用内其他独立 TLS 库（如部分播放器内核）不在范围内。
- PiliPlus 若开启 HTTP/2 开关，评论的 gRPC/HTTP/2 流量无法解析；请保持关闭。
- 收录范围取决于客户端实际加载的内容：未展开的楼中楼、未翻到的评论分页不会凭空产生记录。
- 第三方原生库未完全 16 KB 对齐（见上），在 16 KB 页面大小的设备上使用 release 包不会弹窗；若要上架或把 `targetSdk` 提到 35+，需要处理这些依赖。

## 继承自上游定制分支的能力

本仓库保留了 `pixelbrook-lab/index_record` `feat/custom-enhancements` 分支的全部功能，主要包括：

- **讨论导航**：知乎同题回答切换、贴吧/Stage1st/NGA 楼层目录、作者筛选与引用反查
- **小红书图文分享**：离线 HTML 图集，可调图片、正文、原图/高清/适合转发
- **知乎回答分享**：分享面板「分享全文」，导出 HTML / PDF / Markdown
- **本地归档与检索**：全文、OCR、向量检索，可配置息屏索引条件，HyperOS / MIUI Root 模式队列补传
- **NAS 同步与小茵阅览室**：`nas-companion/`，Docker Compose 部署，原图归档、远程检索、Web 阅览室（详见 [nas-companion/README.md](nas-companion/README.md)）
- **其他平台**：知乎 / 知乎++、小红书、Stage1st、豆瓣、百度贴吧 / Tieba Lite、微博国际版、网易云音乐、酷安、虎扑、小黑盒、NGA、X、Reddit、Threads、Bluesky，以及哔哩哔哩官方客户端

## 致谢与许可

- 上游项目：[zimya/index_record](https://github.com/zimya/index_record)
- 定制分支：[pixelbrook-lab/index_record](https://github.com/pixelbrook-lab/index_record)（`feat/custom-enhancements`）
- 被适配客户端：[PiliPlus](https://github.com/bggRGjQaUbCoE/PiliPlus)、[TiebaFrosted](https://github.com/ashshay/TiebaFrosted)、[Hobo](https://github.com/ashshay/hobo)

本项目沿用 [GNU GPL v3.0](LICENSE)。请只归档和分享有权使用的内容，尊重作者署名与个人隐私。
