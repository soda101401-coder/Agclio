/* Standalone source for explicitly authorized disposable rootfs acceptance.
 * Arguments: empty rootfs test directory, empty externally bound test directory.
 * No normal app startup, no package database modification.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/stat.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "%s:%d: %s (errno=%d)\n", __FILE__, __LINE__, #expr, errno); \
    return 1; } } while (0)

static int contents(int dir, const char *name, char expected) {
    char actual = 0;
    int fd = openat(dir, name, O_RDONLY);
    if (fd < 0) return 0;
    int ok = read(fd, &actual, 1) == 1 && actual == expected;
    close(fd);
    return ok;
}

static int create(int dir, const char *name, char value) {
    int fd = openat(dir, name, O_CREAT | O_EXCL | O_WRONLY, 0600);
    if (fd < 0) return 0;
    int ok = write(fd, &value, 1) == 1;
    if (close(fd) < 0) ok = 0;
    return ok;
}

int main(int argc, char **argv) {
    CHECK(argc == 3);
    int root = open(argv[1], O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    int bind = open(argv[2], O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    CHECK(root >= 0 && bind >= 0);
    CHECK(create(root, "root-source", 'R'));
    CHECK(create(bind, "bind-source", 'B'));

    /* Path-relative directory descriptors force translation, not a guest
     * pathname-prefix test. Raw renameat is used, not mv's copy fallback. */
    errno = 0;
    CHECK(linkat(root, "root-source", bind, "cross-root", 0) == -1 && errno == EXDEV);
    errno = 0;
    CHECK(linkat(bind, "bind-source", root, "cross-bind", 0) == -1 && errno == EXDEV);
    errno = 0;
    CHECK(renameat(root, "root-source", bind, "cross-root") == -1 && errno == EXDEV);
    errno = 0;
    CHECK(renameat(bind, "bind-source", root, "cross-bind") == -1 && errno == EXDEV);
    CHECK(contents(root, "root-source", 'R') && contents(bind, "bind-source", 'B'));

    CHECK(linkat(root, "root-source", root, "root-alias", 0) == 0);
    struct stat a, b;
    CHECK(fstatat(root, "root-source", &a, AT_SYMLINK_NOFOLLOW) == 0);
    CHECK(fstatat(root, "root-alias", &b, AT_SYMLINK_NOFOLLOW) == 0);
    CHECK(S_ISREG(a.st_mode) && S_ISREG(b.st_mode));
    CHECK(a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_nlink == 2 && b.st_nlink == 2);
#ifdef SYS_statx
    struct statx x = {0}, y = {0};
    CHECK(syscall(SYS_statx, root, "root-source", AT_SYMLINK_NOFOLLOW, STATX_BASIC_STATS, &x) == 0);
    CHECK(syscall(SYS_statx, root, "root-alias", AT_SYMLINK_NOFOLLOW, STATX_BASIC_STATS, &y) == 0);
    CHECK((x.stx_mask & (STATX_INO | STATX_NLINK)) == (STATX_INO | STATX_NLINK));
    CHECK((y.stx_mask & (STATX_INO | STATX_NLINK)) == (STATX_INO | STATX_NLINK));
    CHECK(x.stx_ino == y.stx_ino && x.stx_nlink == 2 && y.stx_nlink == 2);
#else
    fprintf(stderr, "statx syscall number unavailable; acceptance incomplete\n");
    return 2;
#endif
    int alias = openat(root, "root-alias", O_WRONLY);
    CHECK(alias >= 0 && write(alias, "X", 1) == 1);
    CHECK(close(alias) == 0 && contents(root, "root-source", 'X'));
    CHECK(unlinkat(root, "root-source", 0) == 0 && contents(root, "root-alias", 'X'));
    CHECK(fstatat(root, "root-alias", &a, AT_SYMLINK_NOFOLLOW) == 0 && a.st_nlink == 1);

    /* Same host binding: either real link or real denial, never conversion.
     * Android-side lstat of both paths remains a mandatory independent check. */
    int rc = linkat(bind, "bind-source", bind, "bind-alias", 0);
    int link_error = errno;
    CHECK(fstatat(bind, "bind-source", &a, AT_SYMLINK_NOFOLLOW) == 0 && S_ISREG(a.st_mode));
    if (rc == 0) {
        CHECK(fstatat(bind, "bind-alias", &b, AT_SYMLINK_NOFOLLOW) == 0 && S_ISREG(b.st_mode));
        CHECK(a.st_ino == b.st_ino && a.st_dev == b.st_dev);
        CHECK(unlinkat(bind, "bind-alias", 0) == 0);
    } else {
        printf("native-bind-link errno=%d\n", link_error);
    }
    CHECK(contents(bind, "bind-source", 'B'));
    CHECK(unlinkat(root, "root-alias", 0) == 0);
    CHECK(unlinkat(bind, "bind-source", 0) == 0);
    close(root);
    close(bind);
    puts("boundary fixture passed; independent host inspection still required");
    return 0;
}
