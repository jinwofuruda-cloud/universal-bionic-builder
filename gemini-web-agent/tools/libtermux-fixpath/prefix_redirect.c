#define _GNU_SOURCE
#include <dlfcn.h>
#include <dirent.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/types.h>
#include <unistd.h>

static const char *const OLD_PREFIXES[] = {
    "/data/data/com.termux/files/usr",
    "/data/data/com.agy/files/usr",
    NULL
};

static char g_prefix[4096];
static volatile int g_prefix_init = 0;

static void ensure_prefix(void) {
    if (g_prefix_init) return;
    g_prefix_init = 1;
    const char *p = getenv("TERMUX_PREFIX");
    if (!p || !*p) p = getenv("PREFIX");
    if (p && *p) { snprintf(g_prefix, sizeof(g_prefix), "%s", p); return; }
    Dl_info info;
    if (dladdr((void*)ensure_prefix, &info) && info.dli_fname) {
        char tmp[4096];
        snprintf(tmp, sizeof(tmp), "%s", info.dli_fname);
        char *lib = strstr(tmp, "/lib/");
        if (lib) { *lib = '\0'; snprintf(g_prefix, sizeof(g_prefix), "%s", tmp); }
    }
}

static const char *rewrite(const char *in, char *out, size_t outsz) {
    ensure_prefix();
    if (!g_prefix[0] || !in) return in;
    for (int i = 0; OLD_PREFIXES[i]; i++) {
        size_t olen = strlen(OLD_PREFIXES[i]);
        if (strncmp(in, OLD_PREFIXES[i], olen) == 0) {
            snprintf(out, outsz, "%s%s", g_prefix, in + olen);
            return out;
        }
    }
    return in;
}

DIR *opendir(const char *name) {
    static DIR *(*real)(const char*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "opendir");
    char buf[4096];
    return real(rewrite(name, buf, sizeof(buf)));
}

int open(const char *pathname, int flags, ...) {
    static int (*real)(const char*, int, ...) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "open");
    char buf[4096];
    const char *p = rewrite(pathname, buf, sizeof(buf));
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap); }
    return real(p, flags, mode);
}

int open64(const char *pathname, int flags, ...) {
    static int (*real)(const char*, int, ...) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "open64");
    if (!real) real = dlsym(RTLD_NEXT, "open");
    char buf[4096];
    const char *p = rewrite(pathname, buf, sizeof(buf));
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap); }
    return real(p, flags, mode);
}

int openat(int dirfd, const char *pathname, int flags, ...) {
    static int (*real)(int, const char*, int, ...) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "openat");
    char buf[4096];
    const char *p = rewrite(pathname, buf, sizeof(buf));
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap); }
    return real(dirfd, p, flags, mode);
}

int openat64(int dirfd, const char *pathname, int flags, ...) {
    static int (*real)(int, const char*, int, ...) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "openat64");
    if (!real) real = dlsym(RTLD_NEXT, "openat");
    char buf[4096];
    const char *p = rewrite(pathname, buf, sizeof(buf));
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap); }
    return real(dirfd, p, flags, mode);
}

FILE *fopen(const char *path, const char *mode) {
    static FILE *(*real)(const char*, const char*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "fopen");
    char buf[4096];
    return real(rewrite(path, buf, sizeof(buf)), mode);
}

FILE *fopen64(const char *path, const char *mode) {
    static FILE *(*real)(const char*, const char*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "fopen64");
    if (!real) real = dlsym(RTLD_NEXT, "fopen");
    char buf[4096];
    return real(rewrite(path, buf, sizeof(buf)), mode);
}

int access(const char *path, int mode) {
    static int (*real)(const char*, int) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "access");
    char buf[4096];
    return real(rewrite(path, buf, sizeof(buf)), mode);
}

int faccessat(int dirfd, const char *path, int mode, int flags) {
    static int (*real)(int, const char*, int, int) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "faccessat");
    char buf[4096];
    return real(dirfd, rewrite(path, buf, sizeof(buf)), mode, flags);
}

int stat(const char *path, struct stat *st) {
    static int (*real)(const char*, struct stat*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "stat");
    char buf[4096];
    return real(rewrite(path, buf, sizeof(buf)), st);
}

int lstat(const char *path, struct stat *st) {
    static int (*real)(const char*, struct stat*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "lstat");
    char buf[4096];
    return real(rewrite(path, buf, sizeof(buf)), st);
}

int fstatat(int dirfd, const char *path, struct stat *st, int flags) {
    static int (*real)(int, const char*, struct stat*, int) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "fstatat");
    char buf[4096];
    return real(dirfd, rewrite(path, buf, sizeof(buf)), st, flags);
}

int statfs(const char *path, struct statfs *st) {
    static int (*real)(const char*, struct statfs*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "statfs");
    char buf[4096];
    return real(rewrite(path, buf, sizeof(buf)), st);
}

int mkdir(const char *path, mode_t mode) {
    static int (*real)(const char*, mode_t) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "mkdir");
    char buf[4096];
    return real(rewrite(path, buf, sizeof(buf)), mode);
}

int unlink(const char *path) {
    static int (*real)(const char*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "unlink");
    char buf[4096];
    return real(rewrite(path, buf, sizeof(buf)));
}

int rename(const char *oldp, const char *newp) {
    static int (*real)(const char*, const char*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "rename");
    char b1[4096], b2[4096];
    return real(rewrite(oldp, b1, sizeof(b1)), rewrite(newp, b2, sizeof(b2)));
}

/* dlopen: critical for Perl XSLoader (dlopen of *.so with Termux path) */
void *dlopen(const char *filename, int flags) {
    static void *(*real)(const char*, int) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "dlopen");
    if (!real) return NULL;
    if (!filename) return real(NULL, flags);
    char buf[4096];
    return real(rewrite(filename, buf, sizeof(buf)), flags);
}

/* android_dlopen_ext: namespace-aware dlopen on Android */
void *android_dlopen_ext(const char *filename, int flags, const void *extinfo) {
    static void *(*real)(const char*, int, const void*) = NULL;
    if (!real) real = dlsym(RTLD_NEXT, "android_dlopen_ext");
    if (!real) return dlopen(filename, flags);
    if (!filename) return real(NULL, flags, extinfo);
    char buf[4096];
    return real(rewrite(filename, buf, sizeof(buf)), flags, extinfo);
}
