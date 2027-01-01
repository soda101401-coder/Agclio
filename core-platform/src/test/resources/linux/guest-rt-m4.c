/* Agclio-Executor fixture 94f05d06943de69d4407b019fd18319a18d93c43; APP adaptation: only disposable test paths. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static volatile sig_atomic_t g_usr1_called = 0;
static volatile sig_atomic_t g_usr1_stat_rc = -99;

static void on_sigusr1(int sig) {
    (void)sig;
    struct stat st;
    /* Trapped syscall inside a signal handler whose sa_mask originally included SIGSYS.
       If agclio-rt did not strip SIGSYS from act->sa_mask, Linux kills the process (exit 159). */
    g_usr1_stat_rc = (stat(AGCLIO_TEST_TMP "", &st) == 0) ? 0 : -errno;
    g_usr1_called = 1;
}

static int test_futimens(void) {
    const char *p = AGCLIO_TEST_TMP "/m4_futimens_test.tmp";
    int fd = open(p, O_CREAT | O_RDWR | O_TRUNC, 0600);
    if (fd < 0) {
        fprintf(stderr, "FAIL futimens open: errno=%d\n", errno);
        return 1;
    }
    struct timespec ts[2];
    ts[0].tv_sec = 1700000000;
    ts[0].tv_nsec = 123000;
    ts[1].tv_sec = 1700000123;
    ts[1].tv_nsec = 456000;
    if (futimens(fd, ts) != 0) {
        fprintf(stderr, "FAIL futimens syscall: errno=%d\n", errno);
        close(fd);
        unlink(p);
        return 1;
    }
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_mtim.tv_sec != 1700000123) {
        fprintf(stderr, "FAIL futimens verify: mtime=%ld\n", (long)st.st_mtim.tv_sec);
        close(fd);
        unlink(p);
        return 1;
    }
    close(fd);
    unlink(p);
    printf("PASS futimens\n");
    return 0;
}

static int mkdir_p_parts(void) {
    const char *dirs[] = {
        AGCLIO_TEST_TMP "/agclio_long_unix_dir_0123456789",
        AGCLIO_TEST_TMP "/agclio_long_unix_dir_0123456789/seg_aaaaaaaaaa_bbbbbbbbbb",
        AGCLIO_TEST_TMP "/agclio_long_unix_dir_0123456789/seg_aaaaaaaaaa_bbbbbbbbbb/seg_cccccccccc_dddddddddd",
    };
    for (size_t i = 0; i < 3; i++) {
        if (mkdir(dirs[i], 0700) != 0 && errno != EEXIST) {
            fprintf(stderr, "FAIL long_af_unix mkdir %s: errno=%d\n", dirs[i], errno);
            return 1;
        }
    }
    return 0;
}

static int test_short_af_unix(void) {
    const char *sock_path = AGCLIO_TEST_TMP "/m4_short.sock";
    unlink(sock_path);
    int srv = socket(AF_UNIX, SOCK_STREAM, 0);
    if (srv < 0) {
        fprintf(stderr, "FAIL short_af_unix socket: errno=%d\n", errno);
        return 1;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);
    if (bind(srv, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        fprintf(stderr, "FAIL short_af_unix bind: errno=%d\n", errno);
        close(srv);
        return 1;
    }
    if (listen(srv, 2) != 0) {
        fprintf(stderr, "FAIL short_af_unix listen: errno=%d\n", errno);
        close(srv);
        unlink(sock_path);
        return 1;
    }
    int cli = socket(AF_UNIX, SOCK_STREAM, 0);
    if (cli < 0 || connect(cli, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        fprintf(stderr, "FAIL short_af_unix connect: errno=%d\n", errno);
        if (cli >= 0) close(cli);
        close(srv);
        unlink(sock_path);
        return 1;
    }
    int acc = accept(srv, NULL, NULL);
    if (acc < 0) {
        fprintf(stderr, "FAIL short_af_unix accept: errno=%d\n", errno);
        close(cli);
        close(srv);
        unlink(sock_path);
        return 1;
    }
    const char *msg = "PING";
    char buf[8] = {0};
    errno = 0;
    ssize_t w = write(cli, msg, 4);
    int w_err = errno;
    errno = 0;
    ssize_t r = (w == 4) ? read(acc, buf, 4) : -2;
    int r_err = errno;
    if (w != 4 || r != 4 || memcmp(buf, "PING", 4) != 0) {
        fprintf(stderr,
                "FAIL short_af_unix io: srv=%d cli=%d acc=%d w=%zd(e=%d) r=%zd(e=%d) buf=%02x%02x%02x%02x\n",
                srv, cli, acc, w, w_err, r, r_err,
                (unsigned char)buf[0], (unsigned char)buf[1],
                (unsigned char)buf[2], (unsigned char)buf[3]);
        close(acc);
        close(cli);
        close(srv);
        unlink(sock_path);
        return 1;
    }
    close(acc);
    close(cli);
    close(srv);
    unlink(sock_path);
    printf("PASS short_af_unix\n");
    return 0;
}

static int test_long_af_unix(void) {
    if (mkdir_p_parts() != 0) return 1;
    /* Guest path is 95 bytes; combined with any host rootfs prefix (>15 bytes) it exceeds 107 bytes! */
    const char *sock_path =
        AGCLIO_TEST_TMP "/agclio_long_unix_dir_0123456789/seg_aaaaaaaaaa_bbbbbbbbbb/seg_cccccccccc_dddddddddd/s.sock";
    unlink(sock_path);

    int srv = socket(AF_UNIX, SOCK_STREAM, 0);
    if (srv < 0) {
        fprintf(stderr, "FAIL long_af_unix socket: errno=%d\n", errno);
        return 1;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);

    if (bind(srv, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        fprintf(stderr, "FAIL long_af_unix bind: errno=%d\n", errno);
        close(srv);
        return 1;
    }
    if (listen(srv, 2) != 0) {
        fprintf(stderr, "FAIL long_af_unix listen: errno=%d\n", errno);
        close(srv);
        unlink(sock_path);
        return 1;
    }

    int cli = socket(AF_UNIX, SOCK_STREAM, 0);
    if (cli < 0 || connect(cli, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        fprintf(stderr, "FAIL long_af_unix connect: errno=%d\n", errno);
        if (cli >= 0) close(cli);
        close(srv);
        unlink(sock_path);
        return 1;
    }
    int acc = accept(srv, NULL, NULL);
    if (acc < 0) {
        fprintf(stderr, "FAIL long_af_unix accept: errno=%d\n", errno);
        close(cli);
        close(srv);
        unlink(sock_path);
        return 1;
    }
    const char *msg = "PING";
    char buf[8] = {0};
    errno = 0;
    ssize_t w = write(cli, msg, 4);
    int w_err = errno;
    errno = 0;
    ssize_t r = (w == 4) ? read(acc, buf, 4) : -2;
    int r_err = errno;
    if (w != 4 || r != 4 || memcmp(buf, "PING", 4) != 0) {
        fprintf(stderr,
                "FAIL long_af_unix io: srv=%d cli=%d acc=%d w=%zd(e=%d) r=%zd(e=%d) buf=%02x%02x%02x%02x\n",
                srv, cli, acc, w, w_err, r, r_err,
                (unsigned char)buf[0], (unsigned char)buf[1],
                (unsigned char)buf[2], (unsigned char)buf[3]);
        close(acc);
        close(cli);
        close(srv);
        unlink(sock_path);
        return 1;
    }
    close(acc);
    close(cli);
    close(srv);
    unlink(sock_path);
    printf("PASS long_af_unix\n");
    return 0;
}

static int test_sigaction_sa_mask(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_sigusr1;
    sigfillset(&sa.sa_mask); /* Deliberately includes SIGSYS! */
    if (sigaction(SIGUSR1, &sa, NULL) != 0) {
        fprintf(stderr, "FAIL sigaction_sa_mask install: errno=%d\n", errno);
        return 1;
    }
    if (raise(SIGUSR1) != 0) {
        fprintf(stderr, "FAIL sigaction_sa_mask raise: errno=%d\n", errno);
        return 1;
    }
    if (!g_usr1_called || g_usr1_stat_rc != 0) {
        fprintf(stderr, "FAIL sigaction_sa_mask handler: called=%d stat_rc=%d\n",
                (int)g_usr1_called, (int)g_usr1_stat_rc);
        return 1;
    }
    printf("PASS sigaction_sa_mask\n");
    return 0;
}

static int test_argv_envp_and_random(const char *self_path) {
    /* First capture our own AT_RANDOM bytes */
    const unsigned char *r0 = (const unsigned char *)getauxval(AT_RANDOM);
    if (!r0) {
        fprintf(stderr, "FAIL at_random: AT_RANDOM is null\n");
        return 1;
    }
    int all_zero = 1;
    for (int i = 0; i < 16; i++) {
        if (r0[i] != 0) all_zero = 0;
    }
    if (all_zero) {
        fprintf(stderr, "FAIL at_random: all zero\n");
        return 1;
    }

    int pfd[2];
    if (pipe(pfd) != 0) {
        fprintf(stderr, "FAIL pipe: errno=%d\n", errno);
        return 1;
    }
    pid_t pid = fork();
    if (pid < 0) {
        fprintf(stderr, "FAIL fork: errno=%d\n", errno);
        return 1;
    }
    if (pid == 0) {
        close(pfd[0]);
        dup2(pfd[1], 1);
        close(pfd[1]);
        /* Build 300 args and 320 env vars (> old 255 cap!) */
        char *argv[304];
        static char arg_bufs[300][16];
        argv[0] = (char *)self_path;
        argv[1] = "--child-check";
        for (int i = 0; i < 300; i++) {
            snprintf(arg_bufs[i], sizeof(arg_bufs[i]), "a%03d", i);
            argv[2 + i] = arg_bufs[i];
        }
        argv[302] = NULL;

        char *envp[322];
        static char env_bufs[320][32];
        for (int i = 0; i < 320; i++) {
            snprintf(env_bufs[i], sizeof(env_bufs[i]), "AGCLIO_E%03d=val_%03d", i, i);
            envp[i] = env_bufs[i];
        }
        envp[320] = "PATH=/bin:/usr/bin";
        envp[321] = NULL;

        execve(self_path, argv, envp);
        _exit(127);
    }
    close(pfd[1]);
    unsigned char child_rand[16] = {0};
    ssize_t n = read(pfd[0], child_rand, 16);
    close(pfd[0]);
    int status = 0;
    if (waitpid(pid, &status, 0) < 0 || !WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        fprintf(stderr, "FAIL argv_envp_320 child exit status=0x%x\n", status);
        return 1;
    }
    if (n != 16 || memcmp(r0, child_rand, 16) == 0) {
        fprintf(stderr, "FAIL at_random_entropy: n=%zd identical=%d\n", n, memcmp(r0, child_rand, 16) == 0);
        return 1;
    }
    printf("PASS argv_envp_320\n");
    printf("PASS at_random_entropy\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--child-check") == 0) {
        const char *v = getenv("AGCLIO_E319");
        if (argc != 302 || strcmp(argv[301], "a299") != 0 || !v || strcmp(v, "val_319") != 0) {
            fprintf(stderr, "child mismatch: argc=%d last=%s env319=%s\n",
                    argc, argc > 0 ? argv[argc - 1] : "", v ? v : "(null)");
            return 2;
        }
        const unsigned char *r = (const unsigned char *)getauxval(AT_RANDOM);
        if (!r || write(1, r, 16) != 16) return 3;
        return 0;
    }

    long pagesz = sysconf(_SC_PAGESIZE);
    printf("INFO pagesz=%ld\n", pagesz);

    int fail = 0;
    fail |= test_futimens();
    fail |= test_short_af_unix();
    fail |= test_long_af_unix();
    fail |= test_sigaction_sa_mask();
    fail |= test_argv_envp_and_random(argv[0]);

    if (fail == 0) {
        printf("M4_COMPAT_ALL_PASS\n");
    }
    return fail;
}
