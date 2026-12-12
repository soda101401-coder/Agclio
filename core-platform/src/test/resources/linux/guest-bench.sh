#!/bin/sh
# Deterministic PRoot vs Crest vs Burrow guest benchmark.
# Emits machine-parseable lines: agclio-bench:<metric>=<value>:<unit>
# Usage: sh guest-bench.sh [--work-dir <dir>] [--bind-dir <dir>]
set -eu

WORK_BASE="/tmp"
BIND_BASE=""
BIND_BENCH=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        --bind-dir)
            shift
            BIND_BASE=${1:?missing --bind-dir value}
            ;;
        --work-dir)
            shift
            WORK_BASE=${1:?missing --work-dir value}
            ;;
        *)
            printf 'Usage: %s [--work-dir <dir>] [--bind-dir <dir>]\n' "$0" >&2
            exit 2
            ;;
    esac
    shift
done

BENCH_DIR=$(mktemp -d "$WORK_BASE/agclio-bench.XXXXXX")
trap 'rm -rf "$BENCH_DIR"; if [ -n "$BIND_BENCH" ]; then rm -rf "$BIND_BENCH"; fi' EXIT
trap 'exit 1' INT TERM

emit_bench() {
    printf 'agclio-bench:%s=%s:%s\n' "$1" "$2" "$3"
}

now_ms() {
    if date +%s%3N >/dev/null 2>&1; then
        v=$(date +%s%3N)
        case "$v" in
            *[!0-9]*) ;;
            *) printf '%s\n' "$v"; return 0 ;;
        esac
    fi
    if command -v python3 >/dev/null 2>&1; then
        python3 -c 'import time; print(int(time.monotonic()*1000))'
        return 0
    fi
    printf '%s000\n' "$(date +%s)"
}

# Build C micro-benchmark helper when a C compiler is available so syscall
# timings reflect executor overhead rather than shell loop overhead.
USE_C_HELPER=0
if command -v cc >/dev/null 2>&1; then
    cat >"$BENCH_DIR/bench.c" <<'EOF'
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static double now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec * 1000.0 + (double)ts.tv_nsec / 1000000.0;
}

static const char *prefix = "";

static void emit(const char *name, double val, const char *unit) {
    printf("agclio-bench:%s%s=%.2f:%s\n", prefix, name, val, unit);
    fflush(stdout);
}

static void check_child(pid_t pid) {
    if (pid < 0) exit(1);
    int status;
    pid_t waited;
    do { waited = waitpid(pid, &status, 0); } while (waited < 0 && errno == EINTR);
    if (waited != pid || !WIFEXITED(status) || WEXITSTATUS(status) != 0) exit(1);
}

static void bench_exec_true(void) {
    const char *bin = access("/bin/true", X_OK) == 0 ? "/bin/true" : "/usr/bin/true";
    char *const argv[] = { (char *)bin, NULL };
    double t0 = now_ms();
    for (int i = 0; i < 200; i++) {
        pid_t pid = fork();
        if (pid == 0) {
            execv(bin, argv);
            _exit(127);
        }
        check_child(pid);
    }
    emit("exec_true_ms", now_ms() - t0, "ms");
}

static void bench_stat_10k(const char *dir) {
    char path[PATH_MAX];
    snprintf(path, sizeof(path), "%s/stat_target", dir);
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, 0600);
    if (fd < 0 || write(fd, "ok\n", 3) != 3) exit(1);
    struct stat st;
    double t0 = now_ms();
    for (int i = 0; i < 10000; i++) {
        if (stat(path, &st) != 0) exit(1);
    }
    emit("stat_10k_ms", now_ms() - t0, "ms");
    t0 = now_ms();
    for (int i = 0; i < 10000; i++) {
        if (fstat(fd, &st) != 0 || st.st_nlink != 1) exit(1);
    }
    emit("fstat_10k_ms", now_ms() - t0, "ms");
    close(fd);
    unlink(path);
}

static void bench_open_read_close_5k(const char *dir) {
    char path[PATH_MAX];
    snprintf(path, sizeof(path), "%s/orc_target", dir);
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, 0600);
    const char payload[] = "agclio-benchmark-payload-0123456789\n";
    if (fd < 0 || write(fd, payload, sizeof(payload)) != (ssize_t)sizeof(payload)) exit(1);
    close(fd);
    char buf[64];
    double t0 = now_ms();
    for (int i = 0; i < 5000; i++) {
        int rfd = open(path, O_RDONLY);
        if (rfd < 0 || read(rfd, buf, sizeof(buf)) != (ssize_t)sizeof(payload) || close(rfd) != 0) exit(1);
    }
    emit("open_read_close_5k_ms", now_ms() - t0, "ms");
    unlink(path);
}

static void bench_fork_pipe_200(void) {
    double t0 = now_ms();
    for (int i = 0; i < 200; i++) {
        int fds[2];
        if (pipe(fds) != 0) exit(1);
        pid_t pid = fork();
        if (pid == 0) {
            close(fds[0]);
            (void)!write(fds[1], "P", 1);
            close(fds[1]);
            _exit(0);
        }
        close(fds[1]);
        char c = 0;
        ssize_t received = read(fds[0], &c, 1);
        close(fds[0]);
        check_child(pid);
        if (received != 1 || c != 'P') exit(1);
    }
    emit("fork_pipe_200_ms", now_ms() - t0, "ms");
}

static void walk_dir(const char *path, long *count) {
    DIR *dp = opendir(path);
    if (!dp) return;
    struct dirent *ent;
    char child[PATH_MAX];
    struct stat st;
    while ((ent = readdir(dp)) != NULL) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        snprintf(child, sizeof(child), "%s/%s", path, ent->d_name);
        if (lstat(child, &st) == 0) {
            (*count)++;
            if (S_ISDIR(st.st_mode)) walk_dir(child, count);
        }
    }
    closedir(dp);
}

static void bench_tree_walk(const char *dir) {
    char root[PATH_MAX];
    char sub[PATH_MAX];
    char file[PATH_MAX];
    snprintf(root, sizeof(root), "%s/tree", dir);
    mkdir(root, 0700);
    /* 20 directories x 25 files = 500 small files */
    for (int d = 0; d < 20; d++) {
        snprintf(sub, sizeof(sub), "%s/d%02d", root, d);
        mkdir(sub, 0700);
        for (int f = 0; f < 25; f++) {
            snprintf(file, sizeof(file), "%s/f%02d.txt", sub, f);
            int fd = open(file, O_CREAT | O_WRONLY | O_TRUNC, 0600);
            if (fd >= 0) {
                (void)!write(fd, "small-file\n", 11);
                close(fd);
            }
        }
    }
    long count = 0;
    double t0 = now_ms();
    walk_dir(root, &count);
    double elapsed = now_ms() - t0;
    if (count != 520) exit(1);
    emit("tree_walk_ms", elapsed, "ms");
}

static void bench_seq_io_64mb(const char *dir) {
    const size_t total_bytes = 64UL * 1024UL * 1024UL;
    const size_t chunk_size = 256UL * 1024UL;
    unsigned char *buf = malloc(chunk_size);
    if (!buf) exit(1);
    memset(buf, 0x5A, chunk_size);

    char path[PATH_MAX];
    snprintf(path, sizeof(path), "%s/seq64.bin", dir);

    double t0 = now_ms();
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, 0600);
    if (fd < 0) exit(1);
    size_t remaining = total_bytes;
    while (remaining > 0) {
        ssize_t n = write(fd, buf, remaining < chunk_size ? remaining : chunk_size);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) exit(1);
        remaining -= (size_t)n;
    }
    if (fsync(fd) != 0 || close(fd) != 0) exit(1);
    fd = open(path, O_RDONLY);
    if (fd < 0) exit(1);
    remaining = total_bytes;
    while (remaining > 0) {
        ssize_t n = read(fd, buf, remaining < chunk_size ? remaining : chunk_size);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) exit(1);
        remaining -= (size_t)n;
    }
    if (close(fd) != 0) exit(1);
    double elapsed_s = (now_ms() - t0) / 1000.0;
    if (elapsed_s < 0.001) elapsed_s = 0.001;
    /* 64 MB written + 64 MB read = 128 MB total transferred */
    double mbps = 128.0 / elapsed_s;
    emit("seq_io_mbps", mbps, "MB/s");

    free(buf);
    unlink(path);
}

int main(int argc, char **argv) {
    if (argc != 2 && argc != 3) return 2;
    bench_exec_true();
    bench_stat_10k(argv[1]);
    bench_open_read_close_5k(argv[1]);
    bench_fork_pipe_200();
    bench_tree_walk(argv[1]);
    bench_seq_io_64mb(argv[1]);
    if (argc == 3) {
        /* The helper stays on rootfs, even if the project bind is noexec. */
        if (chdir(argv[2]) != 0) return 1;
        prefix = "bind_";
        bench_stat_10k(".");
        bench_open_read_close_5k(".");
        bench_tree_walk(".");
    }
    return 0;
}
EOF
    if cc -O2 "$BENCH_DIR/bench.c" -o "$BENCH_DIR/bench" 2>/dev/null; then
        USE_C_HELPER=1
    fi
fi

if [ "$USE_C_HELPER" -eq 1 ]; then
    if [ -n "$BIND_BASE" ]; then
        BIND_BENCH=$(mktemp -d "$BIND_BASE/agclio-bench.XXXXXX")
        "$BENCH_DIR/bench" "$BENCH_DIR" "$BIND_BENCH"
    else
        "$BENCH_DIR/bench" "$BENCH_DIR"
    fi
else
    # Pure shell fallback when no C compiler is installed in guest
    t0=$(now_ms)
    i=0
    while [ "$i" -lt 200 ]; do
        /bin/true
        i=$((i + 1))
    done
    t1=$(now_ms)
    emit_bench "exec_true_ms" "$((t1 - t0))" "ms"

    touch "$BENCH_DIR/stat_target"
    t0=$(now_ms)
    i=0
    while [ "$i" -lt 10000 ]; do
        test -e "$BENCH_DIR/stat_target"
        i=$((i + 1))
    done
    t1=$(now_ms)
    emit_bench "stat_10k_ms" "$((t1 - t0))" "ms"

    printf 'agclio-benchmark-payload\n' >"$BENCH_DIR/orc_target"
    t0=$(now_ms)
    i=0
    while [ "$i" -lt 5000 ]; do
        read -r _line <"$BENCH_DIR/orc_target"
        i=$((i + 1))
    done
    t1=$(now_ms)
    emit_bench "open_read_close_5k_ms" "$((t1 - t0))" "ms"

    t0=$(now_ms)
    i=0
    while [ "$i" -lt 200 ]; do
        _v=$(printf P)
        i=$((i + 1))
    done
    t1=$(now_ms)
    emit_bench "fork_pipe_200_ms" "$((t1 - t0))" "ms"

    mkdir -p "$BENCH_DIR/tree"
    d=0
    while [ "$d" -lt 20 ]; do
        mkdir -p "$BENCH_DIR/tree/d$d"
        f=0
        while [ "$f" -lt 25 ]; do
            printf 'small\n' >"$BENCH_DIR/tree/d$d/f$f.txt"
            f=$((f + 1))
        done
        d=$((d + 1))
    done
    t0=$(now_ms)
    find "$BENCH_DIR/tree" >/dev/null
    t1=$(now_ms)
    emit_bench "tree_walk_ms" "$((t1 - t0))" "ms"

    t0=$(now_ms)
    dd if=/dev/zero of="$BENCH_DIR/seq64.bin" bs=1048576 count=64 conv=fsync 2>/dev/null || \
        dd if=/dev/zero of="$BENCH_DIR/seq64.bin" bs=1048576 count=64 2>/dev/null
    dd if="$BENCH_DIR/seq64.bin" of=/dev/null bs=1048576 2>/dev/null
    t1=$(now_ms)
    elapsed_ms=$((t1 - t0))
    if [ "$elapsed_ms" -le 0 ]; then elapsed_ms=1; fi
    mbps=$((128000 / elapsed_ms))
    emit_bench "seq_io_mbps" "$mbps" "MB/s"
    rm -f "$BENCH_DIR/seq64.bin"
fi

# --- Cold-start runtime timings (python3 / node / git) ---
cold_sum=0
cold_count=0

if command -v python3 >/dev/null 2>&1; then
    t0=$(now_ms)
    python3 -c 'pass' >/dev/null
    t1=$(now_ms)
    dt=$((t1 - t0))
    emit_bench "runtime_cold_python3_ms" "$dt" "ms"
    cold_sum=$((cold_sum + dt))
    cold_count=$((cold_count + 1))
fi

if command -v node >/dev/null 2>&1; then
    t0=$(now_ms)
    node -e '' >/dev/null
    t1=$(now_ms)
    dt=$((t1 - t0))
    emit_bench "runtime_cold_node_ms" "$dt" "ms"
    cold_sum=$((cold_sum + dt))
    cold_count=$((cold_count + 1))
fi

if command -v git >/dev/null 2>&1; then
    t0=$(now_ms)
    git --version >/dev/null
    t1=$(now_ms)
    dt=$((t1 - t0))
    emit_bench "runtime_cold_git_ms" "$dt" "ms"
    cold_sum=$((cold_sum + dt))
    cold_count=$((cold_count + 1))
fi

if [ "$cold_count" -gt 0 ]; then
    emit_bench "runtime_cold_ms" "$((cold_sum / cold_count))" "ms"
fi
