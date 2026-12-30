#ifndef CLASHTIER_BRIDGE_H
#define CLASHTIER_BRIDGE_H

#ifdef __cplusplus
extern "C" {
#endif

/* 由 Go 侧 (bridge.go) 通过 cgo //export 导出，C++ JNI 层 (jni_bridge.cpp) 调用。
 * 所有 char* 参数均为 UTF-8 以 \0 结尾；errbuf 用于回传错误信息（可为 NULL）。 */

int clash_init(char* home, char* version, int sdk, char* dnsCsv,
               char* errbuf, int errlen);
int clash_load_config(char* yaml, char* specJson, char* errbuf, int errlen);
int clash_start_tun(int fd, char* stack, char* gateway, char* portal,
                    char* dns, char* errbuf, int errlen);
void clash_stop_tun(void);
void clash_stop(void);
char* clash_version(void);

#ifdef __cplusplus
}
#endif

#endif /* CLASHTIER_BRIDGE_H */
