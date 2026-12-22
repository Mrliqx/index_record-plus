#pragma once

#include <stddef.h>

// libflutter.so 中 BoringSSL SSL_read / SSL_write 的 RVA（相对 ELF 加载基址）。
// Flutter engine 的 release libflutter.so 会 strip 掉符号，同一 Flutter 版本的
// libflutter.so 按 GNU build-id 唯一确定，因此按 build-id 查表。
//
// 偏移通过以下方式离线确认（不是 BoringSecretHunter 的启发式猜测）：
//   1. 从 ssl/ssl_lib.cc 路径字符串与 OPENSSL_PUT_ERROR 的源码行号立即数定位
//      ssl_lib.cc 的编译区域；
//   2. SSL_write 用行号 953/958/973/979（ERR_R_SHOULD_NOT_HAVE_BEEN_CALLED=66、
//      SSL_R_UNINITIALIZED=226、SSL_R_SSL_HANDSHAKE_FAILURE=215、SSL_R_BAD_LENGTH=111）
//      唯一定位，并与 BoringSSL ssl_lib.cc 源码逐行对应；
//   3. SSL_read 紧随 SSL_do_handshake 之后（SSL_peek 被内联进 SSL_read），通过
//      Dart 的 SecureSocket 原生读写调用点（调用后接 SSL_get_error）反查确认。
// 若升级应用后 libflutter.so build-id 不在表中，hook 会记录 unsupported build 日志
// 并安全跳过，需重新按新 build-id 求偏移后补表。
constexpr size_t kFlutterBuildIdLength = 40;

struct FlutterBuildOffsets {
  const char* buildId;
  size_t sslRead;
  size_t sslWrite;
};

static const FlutterBuildOffsets kFlutterBuilds[] = {
  // PiliPlus 2.2.1 (Flutter 3.50.3), android-arm64 release
  {"5c0a941bda2b55bfb68e94a27d703b0b75a24c0c", 0x77e0d8, 0x77e8d8},
  // TiebaFrosted 1.6.0 (Dart 3.10+), android-arm64 release
  {"3042c18dd243797671f94adc831f8ada24daec26", 0x77a418, 0x77ac20},
};
