/*
 * Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
 *
 * Minimal LD_PRELOAD wall-clock skew library for Jepsen clock-fault injection.
 *
 * Intercepts CLOCK_REALTIME / CLOCK_REALTIME_COARSE (clock_gettime) and gettimeofday()
 * ONLY — never modifies CLOCK_MONOTONIC, so Tokio monotonic timers stay unaffected.
 * Note: callers computing absolute CLOCK_REALTIME deadlines (e.g., RocksDB's CondVar
 * TimedWait via gettimeofday) will observe the skewed offset against the real kernel clock.
 *
 * Control file (default /run/clock-skew/config):
 *   offset_ms=<signed int64>
 *
 * Telemetry file (default /restate-data-backing/clock-stats.json):
 *   {"offset_ms":..., "realtime_calls":..., "skewed_calls":...}
 */

#define _GNU_SOURCE

#include <dlfcn.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

typedef int (*clock_gettime_fn)(clockid_t, struct timespec *);
typedef int (*gettimeofday_fn)(struct timeval *, void *);

static clock_gettime_fn real_clock_gettime = NULL;
static gettimeofday_fn real_gettimeofday = NULL;

static pthread_once_t g_init_once = PTHREAD_ONCE_INIT;
static pthread_mutex_t g_cfg_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_stats_mu = PTHREAD_MUTEX_INITIALIZER;

static char g_cfg_path[512] = "/run/clock-skew/config";
static char g_stats_path[512] = "/restate-data-backing/clock-stats.json";

static atomic_llong g_offset_ms = 0;
static atomic_ulong g_realtime_calls = 0;
static atomic_ulong g_skewed_calls = 0;

static struct timespec g_last_check = {0, 0};
static struct timespec g_last_stats_write = {0, 0};
static struct timespec g_last_mtime = {0, 0};
static atomic_int g_stats_dirty = 0;

static void init_real_fns(void) {
    real_clock_gettime = (clock_gettime_fn)dlsym(RTLD_NEXT, "clock_gettime");
    real_gettimeofday = (gettimeofday_fn)dlsym(RTLD_NEXT, "gettimeofday");
    const char *cfg = getenv("CLOCK_SKEW_CONFIG");
    if (cfg && cfg[0]) {
        snprintf(g_cfg_path, sizeof(g_cfg_path), "%s", cfg);
    }
    const char *stats = getenv("CLOCK_SKEW_STATS");
    if (stats && stats[0]) {
        snprintf(g_stats_path, sizeof(g_stats_path), "%s", stats);
    }
}

static long mono_diff_ms(const struct timespec *a, const struct timespec *b) {
    return (b->tv_sec - a->tv_sec) * 1000L + (b->tv_nsec - a->tv_nsec) / 1000000L;
}

static void write_stats_now(void) {
    if (pthread_mutex_trylock(&g_stats_mu) != 0) return;
    char tmp[600];
    int n = snprintf(tmp, sizeof(tmp), "%s.tmp.%d", g_stats_path, (int)getpid());
    if (n > 0 && (size_t)n < sizeof(tmp)) {
        FILE *f = fopen(tmp, "w");
        if (f) {
            fprintf(f, "{\"offset_ms\":%lld,\"realtime_calls\":%lu,\"skewed_calls\":%lu}\n",
                    (long long)atomic_load_explicit(&g_offset_ms, memory_order_relaxed),
                    (unsigned long)atomic_load_explicit(&g_realtime_calls, memory_order_relaxed),
                    (unsigned long)atomic_load_explicit(&g_skewed_calls, memory_order_relaxed));
            fflush(f);
            fclose(f);
            rename(tmp, g_stats_path);
        }
    }
    pthread_mutex_unlock(&g_stats_mu);
}

static void maybe_reload_and_flush(void) {
    if (!real_clock_gettime) return;
    struct timespec now;
    if (real_clock_gettime(CLOCK_MONOTONIC, &now) != 0) return;

    if (pthread_mutex_trylock(&g_cfg_mu) != 0) return;

    int force_flush = 0;
    if (g_last_check.tv_sec == 0 || mono_diff_ms(&g_last_check, &now) >= 20) {
        g_last_check = now;
        struct stat st;
        if (stat(g_cfg_path, &st) == 0) {
            if (st.st_mtim.tv_sec != g_last_mtime.tv_sec ||
                st.st_mtim.tv_nsec != g_last_mtime.tv_nsec) {
                g_last_mtime = st.st_mtim;
                long long next_offset = 0;
                FILE *f = fopen(g_cfg_path, "r");
                if (f) {
                    char line[256];
                    while (fgets(line, sizeof(line), f)) {
                        long long v = 0;
                        if (sscanf(line, " offset_ms=%lld", &v) == 1) {
                            next_offset = v;
                        }
                    }
                    fclose(f);
                }
                atomic_store_explicit(&g_offset_ms, next_offset, memory_order_release);
                force_flush = 1;
            }
        } else if (g_last_mtime.tv_sec != 0 || g_last_mtime.tv_nsec != 0) {
            g_last_mtime.tv_sec = 0;
            g_last_mtime.tv_nsec = 0;
            atomic_store_explicit(&g_offset_ms, 0, memory_order_release);
            force_flush = 1;
        }
    }

    int dirty = atomic_load_explicit(&g_stats_dirty, memory_order_acquire);
    if (force_flush || (dirty && (g_last_stats_write.tv_sec == 0 ||
                                  mono_diff_ms(&g_last_stats_write, &now) >= 50))) {
        g_last_stats_write = now;
        atomic_store_explicit(&g_stats_dirty, 0, memory_order_release);
        pthread_mutex_unlock(&g_cfg_mu);
        write_stats_now();
        return;
    }

    pthread_mutex_unlock(&g_cfg_mu);
}

static void apply_offset_timespec(struct timespec *tp, long long offset_ms) {
    int64_t total_ns = (int64_t)tp->tv_sec * 1000000000LL + (int64_t)tp->tv_nsec + offset_ms * 1000000LL;
    if (total_ns < 0) total_ns = 0;
    tp->tv_sec = (time_t)(total_ns / 1000000000LL);
    tp->tv_nsec = (long)(total_ns % 1000000000LL);
}

static void apply_offset_timeval(struct timeval *tv, long long offset_ms) {
    int64_t total_us = (int64_t)tv->tv_sec * 1000000LL + (int64_t)tv->tv_usec + offset_ms * 1000LL;
    if (total_us < 0) total_us = 0;
    tv->tv_sec = (time_t)(total_us / 1000000LL);
    tv->tv_usec = (suseconds_t)(total_us % 1000000LL);
}

int clock_gettime(clockid_t clk_id, struct timespec *tp) {
    pthread_once(&g_init_once, init_real_fns);
    if (!real_clock_gettime) return -1;
    int rc = real_clock_gettime(clk_id, tp);
    if (rc == 0 && tp && (clk_id == CLOCK_REALTIME || clk_id == CLOCK_REALTIME_COARSE)) {
        atomic_fetch_add_explicit(&g_realtime_calls, 1, memory_order_relaxed);
        atomic_store_explicit(&g_stats_dirty, 1, memory_order_release);
        maybe_reload_and_flush();
        long long off = atomic_load_explicit(&g_offset_ms, memory_order_acquire);
        if (off != 0) {
            apply_offset_timespec(tp, off);
            atomic_fetch_add_explicit(&g_skewed_calls, 1, memory_order_relaxed);
        }
    }
    return rc;
}

int gettimeofday(struct timeval *tv, void *tz) {
    pthread_once(&g_init_once, init_real_fns);
    if (!real_gettimeofday) return -1;
    int rc = real_gettimeofday(tv, tz);
    if (rc == 0 && tv) {
        atomic_fetch_add_explicit(&g_realtime_calls, 1, memory_order_relaxed);
        atomic_store_explicit(&g_stats_dirty, 1, memory_order_release);
        maybe_reload_and_flush();
        long long off = atomic_load_explicit(&g_offset_ms, memory_order_acquire);
        if (off != 0) {
            apply_offset_timeval(tv, off);
            atomic_fetch_add_explicit(&g_skewed_calls, 1, memory_order_relaxed);
        }
    }
    return rc;
}
