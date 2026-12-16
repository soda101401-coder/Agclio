/* Optional standalone Linux guest acceptance fixture. Not run at app startup.
 * Compile with: cc -O2 -pthread guest-compat-extra.c -o guest-compat-extra
 * Usage: guest-compat-extra [--ro-dir <readonly-dir>] [--bind-dir <empty-dir>]
 * Reports each compatibility area individually as <name>=<status>.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/sem.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#if defined(__has_include)
#if __has_include(<linux/openat2.h>)
#include <linux/openat2.h>
#define AGCLIO_HAVE_LINUX_OPENAT2 1
#endif
#endif

#ifndef AGCLIO_HAVE_LINUX_OPENAT2
struct open_how {
    uint64_t flags;
    uint64_t mode;
    uint64_t resolve;
};
#define RESOLVE_NO_XDEV       0x01
#define RESOLVE_NO_MAGICLINKS 0x02
#define RESOLVE_NO_SYMLINKS   0x04
#define RESOLVE_BENEATH       0x08
#define RESOLVE_IN_ROOT       0x10
#endif

#ifndef O_TMPFILE
#define O_TMPFILE (020000000 | O_DIRECTORY)
#endif

union agclio_semun {
    int val;
    struct semid_ds *buf;
    unsigned short *array;
};

static void report_str(const char *name, const char *status) {
    printf("%s=%s\n", name, status);
    fflush(stdout);
}

static int child_ok(pid_t pid) {
    int status = 0;
    if (pid <= 0) return 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return 0;
    }
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

static int create_file(int dirfd, const char *name, const char *data, size_t len) {
    int fd = openat(dirfd, name, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    ssize_t wrote = write(fd, data, len);
    int close_rc = close(fd);
    return (wrote == (ssize_t)len && close_rc == 0) ? 0 : -1;
}

static int read_first_byte(int fd, char *out) {
    if (fd < 0) return -1;
    ssize_t n = pread(fd, out, 1, 0);
    return n == 1 ? 0 : -1;
}

static void probe_scoped_hardlink(const char *base_dir, const char *key) {
#ifndef SYS_openat2
    (void)base_dir;
    report_str(key, "enosys");
#else
    const char *result = "failed:setup";
    int dir = open(base_dir, O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    if (dir < 0) {
        report_str(key, result);
        return;
    }
    struct stat original;
    if (create_file(dir, "one", "H", 1) ||
        fstatat(dir, "one", &original, 0)) goto done;
    struct open_how plain = {.flags = O_RDONLY | O_CLOEXEC, .resolve = RESOLVE_BENEATH};
    int initial = (int)syscall(SYS_openat2, dir, "one", &plain, sizeof(plain));
    if (initial < 0) {
        result = errno == ENOSYS ? "enosys" : "failed:plain_beneath";
        goto done;
    }
    close(initial);
    result = "failed:link";
    if (linkat(dir, "one", dir, "two", 0) ||
        symlinkat("one", dir, "real-link")) goto done;
    result = "failed:unlink";

    const uint64_t scopes[] = {RESOLVE_NO_SYMLINKS, RESOLVE_BENEATH,
                               RESOLVE_IN_ROOT, RESOLVE_BENEATH | RESOLVE_NO_SYMLINKS};
    for (int count = 2; count >= 1; --count) {
        if (count == 1 && unlinkat(dir, "two", 0)) goto done;
        for (size_t i = 0; i < sizeof(scopes) / sizeof(scopes[0]); ++i) {
            struct open_how how = {.flags = O_RDONLY | O_CLOEXEC, .resolve = scopes[i]};
            const char *name = count == 2 ? "two" : "one";
            int fd = (int)syscall(SYS_openat2, dir, name, &how, sizeof(how));
            if (fd < 0) {
                result = errno == ENOSYS ? "enosys" : "failed:scoped_open";
                goto done;
            }
            struct stat st;
            char byte;
            int ok = !fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_ino == original.st_ino &&
                     st.st_dev == original.st_dev && st.st_nlink == (nlink_t)count &&
                     !read_first_byte(fd, &byte) && byte == 'H';
            close(fd);
            if (!ok) {
                result = "failed:identity";
                goto done;
            }
        }
    }
    struct open_how how = {.flags = O_PATH | O_NOFOLLOW | O_CLOEXEC, .resolve = RESOLVE_NO_SYMLINKS};
    int fd = (int)syscall(SYS_openat2, dir, "one", &how, sizeof(how));
    struct stat pinned;
    int ok = fd >= 0 && !fstat(fd, &pinned) && S_ISREG(pinned.st_mode) && pinned.st_ino == original.st_ino;
    if (fd >= 0) close(fd);
    result = "failed:path_fd";
    if (!ok) goto done;
    how.flags = O_RDONLY;
    fd = (int)syscall(SYS_openat2, dir, "real-link", &how, sizeof(how));
    result = "failed:real_symlink";
    if (fd >= 0 || errno != ELOOP) {
        if (fd >= 0) close(fd);
        goto done;
    }
    /* Even a verified store member cannot make an absolute BENEATH
     * request valid. Use a real target so ENOENT cannot mask a bypass. */
    char absolute[PATH_MAX];
    int n = snprintf(absolute, sizeof(absolute), "%s/one", base_dir);
    result = "failed:absolute_beneath";
    if (n < 0 || (size_t)n >= sizeof(absolute)) goto done;
    if (absolute[0] == '/') {
        how.resolve = RESOLVE_BENEATH;
        fd = (int)syscall(SYS_openat2, dir, absolute, &how, sizeof(how));
        if (fd >= 0 || errno != EXDEV) {
            if (fd >= 0) close(fd);
            goto done;
        }
    }
    how.resolve = RESOLVE_NO_SYMLINKS;
    how.flags = O_CREAT | O_EXCL | O_WRONLY;
    fd = (int)syscall(SYS_openat2, dir, "one", &how, sizeof(how));
    result = fd < 0 && errno == EEXIST ? "available" : "failed:exclusive";
    if (fd >= 0) close(fd);
done:
    unlinkat(dir, "real-link", 0);
    unlinkat(dir, "two", 0);
    unlinkat(dir, "one", 0);
    close(dir);
    report_str(key, result);
#endif
}

static void probe_openat2(const char *base_dir) {
#ifndef SYS_openat2
    (void)base_dir;
    report_str("openat2", "enosys");
    report_str("openat2-tmpfile", "enosys");
    return;
#else
    char sub_path[PATH_MAX];
    char outside_path[PATH_MAX];
    int base_fd = open(base_dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (base_fd < 0) {
        report_str("openat2", "failed:open_base");
        return;
    }
    if (mkdirat(base_fd, "sub", 0700) < 0 ||
        create_file(base_fd, "outside.txt", "X", 1) < 0) {
        close(base_fd);
        report_str("openat2", "failed:setup_base");
        return;
    }
    int sub_fd = openat(base_fd, "sub", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (sub_fd < 0) {
        unlinkat(base_fd, "outside.txt", 0);
        unlinkat(base_fd, "sub", AT_REMOVEDIR);
        close(base_fd);
        report_str("openat2", "failed:open_sub");
        return;
    }

    int setup_ok =
        create_file(sub_fd, "file.txt", "O", 1) == 0 &&
        symlinkat("file.txt", sub_fd, "link.txt") == 0 &&
        symlinkat("../outside.txt", sub_fd, "escape.txt") == 0;
    if (!setup_ok) {
        report_str("openat2", "failed:setup_sub");
        goto cleanup;
    }

    struct open_how how;
    memset(&how, 0, sizeof(how));
    how.flags = O_RDONLY | O_CLOEXEC;

    /* 1. Basic openat2 availability check */
    errno = 0;
    int fd = (int)syscall(SYS_openat2, sub_fd, "file.txt", &how, sizeof(how));
    if (fd < 0) {
        if (errno == ENOSYS) {
            report_str("openat2", "enosys");
            report_str("openat2-tmpfile", "enosys");
        } else if (errno == EOPNOTSUPP) {
            report_str("openat2", "eopnotsupp");
            report_str("openat2-tmpfile", "eopnotsupp");
        } else {
            char buf[32];
            snprintf(buf, sizeof(buf), "failed:%d", errno);
            report_str("openat2", buf);
        }
        goto cleanup;
    }
    char c = 0;
    int ok = (read_first_byte(fd, &c) == 0 && c == 'O');
    close(fd);
    if (!ok) {
        report_str("openat2", "failed:basic_read");
        goto cleanup;
    }

    /* 2. RESOLVE_BENEATH: in-tree succeeds, parent traversal and escaping symlink fail with EXDEV */
    memset(&how, 0, sizeof(how));
    how.flags = O_RDONLY | O_CLOEXEC;
    how.resolve = RESOLVE_BENEATH;
    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "file.txt", &how, sizeof(how));
    if (fd < 0) {
        if (errno == ENOSYS) {
            report_str("openat2", "enosys");
            goto check_tmpfile;
        }
        if (errno == EOPNOTSUPP) {
            report_str("openat2", "eopnotsupp");
            goto check_tmpfile;
        }
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }
    close(fd);

    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "../outside.txt", &how, sizeof(how));
    if (fd >= 0) {
        close(fd);
        report_str("openat2", "failed:beneath_dotdot");
        goto cleanup;
    }
    if (errno != EXDEV) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }

    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "escape.txt", &how, sizeof(how));
    if (fd >= 0) {
        close(fd);
        report_str("openat2", "failed:beneath_symlink");
        goto cleanup;
    }
    if (errno != EXDEV) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }

    /* An internal relative symlink is legal with BENEATH. */
    fd = (int)syscall(SYS_openat2, sub_fd, "link.txt", &how, sizeof(how));
    if (fd < 0 || read_first_byte(fd, &c) || c != 'O') {
        if (fd >= 0) close(fd);
        report_str("openat2", "failed:beneath_internal_symlink");
        goto cleanup;
    }
    close(fd);

    /* 3. RESOLVE_IN_ROOT: leading / and /../ clamp inside sub_fd */
    memset(&how, 0, sizeof(how));
    how.flags = O_RDONLY | O_CLOEXEC;
    how.resolve = RESOLVE_IN_ROOT;
    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "/../file.txt", &how, sizeof(how));
    if (fd < 0) {
        if (errno == ENOSYS) {
            report_str("openat2", "enosys");
            goto check_tmpfile;
        }
        if (errno == EOPNOTSUPP) {
            report_str("openat2", "eopnotsupp");
            goto check_tmpfile;
        }
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }
    c = 0;
    ok = (read_first_byte(fd, &c) == 0 && c == 'O');
    close(fd);
    if (!ok) {
        report_str("openat2", "failed:in_root_read");
        goto cleanup;
    }

    /* 4. RESOLVE_NO_SYMLINKS: regular file succeeds, symlink fails with ELOOP */
    memset(&how, 0, sizeof(how));
    how.flags = O_RDONLY | O_CLOEXEC;
    how.resolve = RESOLVE_NO_SYMLINKS;
    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "file.txt", &how, sizeof(how));
    if (fd < 0) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }
    close(fd);

    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "link.txt", &how, sizeof(how));
    if (fd >= 0) {
        close(fd);
        report_str("openat2", "failed:no_symlinks_allowed");
        goto cleanup;
    }
    if (errno != ELOOP) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }

    /* 5. RESOLVE_NO_MAGICLINKS: regular file succeeds; /proc/self/fd/<fd> fails with ELOOP when /proc is mounted */
    memset(&how, 0, sizeof(how));
    how.flags = O_RDONLY | O_CLOEXEC;
    how.resolve = RESOLVE_NO_MAGICLINKS;
    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "file.txt", &how, sizeof(how));
    if (fd < 0) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }
    char procfd[64];
    snprintf(procfd, sizeof(procfd), "/proc/self/fd/%d", fd);
    struct stat st;
    if (stat(procfd, &st) == 0) {
        errno = 0;
        int mfd = (int)syscall(SYS_openat2, AT_FDCWD, procfd, &how, sizeof(how));
        if (mfd >= 0) {
            close(mfd);
            close(fd);
            report_str("openat2", "failed:no_magiclinks_allowed");
            goto cleanup;
        }
        if (errno != ELOOP && errno != ENOENT) {
            int err = errno;
            close(fd);
            char buf[32];
            snprintf(buf, sizeof(buf), "failed:%d", err);
            report_str("openat2", buf);
            goto cleanup;
        }
    }
    close(fd);

    how.resolve = RESOLVE_IN_ROOT | RESOLVE_BENEATH;
    fd = (int)syscall(SYS_openat2, sub_fd, "file.txt", &how, sizeof(how));
    if (fd >= 0 || errno != EINVAL) {
        if (fd >= 0) close(fd);
        report_str("openat2", "failed:conflicting_scope");
        goto cleanup;
    }
    how.resolve = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "file.txt", &how, sizeof(how) - 1);
    if (fd >= 0 || errno != EINVAL) {
        if (fd >= 0) close(fd);
        report_str("openat2", "failed:short_how");
        goto cleanup;
    }

    /* 6. Oversized open_how: zeroed trailing bytes succeed; non-zero trailing bytes fail with E2BIG */
    struct {
        struct open_how base;
        uint64_t extra;
    } big_how;
    memset(&big_how, 0, sizeof(big_how));
    big_how.base.flags = O_RDONLY | O_CLOEXEC;
    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "file.txt", &big_how, sizeof(big_how));
    if (fd < 0) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }
    close(fd);

    big_how.extra = 1;
    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, "file.txt", &big_how, sizeof(big_how));
    if (fd >= 0) {
        close(fd);
        report_str("openat2", "failed:oversized_nonzero");
        goto cleanup;
    }
    if (errno != E2BIG) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2", buf);
        goto cleanup;
    }

    report_str("openat2", "available");

check_tmpfile:
    /* 7. openat2 with O_TMPFILE flag handling */
    memset(&how, 0, sizeof(how));
    how.flags = O_TMPFILE | O_RDWR | O_CLOEXEC;
    how.mode = 0600;
    errno = 0;
    fd = (int)syscall(SYS_openat2, sub_fd, ".", &how, sizeof(how));
    if (fd >= 0) {
        char t = 0;
        int tmp_ok = (write(fd, "T", 1) == 1 && pread(fd, &t, 1, 0) == 1 && t == 'T');
        close(fd);
        report_str("openat2-tmpfile", tmp_ok ? "available" : "failed:io");
    } else if (errno == EOPNOTSUPP) {
        report_str("openat2-tmpfile", "eopnotsupp");
    } else if (errno == ENOSYS) {
        report_str("openat2-tmpfile", "enosys");
    } else {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:%d", errno);
        report_str("openat2-tmpfile", buf);
    }

cleanup:
    (void)sub_path;
    (void)outside_path;
    unlinkat(sub_fd, "escape.txt", 0);
    unlinkat(sub_fd, "link.txt", 0);
    unlinkat(sub_fd, "file.txt", 0);
    close(sub_fd);
    unlinkat(base_fd, "outside.txt", 0);
    unlinkat(base_fd, "sub", AT_REMOVEDIR);
    close(base_fd);
#endif
}

static int find_regular_file(const char *dir_path, char *out, size_t out_size) {
    DIR *dp = opendir(dir_path);
    if (!dp) return -1;
    struct dirent *ent;
    while ((ent = readdir(dp)) != NULL) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        int n = snprintf(out, out_size, "%s/%s", dir_path, ent->d_name);
        if (n < 0 || (size_t)n >= out_size) continue;
        struct stat st;
        if (lstat(out, &st) == 0 && S_ISREG(st.st_mode)) {
            closedir(dp);
            return 0;
        }
    }
    closedir(dp);
    return -1;
}

static void probe_ro_mount(const char *ro_dir) {
    if (!ro_dir || ro_dir[0] == '\0') {
        report_str("ro-mount", "skipped");
        return;
    }

    char existing[PATH_MAX];
    char probe_new[PATH_MAX];
    char probe_dst[PATH_MAX];
    snprintf(probe_new, sizeof(probe_new), "%s/.agclio-ro-probe-%ld", ro_dir, (long)getpid());
    snprintf(probe_dst, sizeof(probe_dst), "%s/.agclio-ro-dst-%ld", ro_dir, (long)getpid());

    /* 1. open(O_WRONLY|O_CREAT) must fail with EROFS */
    errno = 0;
    int fd = open(probe_new, O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
    if (fd >= 0) {
        close(fd);
        unlink(probe_new);
        report_str("ro-mount", "failed:open_wronly_succeeded");
        return;
    }
    if (errno != EROFS) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:open_wronly_%d", errno);
        report_str("ro-mount", buf);
        return;
    }

    int has_existing = (find_regular_file(ro_dir, existing, sizeof(existing)) == 0);
    const char *target = has_existing ? existing : probe_new;

    /* 2. unlink must fail with EROFS */
    errno = 0;
    if (unlink(target) == 0 || errno != EROFS) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:unlink_%d", errno);
        report_str("ro-mount", buf);
        return;
    }

    /* 3. chmod must fail with EROFS */
    errno = 0;
    const char *chmod_target = has_existing ? existing : ro_dir;
    if (chmod(chmod_target, 0600) == 0 || errno != EROFS) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:chmod_%d", errno);
        report_str("ro-mount", buf);
        return;
    }

    /* 4. rename must fail with EROFS */
    errno = 0;
    if (rename(target, probe_dst) == 0 || errno != EROFS) {
        char buf[32];
        snprintf(buf, sizeof(buf), "failed:rename_%d", errno);
        report_str("ro-mount", buf);
        return;
    }

    /* 5. open(O_RDONLY) and open(O_RDONLY|O_CREAT) on an existing file must succeed */
    if (has_existing) {
        errno = 0;
        fd = open(existing, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            char buf[32];
            snprintf(buf, sizeof(buf), "failed:open_rdonly_%d", errno);
            report_str("ro-mount", buf);
            return;
        }
        close(fd);

        errno = 0;
        fd = open(existing, O_RDONLY | O_CREAT | O_CLOEXEC, 0600);
        if (fd < 0) {
            char buf[32];
            snprintf(buf, sizeof(buf), "failed:open_rdonly_creat_%d", errno);
            report_str("ro-mount", buf);
            return;
        }
        close(fd);
    } else {
        /* No regular file inside ro_dir; verify O_RDONLY on the directory itself still works. */
        fd = open(ro_dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (fd < 0) {
            char buf[32];
            snprintf(buf, sizeof(buf), "failed:open_rodir_%d", errno);
            report_str("ro-mount", buf);
            return;
        }
        close(fd);
    }

    report_str("ro-mount", "available");
}

static void probe_sysv_sem(void) {
    errno = 0;
    int semid = semget(IPC_PRIVATE, 1, IPC_CREAT | 0600);
    if (semid < 0) {
        if (errno == ENOSYS) {
            report_str("sysv-sem", "enosys");
        } else {
            report_str("sysv-sem", "unavailable");
        }
        return;
    }

    union agclio_semun arg;
    arg.val = 1;
    if (semctl(semid, 0, SETVAL, arg) < 0) {
        semctl(semid, 0, IPC_RMID);
        report_str("sysv-sem", "unavailable");
        return;
    }

    int ok = 1;
    pid_t child = fork();
    if (child < 0) {
        semctl(semid, 0, IPC_RMID);
        report_str("sysv-sem", "failed:fork");
        return;
    }
    if (child == 0) {
        struct sembuf dec = { .sem_num = 0, .sem_op = -1, .sem_flg = 0 };
        struct sembuf inc = { .sem_num = 0, .sem_op = 1, .sem_flg = 0 };
        if (semop(semid, &dec, 1) < 0) _exit(1);
        int mid = semctl(semid, 0, GETVAL);
        if (mid != 0) _exit(2);
        if (semop(semid, &inc, 1) < 0) _exit(3);
        _exit(0);
    }

    if (!child_ok(child)) {
        ok = 0;
    } else {
        struct sembuf dec = { .sem_num = 0, .sem_op = -1, .sem_flg = 0 };
        struct sembuf inc = { .sem_num = 0, .sem_op = 1, .sem_flg = 0 };
        if (semop(semid, &dec, 1) < 0 || semctl(semid, 0, GETVAL) != 0 ||
            semop(semid, &inc, 1) < 0 || semctl(semid, 0, GETVAL) != 1) {
            ok = 0;
        }
    }

    if (semctl(semid, 0, IPC_RMID) < 0) {
        ok = 0;
    } else {
        errno = 0;
        if (semctl(semid, 0, GETVAL) != -1 || (errno != EINVAL && errno != EIDRM)) {
            ok = 0;
        }
    }

    report_str("sysv-sem", ok ? "available" : "unavailable");
}

static void probe_page_16k_extra(const char *base_dir) {
    long page = sysconf(_SC_PAGESIZE);
    printf("page-size=%ld\n", page);
    fflush(stdout);
    if (page < 4096 || (page & (page - 1)) != 0) {
        report_str("page-16k-extra", "failed:pagesize");
        return;
    }

    /* 1. mremap(MREMAP_MAYMOVE) */
    unsigned char *mem = mmap(NULL, (size_t)page, PROT_READ | PROT_WRITE,
                              MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) {
        report_str("page-16k-extra", "failed:mmap_anon");
        return;
    }
    mem[0] = 0x5A;
    mem[page - 1] = 0xA5;

    unsigned char *grown = mremap(mem, (size_t)page, (size_t)(2 * page), MREMAP_MAYMOVE);
    if (grown == MAP_FAILED) {
        munmap(mem, (size_t)page);
        report_str("page-16k-extra", "failed:mremap");
        return;
    }
    if (grown[0] != 0x5A || grown[page - 1] != 0xA5) {
        munmap(grown, (size_t)(2 * page));
        report_str("page-16k-extra", "failed:mremap_data");
        return;
    }
    grown[page] = 0x3C;
    grown[2 * page - 1] = 0xC3;

    /* 2. madvise(MADV_DONTNEED) zeroes anonymous private pages on Linux */
    if (madvise(grown, (size_t)(2 * page), MADV_DONTNEED) != 0) {
        munmap(grown, (size_t)(2 * page));
        report_str("page-16k-extra", "failed:madvise");
        return;
    }
    if (grown[0] != 0 || grown[page] != 0 || grown[2 * page - 1] != 0) {
        munmap(grown, (size_t)(2 * page));
        report_str("page-16k-extra", "failed:madvise_zero");
        return;
    }
    munmap(grown, (size_t)(2 * page));

    /* 3. mmap partial-page tail zeroing */
    char partial_path[PATH_MAX];
    snprintf(partial_path, sizeof(partial_path), "%s/partial.bin", base_dir);
    int fd = open(partial_path, O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC, 0600);
    if (fd < 0) {
        report_str("page-16k-extra", "failed:partial_open");
        return;
    }
    const char payload[] = "agclio-16k-ok";
    const size_t payload_len = sizeof(payload) - 1;
    if (write(fd, payload, payload_len) != (ssize_t)payload_len) {
        close(fd);
        unlink(partial_path);
        report_str("page-16k-extra", "failed:partial_write");
        return;
    }

    unsigned char *mapped = mmap(NULL, (size_t)page, PROT_READ, MAP_PRIVATE, fd, 0);
    if (mapped == MAP_FAILED) {
        close(fd);
        unlink(partial_path);
        report_str("page-16k-extra", "failed:partial_mmap");
        return;
    }

    int tail_ok = (memcmp(mapped, payload, payload_len) == 0);
    for (size_t i = payload_len; tail_ok && i < (size_t)page; i++) {
        if (mapped[i] != 0) tail_ok = 0;
    }

    munmap(mapped, (size_t)page);
    close(fd);
    unlink(partial_path);

    report_str("page-16k-extra", tail_ok ? "available" : "failed:partial_tail");
}

int main(int argc, char **argv) {
    alarm(30);
    const char *ro_dir = NULL, *bind_dir = NULL;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--ro-dir") == 0 && i + 1 < argc) {
            ro_dir = argv[++i];
        } else if (strcmp(argv[i], "--bind-dir") == 0 && i + 1 < argc) {
            bind_dir = argv[++i];
        } else {
            fprintf(stderr, "Usage: %s [--ro-dir <readonly-dir>] [--bind-dir <empty-dir>]\n", argv[0]);
            return 2;
        }
    }

    char base_dir[] = "/tmp/agclio-compat-XXXXXX";
    if (!mkdtemp(base_dir)) {
        perror("mkdtemp");
        return 1;
    }

    probe_openat2(base_dir);
    probe_scoped_hardlink(base_dir, "openat2-hardlink");
    if (bind_dir && *bind_dir) {
        char project[PATH_MAX];
        int n = snprintf(project, sizeof(project), "%s/agclio-scope-XXXXXX", bind_dir);
        if (n < 0 || (size_t)n >= sizeof(project) || !mkdtemp(project)) {
            report_str("openat2-project-hardlink", "failed:mkdtemp");
        } else {
            probe_scoped_hardlink(project, "openat2-project-hardlink");
            if (rmdir(project)) report_str("openat2-project-cleanup", "failed:cleanup");
        }
    }
    probe_ro_mount(ro_dir);
    probe_sysv_sem();
    probe_page_16k_extra(base_dir);

    if (rmdir(base_dir) < 0) {
        perror("rmdir");
        return 1;
    }
    puts("agclio-compat-extra=complete");
    return 0;
}
