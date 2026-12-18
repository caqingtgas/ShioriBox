/*
 * ShioriBox (栞匣) — libvnlocale.so
 *
 * Clean-room MIT LD_PRELOAD shim fixing Android Bionic's setlocale("C.UTF-8")
 * limitation for Wine / Proton on Android.
 *
 * Root cause proven against Wine dlls/ntdll/unix/env.c (unix_to_win_locale):
 *   On Android API 28+, Bionic's setlocale(LC_ALL, "") sets LC_CTYPE to
 *   "C.UTF-8" instead of "C". Wine only falls back to getenv("LC_ALL") when
 *   setlocale(LC_CTYPE, NULL) returns NULL, "", or exactly "C". Consequently,
 *   Wine silently drops LC_ALL=ja_JP.UTF-8 / zh_CN.UTF-8 and falls back to
 *   en-US (CP1252).
 *
 * Dual-path interception:
 *   1. Direct PLT calls (Proton ARM64EC ntdll.so -> setlocale@LIBC)
 *   2. Dynamic lookup (Box64 ARM64 -> dlopen("libc.so") + dlsym(h, "setlocale"))
 *
 * Thread safety & semantic invariants:
 *   - Real symbol pointers are resolved once via pthread_once + acquire/release
 *     atomics, eliminating concurrent initialization data races.
 *   - Virtual LC_NUMERIC is isolated from Bionic's global UTF-8 locale toggle
 *     and preserves failure (NULL return) for unrecognized numeric locales.
 *   - dlsym("setlocale") first resolves through real dlsym on explicit handles
 *     and only substitutes &setlocale when the target handle actually resolves
 *     to libc's setlocale, preventing false hits on unrelated libraries.
 */

#define _GNU_SOURCE
#include <dlfcn.h>
#include <locale.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef char *(*setlocale_fn)(int category, const char *locale);
typedef void *(*dlsym_fn)(void *handle, const char *symbol);

static pthread_mutex_t g_locale_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t g_resolve_once = PTHREAD_ONCE_INIT;

static _Atomic(uintptr_t) g_real_dlsym_ptr = 0;
static _Atomic(uintptr_t) g_real_setlocale_ptr = 0;

static char g_effective_ctype[128] = {0};
static char g_effective_messages[128] = {0};
static char g_effective_numeric[64] = "C";
static bool g_initialized = false;

static __thread int t_in_dlsym = 0;

static void resolve_real_symbols_once(void) {
    dlsym_fn real_dlsym = NULL;
#ifdef __ANDROID__
    real_dlsym = (dlsym_fn)dlvsym(RTLD_NEXT, "dlsym", "LIBC");
#elif defined(__x86_64__)
    real_dlsym = (dlsym_fn)dlvsym(RTLD_NEXT, "dlsym", "GLIBC_2.2.5");
    if (real_dlsym == NULL) {
        real_dlsym = (dlsym_fn)dlvsym(RTLD_NEXT, "dlsym", "GLIBC_2.34");
    }
#elif defined(__aarch64__)
    real_dlsym = (dlsym_fn)dlvsym(RTLD_NEXT, "dlsym", "GLIBC_2.17");
    if (real_dlsym == NULL) {
        real_dlsym = (dlsym_fn)dlvsym(RTLD_NEXT, "dlsym", "GLIBC_2.34");
    }
#endif
    atomic_store_explicit(&g_real_dlsym_ptr, (uintptr_t)real_dlsym, memory_order_release);

    if (real_dlsym != NULL) {
        t_in_dlsym++;
        setlocale_fn real_setlocale = (setlocale_fn)real_dlsym(RTLD_NEXT, "setlocale");
        t_in_dlsym--;
        atomic_store_explicit(&g_real_setlocale_ptr, (uintptr_t)real_setlocale, memory_order_release);
    }
}

static inline dlsym_fn get_real_dlsym(void) {
    dlsym_fn fn = (dlsym_fn)atomic_load_explicit(&g_real_dlsym_ptr, memory_order_acquire);
    if (fn == NULL) {
        pthread_once(&g_resolve_once, resolve_real_symbols_once);
        fn = (dlsym_fn)atomic_load_explicit(&g_real_dlsym_ptr, memory_order_acquire);
    }
    return fn;
}

static inline setlocale_fn get_real_setlocale(void) {
    setlocale_fn fn = (setlocale_fn)atomic_load_explicit(&g_real_setlocale_ptr, memory_order_acquire);
    if (fn == NULL) {
        pthread_once(&g_resolve_once, resolve_real_symbols_once);
        fn = (setlocale_fn)atomic_load_explicit(&g_real_setlocale_ptr, memory_order_acquire);
    }
    return fn;
}

static bool is_posix_or_c_locale(const char *loc) {
    if (loc == NULL) return false;
    return strcmp(loc, "C") == 0 || strcmp(loc, "POSIX") == 0 || strcmp(loc, "C.UTF-8") == 0;
}

static bool is_custom_target_locale(const char *loc) {
    if (loc == NULL || loc[0] == '\0') return false;
    if (is_posix_or_c_locale(loc)) return false;
    return strlen(loc) < sizeof(g_effective_ctype);
}

static const char *read_requested_env_locale(void) {
    const char *v = getenv("VN_WINE_LOCALE");
    if (is_custom_target_locale(v)) return v;
    v = getenv("LC_ALL");
    if (is_custom_target_locale(v)) return v;
    v = getenv("LANG");
    if (is_custom_target_locale(v)) return v;
    return NULL;
}

static void copy_str(char *dst, size_t dst_size, const char *src) {
    if (dst_size == 0) return;
    if (src == NULL) {
        dst[0] = '\0';
        return;
    }
    size_t len = strlen(src);
    if (len >= dst_size) len = dst_size - 1;
    memcpy(dst, src, len);
    dst[len] = '\0';
}

__attribute__((visibility("default")))
char *setlocale(int category, const char *locale) {
    setlocale_fn real_setlocale = get_real_setlocale();

    pthread_mutex_lock(&g_locale_lock);

    const char *env_target = read_requested_env_locale();

    /* Query mode: locale == NULL */
    if (locale == NULL) {
        char *result = NULL;
        if (category == LC_NUMERIC) {
            result = g_effective_numeric[0] ? g_effective_numeric : NULL;
        } else if (g_initialized) {
            if (category == LC_CTYPE && g_effective_ctype[0]) {
                result = g_effective_ctype;
            } else if (category == LC_MESSAGES && g_effective_messages[0]) {
                result = g_effective_messages;
            } else if (category == LC_ALL && g_effective_ctype[0]) {
                result = g_effective_ctype;
            }
        }
        if (result == NULL && real_setlocale != NULL) {
            result = real_setlocale(category, NULL);
        }
        pthread_mutex_unlock(&g_locale_lock);
        return result;
    }

    /*
     * LC_NUMERIC isolation:
     * Keep virtual LC_NUMERIC independent from Bionic's global UTF-8 encoding
     * switch so calling setlocale(LC_NUMERIC, "C") never resets MB_CUR_MAX=1,
     * while faithfully failing (returning NULL) for unsupported locales.
     */
    if (category == LC_NUMERIC) {
        if (locale[0] == '\0') {
            const char *env_num = getenv("LC_NUMERIC");
            if (is_posix_or_c_locale(env_num)) {
                copy_str(g_effective_numeric, sizeof(g_effective_numeric), env_num);
            } else {
                copy_str(g_effective_numeric, sizeof(g_effective_numeric), "C");
            }
            pthread_mutex_unlock(&g_locale_lock);
            return g_effective_numeric;
        }
        if (is_posix_or_c_locale(locale)) {
            copy_str(g_effective_numeric, sizeof(g_effective_numeric), locale);
            pthread_mutex_unlock(&g_locale_lock);
            return g_effective_numeric;
        }
        /* Reject unsupported numeric locales instead of fabricating success */
        pthread_mutex_unlock(&g_locale_lock);
        return NULL;
    }

    /* Resolve empty string "" from VN_WINE_LOCALE / LC_ALL / LANG */
    const char *desired = (locale[0] == '\0') ? env_target : locale;

    if (is_custom_target_locale(desired)) {
        /* Keep underlying libc in UTF-8 mode while exposing desired CJK locale to Wine. */
        if (real_setlocale != NULL) {
            if (real_setlocale(category, "C.UTF-8") == NULL) {
                real_setlocale(category, "C");
            }
        }
        g_initialized = true;
        if (category == LC_ALL || category == LC_CTYPE) {
            copy_str(g_effective_ctype, sizeof(g_effective_ctype), desired);
        }
        if (category == LC_ALL || category == LC_MESSAGES) {
            copy_str(g_effective_messages, sizeof(g_effective_messages), desired);
        }
        char *ret = (category == LC_MESSAGES) ? g_effective_messages : g_effective_ctype;
        pthread_mutex_unlock(&g_locale_lock);
        return ret;
    }

    /* Standard "C" / "POSIX" / "C.UTF-8" or no custom env override: pass straight through */
    char *real_res = real_setlocale ? real_setlocale(category, locale) : NULL;
    if (real_res != NULL) {
        if (category == LC_ALL || category == LC_CTYPE) {
            copy_str(g_effective_ctype, sizeof(g_effective_ctype), real_res);
        }
        if (category == LC_ALL || category == LC_MESSAGES) {
            copy_str(g_effective_messages, sizeof(g_effective_messages), real_res);
        }
        if (category == LC_ALL && locale[0] != '\0') {
            copy_str(g_effective_numeric, sizeof(g_effective_numeric), real_res);
        }
        g_initialized = true;
    }
    pthread_mutex_unlock(&g_locale_lock);
    return real_res;
}

__attribute__((visibility("default")))
void *dlsym(void *handle, const char *symbol) {
    dlsym_fn real_dlsym = get_real_dlsym();
    if (real_dlsym == NULL) return NULL;

    if (t_in_dlsym == 0 && symbol != NULL && handle != RTLD_NEXT && strcmp(symbol, "setlocale") == 0) {
        if (handle == RTLD_DEFAULT) {
            return (void *)&setlocale;
        }
        /*
         * Only substitute our setlocale when the queried dlopen() handle
         * actually resolves to libc's setlocale (e.g. Box64's libc.so handle).
         */
        setlocale_fn real_setlocale = get_real_setlocale();
        t_in_dlsym++;
        void *resolved = real_dlsym(handle, symbol);
        t_in_dlsym--;
        if (resolved != NULL && (resolved == (void *)real_setlocale || resolved == (void *)&setlocale)) {
            return (void *)&setlocale;
        }
        return resolved;
    }

    t_in_dlsym++;
    void *res = real_dlsym(handle, symbol);
    t_in_dlsym--;
    return res;
}
