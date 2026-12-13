/* Standalone source for explicitly authorized disposable rootfs acceptance.
 * Arguments: empty rootfs test directory, empty externally bound test directory.
 * No normal app startup, no package database modification.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/fs.h>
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

    /* Link an already open file, then copy the descriptor across the old
     * 256-bit tracker boundary. Reusing the number must not reuse the count. */
    int before = openat(root, "root-source", O_RDONLY);
    CHECK(before >= 0);
    CHECK(linkat(root, "root-source", root, "root-alias", 0) == 0);
    int alias_fd = openat(root, "root-alias", O_RDONLY);
    CHECK(alias_fd >= 0);
    int copy = dup(alias_fd);
    CHECK(copy >= 0);
    int high = fcntl(copy, F_DUPFD_CLOEXEC, 256);
    CHECK(high >= 256 || (high == -1 && errno == EINVAL));
    if (high < 0) puts("high FD check skipped: descriptor limit below 257");
    int descriptors[] = {before, alias_fd, copy, high};
    for (unsigned i = 0; i < sizeof(descriptors) / sizeof(descriptors[0]); ++i) {
        int fd = descriptors[i];
        if (fd < 0) continue;
        struct stat st;
        CHECK(fstat(fd, &st) == 0 && st.st_nlink == 2);
        CHECK(fstatat(fd, "", &st, AT_EMPTY_PATH) == 0 && st.st_nlink == 2);
#ifdef SYS_statx
        struct statx by_fd = {0};
        CHECK(syscall(SYS_statx, fd, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &by_fd) == 0);
        CHECK((by_fd.stx_mask & STATX_NLINK) && by_fd.stx_nlink == 2);
#endif
    }
    int ordinary = openat(bind, "bind-source", O_RDONLY);
    struct stat reused;
    CHECK(ordinary >= 0 && dup2(ordinary, copy) == copy);
    CHECK(fstat(copy, &reused) == 0 && reused.st_nlink == 1);
    CHECK(close(ordinary) == 0);
    CHECK(close(copy) == 0 && close(alias_fd) == 0);
    if (high >= 0) CHECK(close(high) == 0);

    /* Renaming one member onto another is a no-op. Failed mutations must
     * leave both names and the count intact. */
    CHECK(renameat(root, "root-source", root, "root-alias") == 0);
    CHECK(unlinkat(root, "root-alias", 0x40000000) == -1 && errno == EINVAL);
    CHECK(create(root, "replacement", 'N'));
    CHECK(syscall(SYS_renameat2, root, "replacement", root, "root-alias", RENAME_NOREPLACE) == -1 && errno == EEXIST);
    CHECK(syscall(SYS_renameat2, root, "replacement", root, "root-alias", RENAME_EXCHANGE) == 0);
    CHECK(contents(root, "root-alias", 'N') && contents(root, "replacement", 'R'));
    CHECK(syscall(SYS_renameat2, root, "replacement", root, "root-alias", RENAME_EXCHANGE) == 0);
    CHECK(unlinkat(root, "replacement", 0) == 0);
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
    CHECK(fstat(before, &a) == 0 && a.st_nlink == 1);
    CHECK(close(before) == 0);

    /* Tracked writable projects must provide hardlink semantics. Other
     * bindings may reject native links. Inspect the backing separately. */
    int project = !strncmp(argv[2], "/opt/agclio/projects/", sizeof("/opt/agclio/projects/") - 1) ||
                  !strncmp(argv[2], "/workspace/", sizeof("/workspace/") - 1);
    CHECK(create(bind, "occupied", 'K'));
    CHECK(linkat(bind, "bind-source", bind, "occupied", 0) == -1 && errno == EEXIST);
    CHECK(contents(bind, "occupied", 'K'));
    CHECK(unlinkat(bind, "occupied", 0) == 0);
    CHECK(linkat(bind, "missing", bind, "bind-alias", 0) == -1 && errno == ENOENT);
    int rc = linkat(bind, "bind-source", bind, "bind-alias", 0);
    int link_error = errno;
    CHECK(fstatat(bind, "bind-source", &a, AT_SYMLINK_NOFOLLOW) == 0 && S_ISREG(a.st_mode));
    if (rc == 0) {
        CHECK(fstatat(bind, "bind-alias", &b, AT_SYMLINK_NOFOLLOW) == 0 && S_ISREG(b.st_mode));
        CHECK(a.st_ino == b.st_ino && a.st_dev == b.st_dev);
        CHECK(a.st_nlink == 2 && b.st_nlink == 2);
        int writer = openat(bind, "bind-alias", O_WRONLY | O_NOFOLLOW);
        CHECK(writer >= 0 && write(writer, "W", 1) == 1 && close(writer) == 0);
        CHECK(contents(bind, "bind-source", 'W'));
        CHECK(linkat(bind, "bind-alias", bind, "third", 0) == 0);
        CHECK(fstatat(bind, "third", &b, AT_SYMLINK_NOFOLLOW) == 0 && b.st_nlink == 3);
        CHECK(unlinkat(bind, "bind-alias", 0) == 0);
        CHECK(renameat(bind, "third", bind, "moved") == 0);
        CHECK(contents(bind, "moved", 'W'));
        CHECK(unlinkat(bind, "moved", 0) == 0);
        CHECK(fstatat(bind, "bind-source", &b, AT_SYMLINK_NOFOLLOW) == 0 && b.st_nlink == 1);
    } else {
        CHECK(!project);
        CHECK(link_error == EXDEV || link_error == EPERM || link_error == EACCES ||
              link_error == EOPNOTSUPP);
        CHECK(fstatat(bind, "bind-alias", &b, AT_SYMLINK_NOFOLLOW) == -1 && errno == ENOENT);
        printf("native-bind-link errno=%d\n", link_error);
    }
    CHECK(contents(bind, "bind-source", rc == 0 ? 'W' : 'B'));
    CHECK(unlinkat(root, "root-alias", 0) == 0);
    CHECK(unlinkat(bind, "bind-source", 0) == 0);
    close(root);
    close(bind);
    puts("boundary fixture passed; independent host inspection still required");
    return 0;
}
