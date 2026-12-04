/*
 * execcompat: LD_PRELOAD shim that lets Wine load PE images on Android 15+/16/17.
 *
 * Why this exists
 * ---------------
 * Wine's ntdll (dlls/ntdll/unix/virtual.c, map_image_into_view) maps a PE image
 * with PROT_READ and afterwards flips the .text section to PROT_READ|PROT_EXEC
 * with mprotect(). The mapping is file backed, so Android refuses the protection
 * change with EACCES. Wine then reports
 *
 *   err:virtual:map_image_into_view failed to set 60000020 protection on
 *       ...\ntdll.dll section .text, noexec filesystem?
 *
 * and the recursive exception path ends in "stack overflow" +
 * "could not load kernel32.dll, status c0000135".
 *
 * Fix
 * ---
 * Intercept mprotect(). When a request that adds PROT_EXEC fails with EACCES or
 * EPERM, copy the range into anonymous memory mapped at the very same address
 * (MAP_FIXED) and apply the protection there. Anonymous executable memory is
 * allowed (box64's dynarec uses it), file-backed execmod is not.
 *
 * Constraints
 * -----------
 * box64-39bit is a glibc/aarch64 binary started through the rootfs
 * ld-linux-aarch64.so.1, so this library must not depend on any libc: it is
 * built with -nostdlib and only issues raw aarch64 syscalls. That also makes it
 * loadable in a bionic process.
 *
 * Runtime switches
 * ----------------
 * WINLATOR_EXEC_FIX=0           disable the fallback (returns the original error)
 * WINLATOR_EXEC_FIX_VERBOSE=1   log every rewritten mprotect
 */

typedef unsigned long u64;
typedef long i64;

#define SYS_read 63
#define SYS_write 64
#define SYS_close 57
#define SYS_openat 56
#define SYS_mmap 222
#define SYS_munmap 215
#define SYS_mprotect 226

#define AT_FDCWD (-100)

#define PROT_READ 0x1
#define PROT_WRITE 0x2
#define PROT_EXEC 0x4

#define MAP_PRIVATE 0x02
#define MAP_FIXED 0x10
#define MAP_ANONYMOUS 0x20

#define EACCES 13
#define EPERM 1

#define AT_PAGESZ 6
#define LOG_FREE_LINES 4

static inline i64 raw(long n, i64 a, i64 b, i64 c, i64 d, i64 e, i64 f) {
    register i64 x8 __asm__("x8") = n;
    register i64 x0 __asm__("x0") = a;
    register i64 x1 __asm__("x1") = b;
    register i64 x2 __asm__("x2") = c;
    register i64 x3 __asm__("x3") = d;
    register i64 x4 __asm__("x4") = e;
    register i64 x5 __asm__("x5") = f;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory");
    return x0;
}

static i64 sys_mprotect(void *addr, u64 len, int prot) { return raw(SYS_mprotect, (i64)addr, (i64)len, prot, 0, 0, 0); }
static i64 sys_munmap(void *addr, u64 len) { return raw(SYS_munmap, (i64)addr, (i64)len, 0, 0, 0, 0); }

static void *sys_mmap(void *addr, u64 len, int prot, int flags) {
    i64 r = raw(SYS_mmap, (i64)addr, (i64)len, prot, flags, -1, 0);
    if (r < 0 && r > -4096) return (void *)0;
    return (void *)r;
}

static u64 slen(const char *s) { u64 n = 0; while (s[n]) n++; return n; }
static void wstr(const char *s) { raw(SYS_write, 2, (i64)s, (i64)slen(s), 0, 0, 0); }

static void whex(u64 v) {
    char b[19];
    b[0] = '0'; b[1] = 'x';
    for (int i = 0; i < 16; i++) {
        int d = (int)((v >> (60 - 4 * i)) & 0xf);
        b[2 + i] = (char)(d < 10 ? '0' + d : 'a' + d - 10);
    }
    b[18] = 0;
    raw(SYS_write, 2, (i64)b, 18, 0, 0, 0);
}

static void wdec(long v) {
    char b[24];
    int i = 23;
    b[i--] = 0;
    unsigned long u = (v < 0) ? (unsigned long)(-v) : (unsigned long)v;
    if (!u) b[i--] = '0';
    while (u) { b[i--] = (char)('0' + (u % 10)); u /= 10; }
    if (v < 0) b[i--] = '-';
    raw(SYS_write, 2, (i64)(b + i + 1), (i64)(22 - i), 0, 0, 0);
}

static void *xmemcpy(void *d, const void *s, u64 n) {
    unsigned char *dd = (unsigned char *)d;
    const unsigned char *ss = (const unsigned char *)s;
    for (u64 i = 0; i < n; i++) dd[i] = ss[i];
    return d;
}

/* Reads /proc/self/environ with raw syscalls (no libc, no environ symbol). */
static int env_is(const char *key) {
    i64 fd = raw(SYS_openat, AT_FDCWD, (i64)"/proc/self/environ", 0, 0, 0, 0);
    if (fd < 0) return 0;
    static char buf[16384];
    i64 n = raw(SYS_read, fd, (i64)buf, sizeof(buf) - 1, 0, 0, 0);
    raw(SYS_close, fd, 0, 0, 0, 0, 0);
    if (n <= 0) return 0;
    buf[n] = 0;
    for (i64 i = 0; i + (i64)slen(key) <= n; i++) {
        if (i > 0 && buf[i - 1] != 0) continue;
        int hit = 1;
        for (int j = 0; key[j]; j++) {
            if (buf[i + j] != key[j]) { hit = 0; break; }
        }
        if (hit) return 1;
    }
    return 0;
}

static int fix_enabled(void) {
    static int cached = -1;
    if (cached < 0) cached = env_is("WINLATOR_EXEC_FIX=0") ? 0 : 1;
    return cached;
}

static int log_verbose(void) {
    static int cached = -1;
    if (cached < 0) cached = env_is("WINLATOR_EXEC_FIX_VERBOSE=1");
    return cached;
}

static void log_line(const char *tag, u64 addr, u64 len, long prot) {
    static int count = 0;
    int verbose = log_verbose();
    if (!verbose && count >= LOG_FREE_LINES) { count++; return; }
    count++;
    wstr("[EXECCOMPAT] ");
    wstr(tag);
    wstr(" addr=");
    whex(addr);
    wstr(" len=");
    whex(len);
    wstr(" prot=");
    wdec(prot);
    wstr("\n");
}

/* Real page size from /proc/self/auxv (AT_PAGESZ): 16 KB-page devices exist. */
static u64 page_size(void) {
    static u64 cached = 0;
    if (cached) return cached;
    cached = 4096;
    i64 fd = raw(SYS_openat, AT_FDCWD, (i64)"/proc/self/auxv", 0, 0, 0, 0);
    if (fd < 0) return cached;
    static u64 entries[512];
    i64 n = raw(SYS_read, fd, (i64)entries, sizeof(entries), 0, 0, 0);
    raw(SYS_close, fd, 0, 0, 0, 0, 0);
    if (n <= 0) return cached;
    i64 count = n / (i64)(2 * sizeof(u64));
    for (i64 i = 0; i < count; i++) {
        if (entries[i * 2] == AT_PAGESZ) {
            u64 p = entries[i * 2 + 1];
            if (p >= 4096 && (p & (p - 1)) == 0) cached = p;
            break;
        }
    }
    return cached;
}

__attribute__((visibility("default")))
int mprotect(void *addr, unsigned long len, int prot) {
    i64 r = sys_mprotect(addr, len, prot);
    if (r == 0) return 0;
    i64 err = -r;

    if (!(prot & PROT_EXEC) || (err != EACCES && err != EPERM) || !fix_enabled()) {
        return -1;
    }

    u64 ps = page_size();
    u64 a = (u64)addr & ~(ps - 1);
    u64 end = ((u64)addr + len + ps - 1) & ~(ps - 1);
    u64 n = end - a;

    void *tmp = sys_mmap(0, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS);
    if (!tmp) return -1;
    xmemcpy(tmp, (void *)a, n);

    void *got = sys_mmap((void *)a, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED);
    if ((u64)got != a) {
        sys_munmap(tmp, n);
        log_line("MAP_FIXED failed", a, n, prot);
        return -1;
    }
    xmemcpy((void *)a, tmp, n);
    sys_munmap(tmp, n);

    r = sys_mprotect((void *)a, n, prot);
    if (r != 0) {
        log_line("still denied, errno=", a, n, prot);
        return -1;
    }
    log_line("file-backed exec -> anon copy", a, n, prot);
    return 0;
}
