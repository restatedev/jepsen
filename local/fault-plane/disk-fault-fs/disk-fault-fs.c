/*
 * Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
 *
 * Minimal FUSE3 passthrough filesystem with dynamic EBS / disk fault injection
 * and persistent live I/O telemetry exported outside the mount.
 *
 * Usage:
 *   disk-fault-fs <backing-dir> <control-file> <stats-file> <mountpoint> [fuse-opts...]
 */

#define FUSE_USE_VERSION 31
#define _GNU_SOURCE

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fuse3/fuse.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

typedef struct {
    int pause;
    int delay_ms;
    int fsync_delay_ms;
    int error_errno;
    int error_prob;
    int error_reads;
    int read_only;
    int lazyfs;
    char path_prefix[256];
} fault_cfg_t;

typedef struct dirty_chunk {
    char path[PATH_MAX];
    off_t off;
    size_t len;
    unsigned char *data;
    struct dirty_chunk *next;
} dirty_chunk_t;

typedef struct {
    int fd;
    char path[PATH_MAX];
} df_handle_t;

static char g_backing[PATH_MAX];
static char g_control[PATH_MAX];
static char g_stats[PATH_MAX];

static pthread_mutex_t g_cfg_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_stats_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_dirty_mu = PTHREAD_MUTEX_INITIALIZER;
static dirty_chunk_t *g_dirty_head = NULL;
static dirty_chunk_t *g_dirty_tail = NULL;
static size_t g_dirty_bytes = 0;
static const size_t kMaxDirtyBytes = 64u * 1024u * 1024u;

static fault_cfg_t g_cfg = {0};
static struct timespec g_last_check = {0, 0};
static struct timespec g_last_mtime = {0, 0};
static unsigned int g_rng_seed = 0x9e3779b9u;

static atomic_ulong g_cfg_gen = 0;
static atomic_ulong g_stats_seq = 1;
static atomic_ulong g_flush_req = 0;
static atomic_ulong g_flush_ack = 0;
static atomic_ulong g_ops_read = 0;
static atomic_ulong g_ops_write = 0;
static atomic_ulong g_ops_fsync = 0;
static atomic_ulong g_ops_meta = 0;
static atomic_ulong g_paused_ops = 0;
static atomic_long  g_in_flight_paused = 0;
static atomic_ulong g_blocked_ms = 0;
static atomic_ulong g_delayed_ops = 0;
static atomic_ulong g_errors_injected = 0;
static atomic_ulong g_lazyfs_buffered = 0;
static atomic_ulong g_lazyfs_flushed = 0;
static atomic_long  g_lazyfs_pending = 0;

static void sleep_ms(int ms) {
    if (ms <= 0) return;
    struct timespec req, rem;
    req.tv_sec = ms / 1000;
    req.tv_nsec = (long)(ms % 1000) * 1000000L;
    while (nanosleep(&req, &rem) < 0 && errno == EINTR) {
        req = rem;
    }
}

static long elapsed_ms(const struct timespec *a, const struct timespec *b) {
    return (b->tv_sec - a->tv_sec) * 1000L + (b->tv_nsec - a->tv_nsec) / 1000000L;
}

static void mark_stats_changed(void) {
    atomic_fetch_add_explicit(&g_stats_seq, 1, memory_order_release);
}

static void write_stats_file(unsigned long ack_flush, int update_ack) {
    pthread_mutex_lock(&g_stats_mu);
    unsigned long eff_ack = update_ack ? ack_flush : atomic_load(&g_flush_ack);
    char tmp[PATH_MAX];
    int n = snprintf(tmp, sizeof(tmp), "%s.tmp", g_stats);
    if (n > 0 && (size_t)n < sizeof(tmp)) {
        FILE *f = fopen(tmp, "w");
        if (f) {
            fprintf(f,
                    "{\"cfg_gen\":%lu,\"stats_seq\":%lu,\"flush_ack\":%lu,"
                    "\"ops_read\":%lu,\"ops_write\":%lu,\"ops_fsync\":%lu,"
                    "\"ops_meta\":%lu,\"paused_ops\":%lu,\"in_flight_paused\":%ld,"
                    "\"blocked_ms\":%lu,\"delayed_ops\":%lu,\"errors_injected\":%lu,"
                    "\"lazyfs_buffered\":%lu,\"lazyfs_flushed\":%lu,\"lazyfs_pending\":%ld}\n",
                    atomic_load(&g_cfg_gen),
                    atomic_load(&g_stats_seq),
                    eff_ack,
                    atomic_load(&g_ops_read),
                    atomic_load(&g_ops_write),
                    atomic_load(&g_ops_fsync),
                    atomic_load(&g_ops_meta),
                    atomic_load(&g_paused_ops),
                    atomic_load(&g_in_flight_paused),
                    atomic_load(&g_blocked_ms),
                    atomic_load(&g_delayed_ops),
                    atomic_load(&g_errors_injected),
                    atomic_load(&g_lazyfs_buffered),
                    atomic_load(&g_lazyfs_flushed),
                    atomic_load(&g_lazyfs_pending));
            fflush(f);
            fclose(f);
            rename(tmp, g_stats);
        }
    }
    if (update_ack) {
        atomic_store(&g_flush_ack, ack_flush);
    }
    pthread_mutex_unlock(&g_stats_mu);
}

static void *stats_thread(void *arg) {
    (void)arg;
    unsigned long last_seq = 0;
    unsigned long last_flush = 0;
    while (1) {
        unsigned long cur_seq = atomic_load_explicit(&g_stats_seq, memory_order_acquire);
        unsigned long cur_flush = atomic_load_explicit(&g_flush_req, memory_order_acquire);
        if (cur_seq != last_seq || cur_flush != last_flush) {
            last_seq = cur_seq;
            last_flush = cur_flush;
            write_stats_file(cur_flush, 1);
        }
        sleep_ms(20);
    }
    return NULL;
}

static void handle_sigusr1(int sig) {
    (void)sig;
    atomic_fetch_add_explicit(&g_flush_req, 1, memory_order_release);
}

static int flush_dirty_chunks(const char *only_path);

static void reload_cfg_locked(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    if (elapsed_ms(&g_last_check, &now) < 20) return;
    g_last_check = now;

    struct stat st;
    if (stat(g_control, &st) != 0) {
        if (g_last_mtime.tv_sec != 0 || g_last_mtime.tv_nsec != 0) {
            int was_lazyfs = g_cfg.lazyfs;
            memset(&g_cfg, 0, sizeof(g_cfg));
            g_last_mtime.tv_sec = 0;
            g_last_mtime.tv_nsec = 0;
            atomic_fetch_add(&g_cfg_gen, 1);
            mark_stats_changed();
            if (was_lazyfs) flush_dirty_chunks(NULL);
        }
        return;
    }

    if (st.st_mtim.tv_sec == g_last_mtime.tv_sec &&
        st.st_mtim.tv_nsec == g_last_mtime.tv_nsec) {
        return;
    }
    g_last_mtime = st.st_mtim;

    int was_lazyfs = g_cfg.lazyfs;
    fault_cfg_t next = {0};
    FILE *f = fopen(g_control, "r");
    if (f) {
        char line[512];
        while (fgets(line, sizeof(line), f)) {
            char key[64];
            char sval[256];
            if (sscanf(line, " %63[^=]=%255[^\r\n]", key, sval) == 2) {
                int val = atoi(sval);
                if (strcmp(key, "pause") == 0) next.pause = val;
                else if (strcmp(key, "delay_ms") == 0) next.delay_ms = val;
                else if (strcmp(key, "fsync_delay_ms") == 0) next.fsync_delay_ms = val;
                else if (strcmp(key, "error_errno") == 0) next.error_errno = val;
                else if (strcmp(key, "error_prob") == 0) next.error_prob = val;
                else if (strcmp(key, "error_reads") == 0) next.error_reads = val;
                else if (strcmp(key, "read_only") == 0) next.read_only = val;
                else if (strcmp(key, "lazyfs") == 0) next.lazyfs = val;
                else if (strcmp(key, "path_prefix") == 0) {
                    snprintf(next.path_prefix, sizeof(next.path_prefix), "%s", sval);
                }
            }
        }
        fclose(f);
    }
    g_cfg = next;
    atomic_fetch_add(&g_cfg_gen, 1);
    mark_stats_changed();
    if (was_lazyfs && !next.lazyfs) {
        flush_dirty_chunks(NULL);
    }
}

static fault_cfg_t get_cfg(void) {
    pthread_mutex_lock(&g_cfg_mu);
    reload_cfg_locked();
    fault_cfg_t copy = g_cfg;
    pthread_mutex_unlock(&g_cfg_mu);
    return copy;
}

static int should_fail_prob(int prob_pct) {
    if (prob_pct <= 0) return 0;
    if (prob_pct >= 100) return 1;
    pthread_mutex_lock(&g_cfg_mu);
    int r = (int)(rand_r(&g_rng_seed) % 100);
    pthread_mutex_unlock(&g_cfg_mu);
    return r < prob_pct;
}

static int path_matches(const fault_cfg_t *cfg, const char *path) {
    if (cfg->path_prefix[0] == '\0') return 1;
    if (!path) return 1;
    return strstr(path, cfg->path_prefix) != NULL;
}

static int apply_fault(const char *path, int is_write, int is_fsync) {
    fault_cfg_t cfg = get_cfg();
    if (!path_matches(&cfg, path)) return 0;

    if (cfg.pause) {
        struct timespec t0, t1;
        clock_gettime(CLOCK_MONOTONIC, &t0);
        atomic_fetch_add(&g_paused_ops, 1);
        atomic_fetch_add(&g_in_flight_paused, 1);
        mark_stats_changed();
        while (cfg.pause && path_matches(&cfg, path)) {
            sleep_ms(25);
            cfg = get_cfg();
        }
        clock_gettime(CLOCK_MONOTONIC, &t1);
        long ms = elapsed_ms(&t0, &t1);
        if (ms > 0) atomic_fetch_add(&g_blocked_ms, (unsigned long)ms);
        atomic_fetch_sub(&g_in_flight_paused, 1);
        mark_stats_changed();
    }

    int total_delay = cfg.delay_ms + (is_fsync ? cfg.fsync_delay_ms : 0);
    if (total_delay > 0) {
        atomic_fetch_add(&g_delayed_ops, 1);
        mark_stats_changed();
        sleep_ms(total_delay);
        atomic_fetch_add(&g_blocked_ms, (unsigned long)total_delay);
        mark_stats_changed();
    }

    if (is_write && cfg.read_only) {
        atomic_fetch_add(&g_errors_injected, 1);
        mark_stats_changed();
        /* Persist error count immediately in case caller aborts on EROFS */
        write_stats_file(0, 0);
        return -EROFS;
    }

    if (cfg.error_errno > 0 && cfg.error_prob > 0) {
        if (is_write || cfg.error_reads) {
            if (should_fail_prob(cfg.error_prob)) {
                atomic_fetch_add(&g_errors_injected, 1);
                mark_stats_changed();
                /* Persist error count immediately in case caller aborts on EIO */
                write_stats_file(0, 0);
                return -cfg.error_errno;
            }
        }
    }
    return 0;
}

static int full_path(char out[PATH_MAX], const char *path) {
    int n;
    if (strcmp(path, "/") == 0) {
        n = snprintf(out, PATH_MAX, "%s", g_backing);
    } else {
        n = snprintf(out, PATH_MAX, "%s%s", g_backing, path);
    }
    if (n < 0 || n >= PATH_MAX) return -ENAMETOOLONG;
    return 0;
}

static int write_chunk_to_backing(const dirty_chunk_t *c) {
    char p[PATH_MAX];
    int pe = full_path(p, c->path);
    if (pe) return pe;
    /* Open without O_APPEND so pwrite() honours exact c->off on Linux. */
    int fd = open(p, O_WRONLY);
    if (fd < 0) return -errno;
    size_t done = 0;
    int err = 0;
    while (done < c->len) {
        ssize_t w = pwrite(fd, c->data + done, c->len - done, c->off + (off_t)done);
        if (w < 0) {
            err = -errno;
            break;
        }
        if (w == 0) {
            err = -EIO;
            break;
        }
        done += (size_t)w;
    }
    if (close(fd) < 0 && err == 0) {
        err = -errno;
    }
    return err;
}

static int flush_dirty_chunks(const char *only_path) {
    int err = 0;
    int flushed_any = 0;

    /* Hold g_dirty_mu across writeback so chunks remain visible to concurrent readers,
     * flushes never reorder, concurrent fsyncs serialize cleanly, and failed writes
     * leave chunks intact instead of silently discarding data. */
    pthread_mutex_lock(&g_dirty_mu);
    dirty_chunk_t *prev = NULL;
    dirty_chunk_t *cur = g_dirty_head;
    while (cur) {
        dirty_chunk_t *next = cur->next;
        if (!only_path || strcmp(cur->path, only_path) == 0) {
            /* Decrement pending and persist stats BEFORE writing to the backing file so a
             * SIGKILL mid-flush can never overcount an already-written chunk as dropped. */
            atomic_fetch_sub(&g_lazyfs_pending, 1);
            mark_stats_changed();
            write_stats_file(0, 0);

            int werr = write_chunk_to_backing(cur);
            if (werr != 0) {
                atomic_fetch_add(&g_lazyfs_pending, 1);
                mark_stats_changed();
                write_stats_file(0, 0);
                err = werr;
                break;
            }
            if (prev) prev->next = next;
            else g_dirty_head = next;
            if (g_dirty_tail == cur) g_dirty_tail = prev;
            g_dirty_bytes -= cur->len;
            atomic_fetch_add(&g_lazyfs_flushed, 1);
            free(cur->data);
            free(cur);
            flushed_any = 1;
        } else {
            prev = cur;
        }
        cur = next;
    }
    pthread_mutex_unlock(&g_dirty_mu);

    if (flushed_any) {
        mark_stats_changed();
        write_stats_file(0, 0);
    }
    return err;
}

static void drop_dirty_path(const char *path) {
    int dropped_any = 0;
    pthread_mutex_lock(&g_dirty_mu);
    dirty_chunk_t *prev = NULL;
    dirty_chunk_t *cur = g_dirty_head;
    while (cur) {
        dirty_chunk_t *next = cur->next;
        if (strcmp(cur->path, path) == 0) {
            if (prev) prev->next = next;
            else g_dirty_head = next;
            if (g_dirty_tail == cur) g_dirty_tail = prev;
            g_dirty_bytes -= cur->len;
            atomic_fetch_sub(&g_lazyfs_pending, 1);
            free(cur->data);
            free(cur);
            dropped_any = 1;
        } else {
            prev = cur;
        }
        cur = next;
    }
    pthread_mutex_unlock(&g_dirty_mu);
    if (dropped_any) {
        mark_stats_changed();
        write_stats_file(0, 0);
    }
}

static void rename_dirty_path(const char *from, const char *to) {
    pthread_mutex_lock(&g_dirty_mu);
    for (dirty_chunk_t *c = g_dirty_head; c; c = c->next) {
        if (strcmp(c->path, from) == 0) {
            snprintf(c->path, sizeof(c->path), "%s", to);
        }
    }
    pthread_mutex_unlock(&g_dirty_mu);
}

static int buffer_dirty_write(const char *path, const char *buf, size_t size, off_t offset) {
    if (size == 0) return 0;
    dirty_chunk_t *c = calloc(1, sizeof(*c));
    if (!c) return -ENOMEM;
    c->data = malloc(size);
    if (!c->data) {
        free(c);
        return -ENOMEM;
    }
    snprintf(c->path, sizeof(c->path), "%s", path);
    c->off = offset;
    c->len = size;
    memcpy(c->data, buf, size);

    int need_flush = 0;
    pthread_mutex_lock(&g_dirty_mu);
    if (g_dirty_bytes + size > kMaxDirtyBytes) {
        need_flush = 1;
    } else {
        if (g_dirty_tail) g_dirty_tail->next = c;
        else g_dirty_head = c;
        g_dirty_tail = c;
        g_dirty_bytes += size;
    }
    pthread_mutex_unlock(&g_dirty_mu);

    if (need_flush) {
        flush_dirty_chunks(NULL);
        pthread_mutex_lock(&g_dirty_mu);
        if (g_dirty_tail) g_dirty_tail->next = c;
        else g_dirty_head = c;
        g_dirty_tail = c;
        g_dirty_bytes += size;
        pthread_mutex_unlock(&g_dirty_mu);
    }

    atomic_fetch_add(&g_lazyfs_buffered, 1);
    atomic_fetch_add(&g_lazyfs_pending, 1);
    mark_stats_changed();
    write_stats_file(0, 0);
    return (int)size;
}

static off_t dirty_max_size_locked(const char *path, off_t base_size) {
    off_t sz = base_size;
    for (dirty_chunk_t *c = g_dirty_head; c; c = c->next) {
        if (strcmp(c->path, path) == 0) {
            off_t end = c->off + (off_t)c->len;
            if (end > sz) sz = end;
        }
    }
    return sz;
}

static ssize_t overlay_dirty_read_locked(const char *path, char *buf, size_t size, off_t offset, ssize_t base_read) {
    ssize_t out_len = base_read;
    for (dirty_chunk_t *c = g_dirty_head; c; c = c->next) {
        if (strcmp(c->path, path) != 0) continue;
        off_t c_start = c->off;
        off_t c_end = c->off + (off_t)c->len;
        off_t r_start = offset;
        off_t r_end = offset + (off_t)size;
        if (c_end <= r_start || c_start >= r_end) continue;
        off_t ov_start = c_start > r_start ? c_start : r_start;
        off_t ov_end = c_end < r_end ? c_end : r_end;
        size_t dst_off = (size_t)(ov_start - r_start);
        size_t src_off = (size_t)(ov_start - c_start);
        size_t n = (size_t)(ov_end - ov_start);
        if ((ssize_t)dst_off > out_len) {
            memset(buf + out_len, 0, dst_off - (size_t)out_len);
        }
        memcpy(buf + dst_off, c->data + src_off, n);
        if ((ssize_t)(dst_off + n) > out_len) {
            out_len = (ssize_t)(dst_off + n);
        }
    }
    return out_len;
}

static void *df_init(struct fuse_conn_info *conn, struct fuse_config *cfg) {
    (void)conn;
    cfg->use_ino = 1;
    cfg->entry_timeout = 0;
    cfg->attr_timeout = 0;
    cfg->negative_timeout = 0;
    cfg->nullpath_ok = 0;
    cfg->direct_io = 1;
    return NULL;
}

static int df_getattr(const char *path, struct stat *stbuf, struct fuse_file_info *fi) {
    (void)fi;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    pthread_mutex_lock(&g_dirty_mu);
    if (lstat(p, stbuf) == -1) {
        int e = errno;
        pthread_mutex_unlock(&g_dirty_mu);
        return -e;
    }
    if (S_ISREG(stbuf->st_mode)) {
        stbuf->st_size = dirty_max_size_locked(path, stbuf->st_size);
    }
    pthread_mutex_unlock(&g_dirty_mu);
    return 0;
}

static int df_access(const char *path, int mask) {
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    if (access(p, mask) == -1) return -errno;
    return 0;
}

static int df_readlink(const char *path, char *buf, size_t size) {
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    ssize_t res = readlink(p, buf, size - 1);
    if (res == -1) return -errno;
    buf[res] = '\0';
    return 0;
}

static int df_readdir(const char *path, void *buf, fuse_fill_dir_t filler,
                      off_t offset, struct fuse_file_info *fi,
                      enum fuse_readdir_flags flags) {
    (void)offset;
    (void)fi;
    (void)flags;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    DIR *dp = opendir(p);
    if (!dp) return -errno;
    struct dirent *de;
    while ((de = readdir(dp)) != NULL) {
        struct stat st;
        memset(&st, 0, sizeof(st));
        st.st_ino = de->d_ino;
        st.st_mode = de->d_type << 12;
        if (filler(buf, de->d_name, &st, 0, 0)) break;
    }
    closedir(dp);
    return 0;
}

static int df_mknod(const char *path, mode_t mode, dev_t rdev) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    int res = S_ISFIFO(mode) ? mkfifo(p, mode) : mknod(p, mode, rdev);
    if (res == -1) return -errno;
    return 0;
}

static int df_mkdir(const char *path, mode_t mode) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    if (mkdir(p, mode) == -1) return -errno;
    return 0;
}

static int df_unlink(const char *path) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    drop_dirty_path(path);
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    if (unlink(p) == -1) return -errno;
    return 0;
}

static int df_rmdir(const char *path) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    if (rmdir(p) == -1) return -errno;
    return 0;
}

static int df_symlink(const char *from, const char *to) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(to, 1, 0);
    if (err) return err;
    char pto[PATH_MAX];
    int pe = full_path(pto, to);
    if (pe) return pe;
    if (symlink(from, pto) == -1) return -errno;
    return 0;
}

static int df_rename(const char *from, const char *to, unsigned int flags) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(to, 1, 0);
    if (err) return err;
    char pfrom[PATH_MAX], pto[PATH_MAX];
    int pe = full_path(pfrom, from);
    if (pe) return pe;
    pe = full_path(pto, to);
    if (pe) return pe;
    int res = flags ? (int)syscall(SYS_renameat2, AT_FDCWD, pfrom, AT_FDCWD, pto, flags) : rename(pfrom, pto);
    if (res == -1) return -errno;
    /* Drop obsolete destination chunks before moving source chunks onto `to`. */
    drop_dirty_path(to);
    rename_dirty_path(from, to);
    return 0;
}

static int df_link(const char *from, const char *to) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(to, 1, 0);
    if (err) return err;
    char pfrom[PATH_MAX], pto[PATH_MAX];
    int pe = full_path(pfrom, from);
    if (pe) return pe;
    pe = full_path(pto, to);
    if (pe) return pe;
    if (link(pfrom, pto) == -1) return -errno;
    return 0;
}

static int df_chmod(const char *path, mode_t mode, struct fuse_file_info *fi) {
    (void)fi;
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    if (chmod(p, mode) == -1) return -errno;
    return 0;
}

static int df_chown(const char *path, uid_t uid, gid_t gid, struct fuse_file_info *fi) {
    (void)fi;
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    if (lchown(p, uid, gid) == -1) return -errno;
    return 0;
}

static int df_truncate(const char *path, off_t size, struct fuse_file_info *fi) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    int ferr = flush_dirty_chunks(path);
    if (ferr) return ferr;
    int res;
    if (fi && fi->fh) {
        df_handle_t *h = (df_handle_t *)(uintptr_t)fi->fh;
        res = ftruncate(h->fd, size);
    } else {
        char p[PATH_MAX];
        int pe = full_path(p, path);
        if (pe) return pe;
        res = truncate(p, size);
    }
    if (res == -1) return -errno;
    return 0;
}

static int df_utimens(const char *path, const struct timespec ts[2], struct fuse_file_info *fi) {
    (void)fi;
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    if (utimensat(AT_FDCWD, p, ts, AT_SYMLINK_NOFOLLOW) == -1) return -errno;
    return 0;
}

static int df_create(const char *path, mode_t mode, struct fuse_file_info *fi) {
    atomic_fetch_add(&g_ops_meta, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 0);
    if (err) return err;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    int fd = open(p, fi->flags, mode);
    if (fd == -1) return -errno;
    df_handle_t *h = calloc(1, sizeof(*h));
    if (!h) {
        close(fd);
        return -ENOMEM;
    }
    h->fd = fd;
    snprintf(h->path, sizeof(h->path), "%s", path);
    fi->fh = (uint64_t)(uintptr_t)h;
    fi->direct_io = 1;
    return 0;
}

static int df_open(const char *path, struct fuse_file_info *fi) {
    int is_write = (fi->flags & (O_WRONLY | O_RDWR | O_CREAT | O_TRUNC | O_APPEND)) != 0;
    if (is_write) {
        atomic_fetch_add(&g_ops_meta, 1);
        mark_stats_changed();
        int err = apply_fault(path, 1, 0);
        if (err) return err;
    }
    if (fi->flags & O_TRUNC) {
        drop_dirty_path(path);
    }
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    int fd = open(p, fi->flags);
    if (fd == -1) return -errno;
    df_handle_t *h = calloc(1, sizeof(*h));
    if (!h) {
        close(fd);
        return -ENOMEM;
    }
    h->fd = fd;
    snprintf(h->path, sizeof(h->path), "%s", path);
    fi->fh = (uint64_t)(uintptr_t)h;
    fi->direct_io = 1;
    return 0;
}

static int df_read(const char *path, char *buf, size_t size, off_t offset,
                   struct fuse_file_info *fi) {
    df_handle_t *h = (df_handle_t *)(uintptr_t)fi->fh;
    const char *p = path ? path : h->path;
    atomic_fetch_add(&g_ops_read, 1);
    mark_stats_changed();
    int err = apply_fault(p, 0, 0);
    if (err) return err;
    /* Hold g_dirty_mu across both pread and dirty overlay so a concurrent flush
     * can never make a completed write momentarily invisible to readers. */
    pthread_mutex_lock(&g_dirty_mu);
    ssize_t res = pread(h->fd, buf, size, offset);
    if (res == -1) {
        int e = errno;
        pthread_mutex_unlock(&g_dirty_mu);
        return -e;
    }
    res = overlay_dirty_read_locked(p, buf, size, offset, res);
    pthread_mutex_unlock(&g_dirty_mu);
    return (int)res;
}

static int df_write(const char *path, const char *buf, size_t size, off_t offset,
                    struct fuse_file_info *fi) {
    df_handle_t *h = (df_handle_t *)(uintptr_t)fi->fh;
    const char *p = path ? path : h->path;
    atomic_fetch_add(&g_ops_write, 1);
    mark_stats_changed();
    int err = apply_fault(p, 1, 0);
    if (err) return err;
    fault_cfg_t cfg = get_cfg();
    if (cfg.lazyfs && path_matches(&cfg, p)) {
        return buffer_dirty_write(p, buf, size, offset);
    }
    ssize_t res = pwrite(h->fd, buf, size, offset);
    if (res == -1) return -errno;
    return (int)res;
}

static int df_statfs(const char *path, struct statvfs *stbuf) {
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    if (statvfs(p, stbuf) == -1) return -errno;
    return 0;
}

static int df_release(const char *path, struct fuse_file_info *fi) {
    (void)path;
    df_handle_t *h = (df_handle_t *)(uintptr_t)fi->fh;
    if (h) {
        close(h->fd);
        free(h);
    }
    return 0;
}

static int df_fsync(const char *path, int isdatasync, struct fuse_file_info *fi) {
    df_handle_t *h = (df_handle_t *)(uintptr_t)fi->fh;
    const char *p = path ? path : h->path;
    atomic_fetch_add(&g_ops_fsync, 1);
    mark_stats_changed();
    int err = apply_fault(p, 1, 1);
    if (err) return err;
    int ferr = flush_dirty_chunks(p);
    if (ferr) return ferr;
    int res = isdatasync ? fdatasync(h->fd) : fsync(h->fd);
    if (res == -1) return -errno;
    return 0;
}

static int df_fsyncdir(const char *path, int isdatasync, struct fuse_file_info *fi) {
    (void)fi;
    atomic_fetch_add(&g_ops_fsync, 1);
    mark_stats_changed();
    int err = apply_fault(path, 1, 1);
    if (err) return err;
    char p[PATH_MAX];
    int pe = full_path(p, path);
    if (pe) return pe;
    int fd = open(p, O_RDONLY | O_DIRECTORY);
    if (fd == -1) return -errno;
    int res = isdatasync ? fdatasync(fd) : fsync(fd);
    int saved = errno;
    close(fd);
    if (res == -1) return -saved;
    return 0;
}

static int df_fallocate(const char *path, int mode, off_t offset, off_t length,
                        struct fuse_file_info *fi) {
    df_handle_t *h = (df_handle_t *)(uintptr_t)fi->fh;
    const char *p = path ? path : h->path;
    atomic_fetch_add(&g_ops_write, 1);
    mark_stats_changed();
    int err = apply_fault(p, 1, 0);
    if (err) return err;
    if (fallocate(h->fd, mode, offset, length) == -1) return -errno;
    return 0;
}

static int df_flock(const char *path, struct fuse_file_info *fi, int op) {
    (void)path;
    df_handle_t *h = (df_handle_t *)(uintptr_t)fi->fh;
    if (flock(h->fd, op) == -1) return -errno;
    return 0;
}

static const struct fuse_operations df_ops = {
    .init      = df_init,
    .getattr   = df_getattr,
    .access    = df_access,
    .readlink  = df_readlink,
    .readdir   = df_readdir,
    .mknod     = df_mknod,
    .mkdir     = df_mkdir,
    .unlink    = df_unlink,
    .rmdir     = df_rmdir,
    .symlink   = df_symlink,
    .rename    = df_rename,
    .link      = df_link,
    .chmod     = df_chmod,
    .chown     = df_chown,
    .truncate  = df_truncate,
    .utimens   = df_utimens,
    .create    = df_create,
    .open      = df_open,
    .read      = df_read,
    .write     = df_write,
    .statfs    = df_statfs,
    .release   = df_release,
    .fsync     = df_fsync,
    .fsyncdir  = df_fsyncdir,
    .fallocate = df_fallocate,
    .flock     = df_flock,
};

int main(int argc, char *argv[]) {
    if (argc < 5) {
        fprintf(stderr, "Usage: %s <backing-dir> <control-file> <stats-file> <mountpoint> [fuse-opts...]\n", argv[0]);
        return 2;
    }
    if (!realpath(argv[1], g_backing)) {
        perror("realpath backing-dir");
        return 1;
    }
    snprintf(g_control, sizeof(g_control), "%s", argv[2]);
    snprintf(g_stats, sizeof(g_stats), "%s", argv[3]);
    g_rng_seed ^= (unsigned int)time(NULL) ^ (unsigned int)getpid();

    signal(SIGUSR1, handle_sigusr1);
    write_stats_file(0, 1);

    pthread_t tid;
    if (pthread_create(&tid, NULL, stats_thread, NULL) == 0) {
        pthread_detach(tid);
    }

    int fuse_argc = argc - 3;
    char **fuse_argv = calloc((size_t)fuse_argc + 1, sizeof(char *));
    fuse_argv[0] = argv[0];
    for (int i = 4; i < argc; i++) {
        fuse_argv[i - 3] = argv[i];
    }

    int rc = fuse_main(fuse_argc, fuse_argv, &df_ops, NULL);
    free(fuse_argv);
    return rc;
}
