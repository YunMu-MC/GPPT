/*
 * pops_api.dll 兼容层（源码）
 *
 * 为什么需要它
 * ------------
 * 随包附带的 GOG 版 pops_api.dll 有以下两处结构性缺陷：
 *   1) 导出目录整块为 0（NumberOfFunctions=0），而 PA64.exe 按名字导入 8 个 POPS_* 函数。
 *      Wine 报 "No implementation for pops_api.dll.POPS_Initialize"，导入地址落到无效位置。
 *   2) .reloc 段没有任何重定位块，无法 rebase；它被加载到非 ImageBase 地址后，
 *      绝对地址调用全部错位，rip 跳到全零的 .rdata 尾部 →
 *      PROCESS_ATTACH 阶段 EXCEPTION_ACCESS_VIOLATION (c0000005)，
 *      报 "Initializing dlls for D:\PA64.exe failed, status c0000005"。
 *
 * POPS_* 是 GOG 的门户 / 遥测 / 登录封装，不参与游戏核心逻辑。
 * 无账号环境下：登录一律返回失败，其余动作空操作，游戏自行走离线路径。
 *
 * 编译成 64 位 PE DLL 后随 APK 打包进 assets/，由 GameProvisioner 覆盖到游戏目录。
 * 构建方式见 build_pops_compat.ps1（NDK clang 出 COFF，再 ld.lld -flavor link 出 DLL）。
 */

#ifdef _WIN32
#define EXPORT __declspec(dllexport)
typedef int BOOL;
typedef void *HINSTANCE;
#else
#define EXPORT __attribute__((visibility("default")))
typedef int BOOL;
typedef void *HINSTANCE;
#endif

static char *pa_strcpy(char *dst, const char *src) {
    char *d = dst;
    while ((*d++ = *src++)) { }
    return dst;
}

/* 固定伪 GUID：只需每次一致（GOG 用它做设备标识） */
static const char FALLBACK_GUID[] = "3f2504e0-4f89-11d3-9a0c-0305e82c3301";

static int g_initialized = 0;
static char g_guid[64];

EXPORT int POPS_Initialize(const char *productId, const char *env, int reserved) {
    (void)productId; (void)env; (void)reserved;
    if (!g_initialized) {
        pa_strcpy(g_guid, FALLBACK_GUID);
        g_initialized = 1;
    }
    return 0;
}

EXPORT int POPS_Shutdown(void) {
    g_initialized = 0;
    return 0;
}

/* 游戏每帧调用，必须立即返回 */
EXPORT int POPS_RunCallbacks(void) {
    return 0;
}

/* 无账号：返回失败，游戏走离线 / 游客路径 */
EXPORT int POPS_AccountLogInWithAuthToken(const char *token, const char *user) {
    (void)token; (void)user;
    return -1;
}

EXPORT int POPS_AutoStandardTelemetryEnable(int enable) {
    (void)enable;
    return 0;
}

EXPORT int POPS_LegalGetDocument(const char *docId, char *out, int outSize) {
    (void)docId;
    if (out && outSize > 0) out[0] = 0;
    return -1;
}

EXPORT int POPS_LegalGetDocumentsList(char *out, int outSize) {
    if (out && outSize > 0) out[0] = 0;
    return 0;
}

EXPORT const char *POPS_GenerateGUID(void) {
    if (!g_guid[0]) pa_strcpy(g_guid, FALLBACK_GUID);
    return g_guid;
}

EXPORT BOOL DllMainCRTStartup(HINSTANCE hinst, unsigned long reason, void *reserved) {
    (void)hinst; (void)reason; (void)reserved;
    return 1;
}