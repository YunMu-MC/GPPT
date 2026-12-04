/* gptsec：客户端安全自检（签名钉死 + 常量加密 + 运行环境检测 + 反调试/反注入）
 *
 * 说明：客户端无法做到绝对防破解，这里的目标是提高成本、挡住常见廉价手段：
 *  - 常量 XOR 加密，.so 里没有明文指纹；
 *  - JNI 用 RegisterNatives 动态注册，导出符号表里看不到 Java_* 名字；
 *  - 虚拟机/模拟器、调试器、Frida/Xposed、Root 痕迹检测；
 *  - 失败即拒绝进入。
 */
#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <stdarg.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/ptrace.h>
#include <sys/system_properties.h>
#include <sys/stat.h>
#include <android/log.h>
#include "gptsec_secrets.h"

#define LOG_TAG "GPTSEC"
#define ENV_VM        1     /* 虚拟机 / 模拟器 / 沙箱 */
#define ENV_DEBUGGER  2     /* 被调试（TracerPid / ptrace） */
#define ENV_HOOK      4     /* Frida / Xposed / 注入框架 */
#define ENV_ROOT      8     /* Root */

extern char **environ;

/* 禁止内联 + 禁止常量折叠：否则 -O2 会把 XOR 解密整段算成明文塞进 .rodata，
   等于把签名指纹直接写进 .so（踩过这个坑）。key 走 volatile，编译器就折叠不了。 */
__attribute__((noinline))
static char *decrypt_key(const unsigned char *enc, int len, unsigned char key_arg) {
    volatile unsigned char key = key_arg;
    volatile const unsigned char *src = enc;
    char *out = (char *) malloc((size_t) len + 1);
    if (!out) return NULL;
    for (int i = 0; i < len; i++) out[i] = (char) (src[i] ^ key);
    out[len] = 0;
    return out;
}

static int ct_equal(const char *a, const char *b) {
    size_t la = strlen(a), lb = strlen(b);
    if (la != lb) return 0;
    unsigned char diff = 0;
    for (size_t i = 0; i < la; i++) diff |= (unsigned char) (a[i] ^ b[i]);
    return diff == 0;
}

static int file_exists(const char *path) {
    struct stat st;
    return stat(path, &st) == 0;
}

/** 在文件里找子串（用于 /proc/self/maps、/proc/cpuinfo 这类小文件） */
static int file_contains(const char *path, const char *needle) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return 0;
    char buf[8192];
    int found = 0;
    ssize_t n;
    while ((n = read(fd, buf, sizeof(buf) - 1)) > 0) {
        buf[n] = 0;
        if (strstr(buf, needle)) { found = 1; break; }
    }
    close(fd);
    return found;
}

/** 读 /proc/self/status 里的某个字段值到 out（最多 cap 字节） */
static int status_field(const char *key, char *out, size_t cap) {
    int fd = open("/proc/self/status", O_RDONLY);
    if (fd < 0) return 0;
    char buf[4096];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = 0;
    char *p = strstr(buf, key);
    if (!p) return 0;
    p += strlen(key);
    while (*p == ' ' || *p == '\t') p++;
    size_t i = 0;
    while (*p && *p != '\n' && i + 1 < cap) out[i++] = *p++;
    out[i] = 0;
    return 1;
}

// ---------------- 各项检测 ----------------

static int detect_vm(void) {
    /* 1) 内核/硬件属性（qemu、goldfish、ranchu 是 AOSP 模拟器；vbox 是 VirtualBox 系） */
    if (file_contains("/proc/cpuinfo", "goldfish") ||
        file_contains("/proc/cpuinfo", "ranchu") ||
        file_contains("/proc/cpuinfo", "vbox86") ||
        file_contains("/proc/cpuinfo", "virtual")) return 1;

    /* 2) 模拟器专用设备节点 */
    if (file_exists("/dev/qemu_pipe") || file_exists("/dev/goldfish_pipe") ||
        file_exists("/dev/socket/qemud") || file_exists("/dev/socket/genyd")) return 1;

    /* 3) 模拟器自带的库/文件 */
    if (file_exists("/system/lib/libc_malloc_debug_qemu.so") ||
        file_exists("/system/lib64/libc_malloc_debug_qemu.so") ||
        file_exists("/system/bin/qemu-props") ||
        file_exists("/system/bin/qemud") ||
        file_exists("/system/app/Genymotion") ||
        file_exists("/system/bin/ldinit")        /* 雷电 / LDPlayer */ ||
        file_exists("/system/bin/ldmount") ||
        file_exists("/system/bin/nemu") ||        /* Nox */
        file_exists("/system/lib/libnoxvm.so")) return 1;

    /* 4) 自己进程的映射里出现模拟器库 */
    if (file_contains("/proc/self/maps", "goldfish") ||
        file_contains("/proc/self/maps", "qemu") ||
        file_contains("/proc/self/maps", "vbox")) return 1;

    /* 5) 环境变量：沙箱/虚拟空间运行时会带这些 */
    for (char **e = environ; e && *e; e++) {
        if (strstr(*e, "ANDROID_EMULATOR=1") || strstr(*e, "QEMU_PROPS") ||
            strstr(*e, "VSANDBOX") || strstr(*e, "VMOS")) return 1;
    }
    return 0;
}

static int detect_debugger(void) {
    char tracer[32];
    if (status_field("TracerPid:", tracer, sizeof(tracer))) {
        int pid = atoi(tracer);
        if (pid != 0) return 1;
    }
    /* 自身被 ptrace 附加后，/proc/self/status 的状态位会变成 t（traced） */
    char state[8];
    if (status_field("State:", state, sizeof(state))) {
        if (state[0] == 't' || state[0] == 'T') return 1;
    }
    return 0;
}

static int detect_hook(void) {
    if (file_contains("/proc/self/maps", "frida")) return 1;
    if (file_contains("/proc/self/maps", "gadget")) return 1;
    if (file_contains("/proc/self/maps", "libsubstrate")) return 1;
    if (file_contains("/proc/self/maps", "xposed")) return 1;
    if (file_contains("/proc/self/maps", "libedxposed")) return 1;
    if (file_contains("/proc/self/maps", "magisk")) return 1;
    if (file_exists("/data/adb/magisk") || file_exists("/sbin/magisk")) return 8;
    return 0;
}

// ---------------- JNI 实现 ----------------

static jboolean j_verifySignature(JNIEnv *env, jclass clazz, jstring fp) {
    if (fp == NULL) return JNI_FALSE;
    const char *actual = (*env)->GetStringUTFChars(env, fp, NULL);
    if (!actual) return JNI_FALSE;
    char *expected = decrypt_key(ENC_SIGN_FP, ENC_SIGN_FP_LEN, 0x5A);
    jboolean ok = JNI_FALSE;
    if (expected) {
        ok = ct_equal(expected, actual) ? JNI_TRUE : JNI_FALSE;
        memset(expected, 0, (size_t) ENC_SIGN_FP_LEN);
        free(expected);
    }
    (*env)->ReleaseStringUTFChars(env, fp, actual);
    return ok;
}

static jboolean j_selfCheck(JNIEnv *env, jclass clazz) {
    char *a = decrypt_key(ENC_TOKEN_A, ENC_TOKEN_A_LEN, 0x5A);
    char *b = decrypt_key(ENC_TOKEN_B, ENC_TOKEN_B_LEN, 0x3C);
    jboolean ok = JNI_FALSE;
    if (a && b) ok = ct_equal(a, b) ? JNI_TRUE : JNI_FALSE;
    if (a) { memset(a, 0, (size_t) ENC_TOKEN_A_LEN); free(a); }
    if (b) { memset(b, 0, (size_t) ENC_TOKEN_B_LEN); free(b); }
    return ok;
}

static jboolean j_signatureAllowed(JNIEnv *env, jclass clazz, jstring fp) {
    if (fp == NULL) return JNI_FALSE;
    const char *actual = (*env)->GetStringUTFChars(env, fp, NULL);
    if (!actual) return JNI_FALSE;
    char *list = decrypt_key(ENC_SIGN_FP, ENC_SIGN_FP_LEN, 0x5A);
    jboolean ok = JNI_FALSE;
    if (list) {
        char *save = NULL;
        for (char *tok = strtok_r(list, ";", &save); tok; tok = strtok_r(NULL, ";", &save)) {
            while (*tok == ' ') tok++;
            char *end = tok + strlen(tok);
            while (end > tok && (end[-1] == ' ' || end[-1] == '\n')) *--end = 0;
            if (ct_equal(tok, actual)) { ok = JNI_TRUE; break; }
        }
        memset(list, 0, (size_t) ENC_SIGN_FP_LEN);
        free(list);
    }
    (*env)->ReleaseStringUTFChars(env, fp, actual);
    return ok;
}

/** 返回位掩码：1 虚拟机 2 调试器 4 注入框架 8 Root */
static jint j_envFlags(JNIEnv *env, jclass clazz) {
    jint flags = 0;
    if (detect_vm()) flags |= ENV_VM;
    if (detect_debugger()) flags |= ENV_DEBUGGER;
    int hook = detect_hook();
    flags |= hook;
    return flags;
}

static int prop_equals(const char *key, const char *value);
static int prop_contains(const char *key, const char *needle);

/* ---- 一行式环境取证（给日志用）：tracer=..; hook=..; root=..; vm=.. ---- */
static void append(char *buf, size_t cap, int *n, const char *fmt, ...) {
    if (*n < 0 || (size_t) *n >= cap) return;
    va_list ap;
    va_start(ap, fmt);
    int w = vsnprintf(buf + *n, cap - (size_t) *n, fmt, ap);
    va_end(ap);
    if (w > 0) *n += w;
}

static const char *HOOK_LIBS[] = {
    "frida", "gadget", "substrate", "xposed", "edxposed", "lsposed",
    "magisk", "riru", "zygisk", "sandhook", "whale", "epic",
};

static const char *ROOT_PATHS[] = {
    "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
    "/data/adb/magisk", "/data/adb/modules", "/system/app/Superuser.apk",
};

static jstring j_envReport(JNIEnv *env, jclass clazz) {
    char buf[768];
    int n = 0;
    char tracer[32] = "0";
    status_field("TracerPid:", tracer, sizeof(tracer));
    append(buf, sizeof(buf), &n, "TracerPid=%s", tracer);

    char hits[256] = "";
    char maps[8192];
    maps[0] = 0;
    int mfd = open("/proc/self/maps", O_RDONLY);
    if (mfd >= 0) {
        ssize_t rn = read(mfd, maps, sizeof(maps) - 1);
        if (rn > 0) maps[rn] = 0; else maps[0] = 0;
        close(mfd);
    }
    if (maps[0]) {
        for (size_t i = 0; i < sizeof(HOOK_LIBS) / sizeof(HOOK_LIBS[0]); i++) {
            if (strstr(maps, HOOK_LIBS[i])) {
                size_t used = strlen(hits);
                snprintf(hits + used, sizeof(hits) - used, "%s%s", used ? "," : "", HOOK_LIBS[i]);
            }
        }
    }
    append(buf, sizeof(buf), &n, "; 注入框架=%s", hits[0] ? hits : "无");

    char roots[192] = "";
    for (size_t i = 0; i < sizeof(ROOT_PATHS) / sizeof(ROOT_PATHS[0]); i++) {
        if (file_exists(ROOT_PATHS[i])) {
            size_t used = strlen(roots);
            snprintf(roots + used, sizeof(roots) - used, "%s%s", used ? "," : "", ROOT_PATHS[i]);
        }
    }
    append(buf, sizeof(buf), &n, "; Root痕迹=%s", roots[0] ? roots : "无");

    char vm[192] = "";
    if (file_exists("/dev/qemu_pipe")) snprintf(vm + strlen(vm), sizeof(vm) - strlen(vm), "qemu_pipe,");
    if (file_exists("/dev/vboxguest")) snprintf(vm + strlen(vm), sizeof(vm) - strlen(vm), "vboxguest,");
    if (prop_equals("ro.kernel.qemu", "1")) snprintf(vm + strlen(vm), sizeof(vm) - strlen(vm), "ro.kernel.qemu=1,");
    if (prop_contains("ro.hardware", "goldfish") || prop_contains("ro.hardware", "ranchu"))
        snprintf(vm + strlen(vm), sizeof(vm) - strlen(vm), "ro.hardware=%s,", "goldfish/ranchu");
    if (file_contains("/proc/cpuinfo", "QEMU")) snprintf(vm + strlen(vm), sizeof(vm) - strlen(vm), "cpuinfo=QEMU,");
    size_t vl = strlen(vm);
    if (vl > 0 && vm[vl - 1] == ',') vm[vl - 1] = 0;
    append(buf, sizeof(buf), &n, "; 虚拟机信号=%s", vm[0] ? vm : "无");

    return (*env)->NewStringUTF(env, buf);
}
static int prop_equals(const char *key, const char *value) {
    char buf[PROP_VALUE_MAX];
    int n = __system_property_get(key, buf);
    return n > 0 && strcmp(buf, value) == 0;
}

static int prop_contains(const char *key, const char *needle) {
    char buf[PROP_VALUE_MAX];
    int n = __system_property_get(key, buf);
    if (n <= 0) return 0;
    return strstr(buf, needle) != NULL;
}

static jint j_sandboxSignals(JNIEnv *env, jclass clazz) {
    jint m = 0;
    if (prop_equals("ro.kernel.qemu", "1")) m |= 1 << 0;
    if (prop_equals("ro.hardware", "goldfish") || prop_equals("ro.hardware", "ranchu") ||
        prop_contains("ro.hardware", "vbox")) m |= 1 << 1;
    if (file_exists("/dev/qemu_pipe") || file_exists("/dev/goldfish_pipe")) m |= 1 << 2;
    if (file_exists("/dev/socket/qemud") || file_exists("/dev/socket/genyd")) m |= 1 << 3;
    if (file_exists("/system/bin/qemu-props") ||
        file_exists("/system/lib/libc_malloc_debug_qemu.so") ||
        file_exists("/system/lib64/libc_malloc_debug_qemu.so")) m |= 1 << 4;
    if (prop_contains("ro.build.characteristics", "emulator")) m |= 1 << 5;
    if (prop_contains("ro.product.model", "sdk_gphone") ||
        prop_contains("ro.product.name", "sdk_gphone") ||
        prop_contains("ro.product.device", "vbox86") ||
        prop_contains("ro.product.model", "goldfish")) m |= 1 << 6;
    if (file_contains("/proc/cpuinfo", "QEMU")) m |= 1 << 7;
    if (file_exists("/dev/vboxguest")) m |= 1 << 8;
    if (prop_equals("ro.boot.qemu", "1")) m |= 1 << 9;
    return m;
}

// ---------------- 动态注册（导出表里不留 Java_* 符号） ----------------

static JNINativeMethod gMethods[] = {
    {"nativeSelfCheck",       "()Z",                  (void *) j_selfCheck},
    {"nativeSignatureAllowed","(Ljava/lang/String;)Z", (void *) j_signatureAllowed},
    {"nativeEnvFlags",        "()I",                  (void *) j_envFlags},
    {"nativeSandboxSignals",  "()I",                  (void *) j_sandboxSignals},
    {"nativeEnvReport",       "()Ljava/lang/String;", (void *) j_envReport},
};

// JNI 入口必须导出（其余符号都用 -fvisibility=hidden 藏起来）
__attribute__((visibility("default")))
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass clazz = (*env)->FindClass(env, "com/winlator/security/SecurityGate");
    if (!clazz) return -1;
    if ((*env)->RegisterNatives(env, clazz, gMethods,
                                (jint) (sizeof(gMethods) / sizeof(gMethods[0]))) != 0) {
        return -1;
    }
    return JNI_VERSION_1_6;
}