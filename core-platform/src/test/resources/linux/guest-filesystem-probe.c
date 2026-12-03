/* Disposable rootfs only. Observe real file effects and raw errno. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#define CHECK(x) do { if (!(x)) { fprintf(stderr, "line %d: %s errno=%d\n", __LINE__, #x, errno); return 1; } } while (0)
static int value(int dir, const char *name, char expected) {
    char c = 0;
    int fd = openat(dir, name, O_RDONLY);
    if (fd < 0) return 0;
    int ok = read(fd, &c, 1) == 1 && c == expected;
    close(fd);
    return ok;
}
static int create(int dir, const char *name, char c) {
    int fd = openat(dir, name, O_CREAT | O_EXCL | O_WRONLY, 0600);
    if (fd < 0) return 0;
    int ok = write(fd, &c, 1) == 1;
    return close(fd) == 0 && ok;
}
int main(int argc, char **argv) {
    alarm(30);
    char directory[] = "/tmp/agclio-fs-XXXXXX";
    CHECK(mkdtemp(directory) != NULL);
    int dir = open(directory, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    CHECK(dir >= 0 && create(dir, "a", 'A') && create(dir, "b", 'B'));
    CHECK(fchmodat(dir, "a", 0640, 0) == 0);
    struct stat st;
    CHECK(fstatat(dir, "a", &st, 0) == 0 && (st.st_mode & 0777) == 0640);
    errno = 0;
    CHECK(fchmodat(dir, "missing", 0600, 0) < 0 && errno == ENOENT);
    CHECK(symlinkat("missing", dir, "dangling") == 0);
#ifdef SYS_faccessat2
    errno = 0;
    int rc = syscall(SYS_faccessat2, dir, "dangling", F_OK, AT_SYMLINK_NOFOLLOW);
    if (rc < 0) CHECK(errno == ENOSYS);
    else {
        errno = 0;
        CHECK(syscall(SYS_faccessat2, dir, "dangling", F_OK, 0) < 0 && errno == ENOENT);
    }
    errno = 0;
    rc = syscall(SYS_faccessat2, dir, "missing", F_OK, 0);
    CHECK(rc < 0 && (errno == ENOENT || errno == ENOSYS));
#endif
#ifdef SYS_renameat2
    errno = 0;
    CHECK(syscall(SYS_renameat2, dir, "a", dir, "b", RENAME_NOREPLACE) < 0);
    CHECK(errno == EEXIST || errno == ENOSYS);
    CHECK(value(dir, "a", 'A') && value(dir, "b", 'B'));
    int swapped = syscall(SYS_renameat2, dir, "a", dir, "b", RENAME_EXCHANGE);
    if (swapped < 0) CHECK(errno == ENOSYS || errno == EOPNOTSUPP || errno == EINVAL);
    else {
        CHECK(value(dir, "a", 'B') && value(dir, "b", 'A'));
        CHECK(syscall(SYS_renameat2, dir, "a", dir, "b", RENAME_EXCHANGE) == 0);
    }
#endif
    CHECK(fchdir(dir) == 0);
    char cwd[4096];
    CHECK(getcwd(cwd, sizeof(cwd)) && strcmp(cwd, directory) == 0);
    errno = 0;
    CHECK(chdir("a") < 0 && errno == ENOTDIR);
    errno = 0;
    CHECK(chdir("missing") < 0 && errno == ENOENT);
    CHECK(getcwd(cwd, sizeof(cwd)) && strcmp(cwd, directory) == 0);
    if (getuid() == 0) {
        pid_t child = fork();
        CHECK(child >= 0);
        if (child == 0) {
            /* caller may pass actual _apt UID/GID read from guest passwd;
             * otherwise test a disposable ordinary identity. */
            uid_t uid = argc > 1 ? (uid_t)strtoul(argv[1], NULL, 10) : 65534;
            gid_t gid = argc > 2 ? (gid_t)strtoul(argv[2], NULL, 10) : 65534;
            if (!uid || !gid || setgid(gid) || setuid(uid) || getuid() != uid || getgid() != gid) _exit(1);
            errno = 0;
            if (setuid(0) == 0 || errno != EPERM) _exit(2);
            _exit(0);
        }
        int status;
        CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    } else puts("fake-root transition not tested: launch with -0");
    CHECK(unlinkat(dir, "a", 0) == 0 && unlinkat(dir, "b", 0) == 0 && unlinkat(dir, "dangling", 0) == 0);
    CHECK(chdir("/") == 0 && close(dir) == 0 && rmdir(directory) == 0);
    puts("filesystem fixture passed; host mode/owner inspection still required");
    return 0;
}
