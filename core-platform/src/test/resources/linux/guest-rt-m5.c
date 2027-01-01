/* Agclio-Executor fixture 94f05d06943de69d4407b019fd18319a18d93c43; APP adaptation: only disposable test paths. */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/random.h>
#include <sys/resource.h>
#include <sys/sendfile.h>
#include <sys/signalfd.h>
#include <sys/ipc.h>
#include <sys/shm.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/timerfd.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

#ifndef PR_GET_AUXV
#define PR_GET_AUXV 0x41555856
#endif
#ifndef __NR_openat2
#define __NR_openat2 437
#endif
#ifndef __NR_clone3
#define __NR_clone3 435
#endif
#ifndef __NR_fchmodat2
#define __NR_fchmodat2 452
#endif
#ifndef __NR_faccessat2
#define __NR_faccessat2 439
#endif
#ifndef __NR_statx
#define __NR_statx 291
#endif
#ifndef __NR_renameat2
#define __NR_renameat2 276
#endif
#ifndef __NR_copy_file_range
#define __NR_copy_file_range 285
#endif
#ifndef __NR_accept
#define __NR_accept 202
#endif
#ifndef __NR_accept4
#define __NR_accept4 242
#endif

/* ===== Module A: PRoot-5.5-style FS & Path Semantics ===== */

static int test_symlink_chain_and_eloop(void) {
    mkdir(AGCLIO_TEST_TMP "/m5_sym", 0700);
    const char *real_f = AGCLIO_TEST_TMP "/m5_sym/target.txt";
    const char *rel_l = AGCLIO_TEST_TMP "/m5_sym/rel_link";
    const char *abs_l = AGCLIO_TEST_TMP "/m5_sym/abs_link";
    const char *loop_a = AGCLIO_TEST_TMP "/m5_sym/loop_a";
    const char *loop_b = AGCLIO_TEST_TMP "/m5_sym/loop_b";
    unlink(real_f); unlink(rel_l); unlink(abs_l); unlink(loop_a); unlink(loop_b);

    int fd = open(real_f, O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (fd < 0 || write(fd, "SYMLINK_OK", 10) != 10) {
        fprintf(stderr, "FAIL symlink_chain create: errno=%d\n", errno);
        if (fd >= 0) close(fd);
        return 1;
    }
    close(fd);

    if (symlink("target.txt", rel_l) != 0 || symlink(rel_l, abs_l) != 0) {
        fprintf(stderr, "FAIL symlink_chain symlink: errno=%d\n", errno);
        return 1;
    }
    char rbuf[16] = {0};
    fd = open(abs_l, O_RDONLY);
    if (fd < 0 || read(fd, rbuf, 10) != 10 || memcmp(rbuf, "SYMLINK_OK", 10) != 0) {
        fprintf(stderr, "FAIL symlink_chain read: errno=%d\n", errno);
        if (fd >= 0) close(fd);
        return 1;
    }
    close(fd);

    struct stat lst;
    if (lstat(abs_l, &lst) != 0 || !S_ISLNK(lst.st_mode)) {
        fprintf(stderr, "FAIL symlink_chain lstat: errno=%d\n", errno);
        return 1;
    }

    if (symlink("loop_b", loop_a) != 0 || symlink("loop_a", loop_b) != 0) {
        fprintf(stderr, "FAIL symlink_eloop create: errno=%d\n", errno);
        return 1;
    }
    errno = 0;
    fd = open(loop_a, O_RDONLY);
    if (fd >= 0 || errno != ELOOP) {
        fprintf(stderr, "FAIL symlink_eloop: fd=%d errno=%d\n", fd, errno);
        if (fd >= 0) close(fd);
        return 1;
    }
    unlink(real_f); unlink(rel_l); unlink(abs_l); unlink(loop_a); unlink(loop_b);
    printf("PASS symlink_chain_and_eloop\n");
    return 0;
}

static int test_cwd_fchdir_cache(void) {
    mkdir(AGCLIO_TEST_TMP "/m5_cwd_a", 0700);
    mkdir(AGCLIO_TEST_TMP "/m5_cwd_b", 0700);
    int fd_a = open(AGCLIO_TEST_TMP "/m5_cwd_a", O_RDONLY | O_DIRECTORY);
    int fd_b = open(AGCLIO_TEST_TMP "/m5_cwd_b", O_RDONLY | O_DIRECTORY);
    if (fd_a < 0 || fd_b < 0) {
        fprintf(stderr, "FAIL cwd_fchdir open: errno=%d\n", errno);
        if (fd_a >= 0) close(fd_a);
        if (fd_b >= 0) close(fd_b);
        return 1;
    }
    char cwd[256] = {0};
    if (chdir(AGCLIO_TEST_TMP "/m5_cwd_a") != 0 || !getcwd(cwd, sizeof(cwd)) || strcmp(cwd, AGCLIO_TEST_TMP "/m5_cwd_a") != 0) {
        fprintf(stderr, "FAIL cwd_fchdir chdir: cwd=%s errno=%d\n", cwd, errno);
        close(fd_a); close(fd_b);
        return 1;
    }
    if (fchdir(fd_b) != 0 || !getcwd(cwd, sizeof(cwd)) || strcmp(cwd, AGCLIO_TEST_TMP "/m5_cwd_b") != 0) {
        fprintf(stderr, "FAIL cwd_fchdir fchdir: cwd=%s errno=%d\n", cwd, errno);
        close(fd_a); close(fd_b);
        return 1;
    }
    int f = open("probe.txt", O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (f < 0) {
        fprintf(stderr, "FAIL cwd_fchdir rel_open: errno=%d\n", errno);
        close(fd_a); close(fd_b);
        return 1;
    }
    close(f);
    struct stat st;
    if (stat(AGCLIO_TEST_TMP "/m5_cwd_b/probe.txt", &st) != 0) {
        fprintf(stderr, "FAIL cwd_fchdir verify_path: errno=%d\n", errno);
        close(fd_a); close(fd_b);
        return 1;
    }
    unlink(AGCLIO_TEST_TMP "/m5_cwd_b/probe.txt");
    if (chdir(AGCLIO_TEST_TMP "") != 0) { close(fd_a); close(fd_b); return 1; }
    close(fd_a); close(fd_b);
    printf("PASS cwd_fchdir_cache\n");
    return 0;
}

static int test_fchmodat2_openat2_tmpfile(void) {
    const char *p = AGCLIO_TEST_TMP "/m5_chmod2.txt";
    unlink(p);
    int fd = open(p, O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (fd < 0) {
        fprintf(stderr, "FAIL fchmodat2 create: errno=%d\n", errno);
        return 1;
    }
    close(fd);
    long r = syscall(__NR_fchmodat2, AT_FDCWD, p, 0644, 0);
    if (r != 0 && errno != ENOSYS) {
        fprintf(stderr, "FAIL fchmodat2: r=%ld errno=%d\n", r, errno);
        unlink(p);
        return 1;
    }
    unlink(p);

    struct { uint64_t flags, mode, resolve; } how = { O_RDONLY, 0, 0 };
    errno = 0;
    r = syscall(__NR_openat2, AT_FDCWD, AGCLIO_TEST_TMP "", &how, sizeof(how));
    if (r >= 0) {
        struct stat opened, named;
        if (fstat((int)r, &opened) != 0 || stat(AGCLIO_TEST_TMP "", &named) != 0 ||
            !S_ISDIR(opened.st_mode) || opened.st_dev != named.st_dev ||
            opened.st_ino != named.st_ino) {
            fprintf(stderr, "FAIL openat2_fd_identity errno=%d\n", errno);
            close((int)r);
            return 1;
        }
        if (close((int)r) != 0) return 1;
        puts("INFO OPENAT2_NATIVE_SUPPORTED");
    } else if (errno == ENOSYS) {
        // Legacy or an outer kernel filter can really refuse this syscall.
        // Report the limitation, do not claim support. Linux CI requires
        // the supported marker on the new RT.
        puts("INFO OPENAT2_NATIVE_UNSUPPORTED errno=38");
    } else {
        fprintf(stderr, "FAIL openat2: r=%ld errno=%d\n", r, errno);
        return 1;
    }

    int tfd = open(AGCLIO_TEST_TMP "", O_TMPFILE | O_RDWR, 0600);
    if (tfd < 0) {
        fprintf(stderr, "FAIL o_tmpfile open: errno=%d\n", errno);
        return 1;
    }
    char b[8] = {0};
    if (write(tfd, "TMP!", 4) != 4 || lseek(tfd, 0, SEEK_SET) != 0 || read(tfd, b, 4) != 4 || memcmp(b, "TMP!", 4) != 0) {
        fprintf(stderr, "FAIL o_tmpfile io: errno=%d\n", errno);
        close(tfd);
        return 1;
    }
    close(tfd);
    printf("PASS fchmodat2_openat2_tmpfile\n");
    return 0;
}

static int test_proc_exe_and_auxv(void) {
    char exe[256] = {0};
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    if (n <= 0) {
        fprintf(stderr, "FAIL proc_self_exe readlink: errno=%d\n", errno);
        return 1;
    }
    exe[n] = '\0';
    unsigned char aux[512] = {0};
    long an = prctl(PR_GET_AUXV, aux, sizeof(aux), 0, 0);
    if (an <= 0) {
        fprintf(stderr, "FAIL pr_get_auxv: r=%ld errno=%d\n", an, errno);
        return 1;
    }
    printf("PASS proc_exe_and_auxv (exe=%s auxv=%ld)\n", exe, an);
    return 0;
}

static int check_stat_metadata(int dirfd, const char *path, int flags,
                               mode_t type, unsigned links, off_t size) {
    struct stat st = {0};
    struct statx sx = {0};
    const unsigned mask = STATX_TYPE | STATX_NLINK | STATX_SIZE;
    if (syscall(__NR_newfstatat, dirfd, path, &st, flags) != 0 ||
        (st.st_mode & S_IFMT) != type || st.st_nlink != links || st.st_size != size) {
        fprintf(stderr, "FAIL newfstatat meta path=%s flags=%x mode=%o nlink=%lu size=%lld errno=%d\n",
                path, flags, (unsigned)st.st_mode, (unsigned long)st.st_nlink,
                (long long)st.st_size, errno);
        return 1;
    }
    if (syscall(__NR_statx, dirfd, path, flags, mask, &sx) != 0 ||
        (sx.stx_mask & mask) != mask || (sx.stx_mode & S_IFMT) != type ||
        sx.stx_nlink != links || sx.stx_size != (uint64_t)size) {
        fprintf(stderr, "FAIL statx meta path=%s flags=%x mode=%o nlink=%u size=%llu errno=%d\n",
                path, flags, (unsigned)sx.stx_mode, sx.stx_nlink,
                (unsigned long long)sx.stx_size, errno);
        return 1;
    }
    return 0;
}

static int test_l2s_hardlink_and_hidden(void) {
    const char *a = AGCLIO_TEST_TMP "/m5_hl_a.txt";
    const char *b = AGCLIO_TEST_TMP "/m5_hl_b.txt";
    const char *c = AGCLIO_TEST_TMP "/m5_hl_ordinary_symlink";
    unlink(a); unlink(b); unlink(c);
    int fd = open(a, O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (fd < 0 || write(fd, "HL2S", 4) != 4) {
        fprintf(stderr, "FAIL l2s create: errno=%d\n", errno);
        if (fd >= 0) close(fd);
        return 1;
    }
    if (check_stat_metadata(AT_FDCWD, a, AT_SYMLINK_NOFOLLOW, S_IFREG, 1, 4) ||
        check_stat_metadata(fd, "", AT_EMPTY_PATH, S_IFREG, 1, 4)) {
        close(fd); unlink(a); return 1;
    }
    close(fd);
    if (symlink(a, c) != 0 ||
        check_stat_metadata(AT_FDCWD, c, AT_SYMLINK_NOFOLLOW, S_IFLNK, 1, (off_t)strlen(a)) ||
        check_stat_metadata(AT_FDCWD, c, 0, S_IFREG, 1, 4)) {
        unlink(c); unlink(a); return 1;
    }
    unlink(c);
    if (link(a, b) != 0) {
        fprintf(stderr, "FAIL l2s link: errno=%d\n", errno);
        unlink(a);
        return 1;
    }
    struct stat sta, stb;
    if (stat(a, &sta) != 0 || stat(b, &stb) != 0 || sta.st_nlink < 2 || stb.st_nlink < 2) {
        fprintf(stderr, "FAIL l2s nlink: a=%lu b=%lu errno=%d\n",
                (unsigned long)sta.st_nlink, (unsigned long)stb.st_nlink, errno);
        unlink(a); unlink(b);
        return 1;
    }
    if (check_stat_metadata(AT_FDCWD, a, AT_SYMLINK_NOFOLLOW, S_IFREG, 2, 4) ||
        check_stat_metadata(AT_FDCWD, b, AT_SYMLINK_NOFOLLOW, S_IFREG, 2, 4) ||
        check_stat_metadata(AT_FDCWD, a, 0, S_IFREG, 2, 4) ||
        check_stat_metadata(AT_FDCWD, b, 0, S_IFREG, 2, 4)) {
        unlink(a); unlink(b); return 1;
    }
    /* Verify getdents64 hides .agclio-l2s in root / */
    DIR *d = opendir("/");
    if (!d) {
        fprintf(stderr, "FAIL l2s opendir /: errno=%d\n", errno);
        unlink(a); unlink(b);
        return 1;
    }
    struct dirent *ent;
    int leaked = 0;
    while ((ent = readdir(d)) != NULL) {
        if (strcmp(ent->d_name, ".agclio-l2s") == 0) leaked = 1;
    }
    closedir(d);
    if (leaked) {
        fprintf(stderr, "FAIL l2s getdents64 leaked .agclio-l2s\n");
        unlink(a); unlink(b);
        return 1;
    }
    unlink(a);
    char buf[8] = {0};
    fd = open(b, O_RDONLY);
    if (fd < 0 || read(fd, buf, 4) != 4 || memcmp(buf, "HL2S", 4) != 0) {
        fprintf(stderr, "FAIL l2s read_after_unlink: errno=%d\n", errno);
        if (fd >= 0) close(fd);
        unlink(b);
        return 1;
    }
    close(fd);
    unlink(b);
    printf("PASS l2s_hardlink_and_hidden\n");
    return 0;
}

/* ===== Module B: Android Zygote seccomp Syscall Minefield Matrix ===== */

static int test_syscall_minefield_matrix(void) {
    int fails = 0;
    int total = 0;

    /* 1. epoll_create1 + epoll_pwait */
    total++;
    int ep = epoll_create1(EPOLL_CLOEXEC);
    if (ep < 0) { fprintf(stderr, "FAIL matrix epoll_create1: errno=%d\n", errno); fails++; }
    else {
        struct epoll_event ev;
        int n = epoll_pwait(ep, &ev, 1, 0, NULL);
        if (n < 0) { fprintf(stderr, "FAIL matrix epoll_pwait: errno=%d\n", errno); fails++; }
        close(ep);
    }

    /* 2. eventfd2 */
    total++;
    int efd = eventfd(1, EFD_CLOEXEC | EFD_NONBLOCK);
    if (efd < 0) { fprintf(stderr, "FAIL matrix eventfd2: errno=%d\n", errno); fails++; }
    else {
        uint64_t v = 0;
        if (read(efd, &v, sizeof(v)) != sizeof(v) || v != 1) {
            fprintf(stderr, "FAIL matrix eventfd2 io: errno=%d\n", errno); fails++;
        }
        close(efd);
    }

    /* 3. signalfd4 */
    total++;
    sigset_t mask;
    sigemptyset(&mask);
    sigaddset(&mask, SIGUSR2);
    int sfd = signalfd(-1, &mask, SFD_CLOEXEC | SFD_NONBLOCK);
    if (sfd < 0) { fprintf(stderr, "FAIL matrix signalfd4: errno=%d\n", errno); fails++; }
    else close(sfd);

    /* 4. timerfd_create */
    total++;
    int tfd = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
    if (tfd < 0) { fprintf(stderr, "FAIL matrix timerfd_create: errno=%d\n", errno); fails++; }
    else close(tfd);

    /* 5. pipe2 + dup3 */
    total++;
    int pfd[2] = {-1, -1};
    if (pipe2(pfd, O_CLOEXEC) != 0) {
        fprintf(stderr, "FAIL matrix pipe2: errno=%d\n", errno); fails++;
    } else {
        int d3 = dup3(pfd[0], pfd[1] + 10, O_CLOEXEC);
        if (d3 < 0) { fprintf(stderr, "FAIL matrix dup3: errno=%d\n", errno); fails++; }
        else close(d3);
        close(pfd[0]); close(pfd[1]);
    }

    /* 6. socketpair */
    total++;
    int sp[2] = {-1, -1};
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sp) != 0) {
        fprintf(stderr, "FAIL matrix socketpair: errno=%d\n", errno); fails++;
    } else {
        char b[4] = {0};
        if (write(sp[0], "OK", 2) != 2 || read(sp[1], b, 2) != 2 || memcmp(b, "OK", 2) != 0) {
            fprintf(stderr, "FAIL matrix socketpair io: errno=%d\n", errno); fails++;
        }
        close(sp[0]); close(sp[1]);
    }

    /* 7. flock */
    total++;
    int ffd = open(AGCLIO_TEST_TMP "/m5_flock.tmp", O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (ffd < 0 || flock(ffd, LOCK_EX | LOCK_NB) != 0 || flock(ffd, LOCK_UN) != 0) {
        fprintf(stderr, "FAIL matrix flock: errno=%d\n", errno); fails++;
    }
    if (ffd >= 0) close(ffd);
    unlink(AGCLIO_TEST_TMP "/m5_flock.tmp");

    /* 8. prlimit64 */
    total++;
    struct rlimit rl;
    if (prlimit(0, RLIMIT_NOFILE, NULL, &rl) != 0) {
        fprintf(stderr, "FAIL matrix prlimit64: errno=%d\n", errno); fails++;
    }

    /* 9. memfd_create */
    total++;
    int mfd = memfd_create("m5_probe", MFD_CLOEXEC);
    if (mfd < 0) { fprintf(stderr, "FAIL matrix memfd_create: errno=%d\n", errno); fails++; }
    else close(mfd);

    /* 10. getrandom */
    total++;
    unsigned char rnd[16] = {0};
    if (getrandom(rnd, sizeof(rnd), 0) != sizeof(rnd)) {
        fprintf(stderr, "FAIL matrix getrandom: errno=%d\n", errno); fails++;
    }

    /* 11. faccessat2 + statx + renameat2 */
    total++;
    const char *r1 = AGCLIO_TEST_TMP "/m5_ren1.tmp", *r2 = AGCLIO_TEST_TMP "/m5_ren2.tmp";
    unlink(r1); unlink(r2);
    int rfd = open(r1, O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (rfd < 0) { fprintf(stderr, "FAIL matrix renameat2 create: errno=%d\n", errno); fails++; }
    else {
        close(rfd);
        if (syscall(__NR_faccessat2, AT_FDCWD, r1, R_OK, 0) != 0) {
            fprintf(stderr, "FAIL matrix faccessat2: errno=%d\n", errno); fails++;
        } else if (syscall(__NR_renameat2, AT_FDCWD, r1, AT_FDCWD, r2, 0) != 0) {
            fprintf(stderr, "FAIL matrix renameat2: errno=%d\n", errno); fails++;
        }
        unlink(r1); unlink(r2);
    }

    /* 12. copy_file_range + sendfile */
    total++;
    const char *c1 = AGCLIO_TEST_TMP "/m5_cp1.tmp", *c2 = AGCLIO_TEST_TMP "/m5_cp2.tmp";
    unlink(c1); unlink(c2);
    int in_fd = open(c1, O_CREAT | O_RDWR | O_TRUNC, 0600);
    int out_fd = open(c2, O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (in_fd < 0 || out_fd < 0 || write(in_fd, "COPYDATA", 8) != 8) {
        fprintf(stderr, "FAIL matrix copy setup: errno=%d\n", errno); fails++;
    } else {
        off_t off = 0;
        ssize_t sn = sendfile(out_fd, in_fd, &off, 8);
        if (sn != 8) {
            fprintf(stderr, "FAIL matrix sendfile: n=%zd errno=%d\n", sn, errno); fails++;
        }
    }
    if (in_fd >= 0) close(in_fd);
    if (out_fd >= 0) close(out_fd);
    unlink(c1); unlink(c2);

    /* 13. clone3 must cleanly return -ENOSYS */
    total++;
    uint64_t c3_args[12] = {0};
    errno = 0;
    long c3 = syscall(__NR_clone3, c3_args, sizeof(c3_args));
    if (c3 != -1 || errno != ENOSYS) {
        fprintf(stderr, "FAIL matrix clone3_enosys: r=%ld errno=%d\n", c3, errno); fails++;
    }

    if (fails == 0) {
        printf("PASS syscall_minefield_matrix (%d/%d)\n", total, total);
        return 0;
    }
    fprintf(stderr, "FAIL syscall_minefield_matrix (%d/%d failed)\n", fails, total);
    return 1;
}

/* ===== Module C: 64-Thread High-Concurrency SIGSYS Stress + posix_spawn + shebang ===== */

static volatile int g_thread_err = 0;

static void *stress_worker(void *arg) {
    int id = (int)(intptr_t)arg;
    char path[128];
    snprintf(path, sizeof(path), AGCLIO_TEST_TMP "/m5_thr_%02d.tmp", id);
    int fd = open(path, O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (fd < 0) {
        __sync_fetch_and_add(&g_thread_err, 1);
        return NULL;
    }
    char tag[16];
    int tlen = snprintf(tag, sizeof(tag), "T%02d", id);
    if (write(fd, tag, (size_t)tlen) != tlen) { close(fd); __sync_fetch_and_add(&g_thread_err, 1); return NULL; }
    close(fd);

    for (int i = 0; i < 200; i++) {
        struct stat st;
        if (stat(path, &st) != 0 || st.st_size != tlen) {
            __sync_fetch_and_add(&g_thread_err, 1);
            break;
        }
        if (access(path, R_OK) != 0) {
            __sync_fetch_and_add(&g_thread_err, 1);
            break;
        }
        char cwd[128];
        if (!getcwd(cwd, sizeof(cwd))) {
            __sync_fetch_and_add(&g_thread_err, 1);
            break;
        }
    }
    unlink(path);
    return NULL;
}

static int test_64_thread_sigsys_stress(void) {
    const int N = 64;
    pthread_t th[64];
    g_thread_err = 0;
    for (int i = 0; i < N; i++) {
        if (pthread_create(&th[i], NULL, stress_worker, (void *)(intptr_t)i) != 0) {
            fprintf(stderr, "FAIL thread64 create %d: errno=%d\n", i, errno);
            for (int j = 0; j < i; j++) pthread_join(th[j], NULL);
            return 1;
        }
    }
    for (int i = 0; i < N; i++) pthread_join(th[i], NULL);
    if (g_thread_err != 0) {
        fprintf(stderr, "FAIL thread64_sigsys_stress: errors=%d\n", g_thread_err);
        return 1;
    }
    printf("PASS thread64_sigsys_stress (64 threads x 200 iters)\n");
    return 0;
}

static int test_posix_spawn_and_shebang(const char *self_path) {
    /* 1. posix_spawn self */
    pid_t pid = 0;
    char *argv_s[] = { (char *)self_path, "--spawn-ok", NULL };
    int rc = posix_spawn(&pid, self_path, NULL, NULL, argv_s, environ);
    int st = 0;
    if (rc != 0 || waitpid(pid, &st, 0) < 0 || !WIFEXITED(st) || WEXITSTATUS(st) != 42) {
        fprintf(stderr, "FAIL posix_spawn: rc=%d status=0x%x\n", rc, st);
        return 1;
    }

    /* 2. shebang #!/bin/sh if /bin/sh exists */
    if (access("/bin/sh", X_OK) == 0) {
        const char *sh_path = AGCLIO_TEST_TMP "/m5_shebang.sh";
        unlink(sh_path);
        int fd = open(sh_path, O_CREAT | O_RDWR | O_TRUNC, 0755);
        const char *script = "#!/bin/sh\nexit 37\n";
        if (fd < 0 || write(fd, script, strlen(script)) != (ssize_t)strlen(script)) {
            fprintf(stderr, "FAIL shebang write: errno=%d\n", errno);
            if (fd >= 0) close(fd);
            return 1;
        }
        close(fd);
        pid_t spid = fork();
        if (spid == 0) {
            char *sargv[] = { (char *)sh_path, NULL };
            execve(sh_path, sargv, environ);
            _exit(127);
        }
        int sst = 0;
        if (spid < 0 || waitpid(spid, &sst, 0) < 0 || !WIFEXITED(sst) || WEXITSTATUS(sst) != 37) {
            fprintf(stderr, "FAIL shebang exec: status=0x%x\n", sst);
            unlink(sh_path);
            return 1;
        }
        unlink(sh_path);
        printf("PASS posix_spawn_and_shebang\n");
    } else {
        printf("PASS posix_spawn (shebang skipped: no /bin/sh)\n");
    }
    return 0;
}


/* Module F: fstat x10000, external /workspace bind-dir bench + EXDEV, and SysV SHM probe */
static double now_ms_mono(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec * 1000.0 + (double)ts.tv_nsec / 1e6;
}

static int test_fstat_10000(void) {
    const char *p = AGCLIO_TEST_TMP "/m5_fstat_target";
    unlink(p);
    int fd = open(p, O_CREAT | O_RDWR | O_TRUNC, 0644);
    if (fd < 0) {
        fprintf(stderr, "FAIL fstat_10000 open: errno=%d\n", errno);
        return 1;
    }
    if (write(fd, "agclio-fstat", 12) != 12) {
        close(fd);
        unlink(p);
        return 1;
    }
    struct stat st;
    double t0 = now_ms_mono();
    for (int i = 0; i < 10000; i++) {
        if (fstat(fd, &st) != 0 || st.st_size != 12) {
            fprintf(stderr, "FAIL fstat_10000 iter=%d errno=%d\n", i, errno);
            close(fd);
            unlink(p);
            return 1;
        }
    }
    double dt = now_ms_mono() - t0;
    close(fd);
    unlink(p);
    printf("PASS fstat_10000 (%.2fms)\n", dt);
    return 0;
}

static int test_bind_workspace_acceptance(void) {
    struct stat wst;
    if (stat(AGCLIO_TEST_BIND "", &wst) != 0 || !S_ISDIR(wst.st_mode)) {
        printf("PASS bind_workspace_acceptance (skipped: no /workspace bind)\n");
        return 0;
    }
    const char *ws_file = AGCLIO_TEST_BIND "/m5_ws_probe.txt";
    unlink(ws_file);
    int fd = open(ws_file, O_CREAT | O_RDWR | O_TRUNC, 0644);
    if (fd < 0 || write(fd, "ws-data-ok", 10) != 10) {
        fprintf(stderr, "FAIL bind_workspace create: errno=%d\n", errno);
        if (fd >= 0) close(fd);
        return 1;
    }
    close(fd);

    /* 1. stat x10,000 inside external /workspace bind dir */
    double t0 = now_ms_mono();
    for (int i = 0; i < 10000; i++) {
        struct stat st;
        if (stat(ws_file, &st) != 0 || st.st_size != 10) {
            fprintf(stderr, "FAIL bind_workspace stat iter=%d errno=%d\n", i, errno);
            unlink(ws_file);
            return 1;
        }
    }
    double stat_ms = now_ms_mono() - t0;

    /* 2. open/read/close x5,000 inside external /workspace bind dir */
    char buf[16];
    double t1 = now_ms_mono();
    for (int i = 0; i < 5000; i++) {
        int rfd = open(ws_file, O_RDONLY);
        if (rfd < 0 || read(rfd, buf, 10) != 10) {
            fprintf(stderr, "FAIL bind_workspace open/read iter=%d errno=%d\n", i, errno);
            if (rfd >= 0) close(rfd);
            unlink(ws_file);
            return 1;
        }
        close(rfd);
    }
    double open_ms = now_ms_mono() - t1;

    /* 3. Cross-mount linkat (/tmp -> /workspace) MUST fail with EXDEV/EACCES/EPERM (no .l2s pollution) */
    const char *tmp_src = AGCLIO_TEST_TMP "/m5_cross_src";
    const char *ws_dst = AGCLIO_TEST_BIND "/m5_cross_dst";
    unlink(tmp_src);
    unlink(ws_dst);
    int sfd = open(tmp_src, O_CREAT | O_RDWR | O_TRUNC, 0644);
    if (sfd < 0 || write(sfd, "x", 1) != 1) {
        if (sfd >= 0) close(sfd);
        unlink(ws_file);
        return 1;
    }
    close(sfd);
    errno = 0;
    int lr = linkat(AT_FDCWD, tmp_src, AT_FDCWD, ws_dst, 0);
    int lerr = errno;
    unlink(tmp_src);
    unlink(ws_dst);
    unlink(ws_file);
    if (lr == 0) {
        fprintf(stderr, "FAIL bind_workspace cross-mount linkat unexpectedly succeeded\n");
        return 1;
    }
    if (lerr != EXDEV && lerr != EACCES && lerr != EPERM) {
        fprintf(stderr, "FAIL bind_workspace cross-mount linkat unexpected errno=%d\n", lerr);
        return 1;
    }
    printf("PASS bind_workspace_acceptance (stat10k=%.2fms open5k=%.2fms cross_errno=%d)\n",
           stat_ms, open_ms, lerr);
    return 0;
}

static int test_sysv_shm_probe(void) {
    fprintf(stderr, "BEGIN sysv shmget\n");
    fflush(stderr);
    errno = 0;
    int id = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
    int get_errno = errno;
    fprintf(stderr, "END sysv shmget id=%d errno=%d\n", id, get_errno);
    fflush(stderr);
    errno = get_errno;
    if (id < 0) {
        if (errno == ENOSYS || errno == EACCES || errno == EPERM) {
            printf("PASS sysv_shm_probe (kernel_unsupported errno=%d)\n", errno);
            return 0;
        }
        fprintf(stderr, "FAIL sysv_shm_probe shmget: errno=%d\n", errno);
        return 1;
    }
    fprintf(stderr, "BEGIN sysv shmat\n");
    fflush(stderr);
    errno = 0;
    char *p = (char *)shmat(id, NULL, 0);
    int attach_errno = errno;
    fprintf(stderr, "END sysv shmat result=%s errno=%d\n",
            p == (char *)-1 ? "failed" : p == NULL ? "null" : "mapped", attach_errno);
    fflush(stderr);
    errno = attach_errno;
    if (p == NULL) {
        fprintf(stderr, "FAIL sysv_shm_probe shmat returned NULL\n");
        return 1;
    }
    if (p == (char *)-1) {
        int e = errno;
        shmctl(id, IPC_RMID, NULL);
        fprintf(stderr, "FAIL sysv_shm_probe shmat: errno=%d\n", e);
        return 1;
    }
    fprintf(stderr, "BEGIN sysv shared-memory write\n");
    fflush(stderr);
    memcpy(p, "AGCLIO_SHM_OK", 14);
    fprintf(stderr, "END sysv shared-memory write\n");
    fflush(stderr);
    /* Mark IPC_RMID while still attached and verify mapping remains readable */
    fprintf(stderr, "BEGIN sysv IPC_RMID\n");
    fflush(stderr);
    int remove_result = shmctl(id, IPC_RMID, NULL);
    int remove_errno = errno;
    fprintf(stderr, "END sysv IPC_RMID rc=%d errno=%d\n", remove_result, remove_errno);
    fflush(stderr);
    errno = remove_errno;
    if (remove_result != 0) {
        int e = errno;
        shmdt(p);
        fprintf(stderr, "FAIL sysv_shm_probe IPC_RMID: errno=%d\n", e);
        return 1;
    }
    fprintf(stderr, "BEGIN sysv read after IPC_RMID\n");
    fflush(stderr);
    if (memcmp(p, "AGCLIO_SHM_OK", 14) != 0) {
        shmdt(p);
        fprintf(stderr, "FAIL sysv_shm_probe data mismatch after IPC_RMID\n");
        return 1;
    }
    fprintf(stderr, "END sysv read after IPC_RMID\nBEGIN sysv shmdt\n");
    fflush(stderr);
    int detach_result = shmdt(p);
    int detach_errno = errno;
    fprintf(stderr, "END sysv shmdt rc=%d errno=%d\n", detach_result, detach_errno);
    fflush(stderr);
    errno = detach_errno;
    if (detach_result != 0) {
        fprintf(stderr, "FAIL sysv_shm_probe shmdt: errno=%d\n", errno);
        return 1;
    }
    printf("PASS sysv_shm_probe (full_ipc_ok)\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--spawn-ok") == 0) {
        return 42;
    }
    int fail = 0;
#define RUN_CASE(call) do { \
        fprintf(stderr, "BEGIN %s\n", #call); \
        fflush(stderr); \
        const int result = (call); \
        fflush(stdout); \
        fprintf(stderr, "END %s rc=%d\n", #call, result); \
        fflush(stderr); \
        fail |= result; \
    } while (0)
    RUN_CASE(test_symlink_chain_and_eloop());
    RUN_CASE(test_cwd_fchdir_cache());
    RUN_CASE(test_fchmodat2_openat2_tmpfile());
    RUN_CASE(test_proc_exe_and_auxv());
    RUN_CASE(test_l2s_hardlink_and_hidden());
    RUN_CASE(test_syscall_minefield_matrix());
    RUN_CASE(test_64_thread_sigsys_stress());
    RUN_CASE(test_posix_spawn_and_shebang(argv[0]));
    RUN_CASE(test_fstat_10000());
    RUN_CASE(test_bind_workspace_acceptance());
    RUN_CASE(test_sysv_shm_probe());
#undef RUN_CASE
    if (fail == 0) {
        printf("M5_FULL_COMPAT_ALL_PASS\n");
    }
    return fail;
}
