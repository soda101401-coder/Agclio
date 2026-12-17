#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <linux/capability.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <sys/socket.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

/* A signed companion supplies this fixed executable and requests existing Root
 * authorization only on a user's action. This program never accepts a path,
 * executable, environment, UID or mount from that companion or the guest. */
#define ROOT_PARENT "/data/adb"
#define ROOT_VOLUME "agclio-root-ubuntu"
#define SYSTEM_TOOL "/system/bin/toybox"
#define ARCHIVE "candidate.tar.gz"
#define WORK "installing"
#define IMAGE "ubuntu-24.04-arm64"
#define IMAGE_HASH "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
#define MAX_ARCHIVE (40U * 1024U * 1024U)
#define GUEST_UID ((uid_t)65534)
#define GUEST_GID ((gid_t)65534)

static int fail(const char *tag, int code) {
    fprintf(stderr, "%s\n", tag);
    return code;
}

static int close_fail(int fd) {
    if (fd >= 0) close(fd);
    return -1;
}

static int root_dir_at(int parent, const char *child) {
    int fd = openat(parent, child, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    struct stat st;
    if (fd < 0 || fstat(fd, &st) || st.st_uid != 0 || (st.st_mode & 022))
        return close_fail(fd);
    return fd;
}

static int write_all(int fd, const char *p, size_t len) {
    while (len) {
        ssize_t n = write(fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static int await_child(pid_t pid) {
    int status;
    pid_t result;
    do { result = waitpid(pid, &status, 0); } while (result < 0 && errno == EINTR);
    if (result == pid && WIFEXITED(status)) return WEXITSTATUS(status);
    return -1;
}

static pid_t tool(char *const args[], int output) {
    pid_t p = fork();
    if (p != 0) return p;
    if (output >= 0 && dup2(output, STDOUT_FILENO) < 0) _exit(125);
    char *const env[] = {"PATH=/system/bin", "LANG=C", NULL};
    execve(SYSTEM_TOOL, args, env);
    _exit(126);
}

static int verified_archive(void) {
    int fds[2];
    if (pipe2(fds, O_CLOEXEC)) return -1;
    char *const args[] = {"toybox", "sha256sum", ARCHIVE, NULL};
    pid_t p = tool(args, fds[1]);
    close(fds[1]);
    char expected[] = IMAGE_HASH "  " ARCHIVE "\n";
    char actual[sizeof expected];
    size_t total = 0;
    while (total < sizeof actual) {
        ssize_t n = read(fds[0], actual + total, sizeof actual - total);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        total += (size_t)n;
    }
    close(fds[0]);
    int status = p < 0 ? -1 : await_child(p);
    return status == 0 && total == sizeof expected - 1 &&
        !memcmp(expected, actual, total) ? 0 : -1;
}

static int stage_archive(void) {
    int output = open(ARCHIVE, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (output < 0) return -1;
    size_t total = 0;
    char chunk[65536];
    int result = -1;
    for (;;) {
        ssize_t n = read(STDIN_FILENO, chunk, sizeof chunk);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) break;
        if (n == 0) {
            if (total && !fsync(output)) result = 0;
            break;
        }
        total += (size_t)n;
        if (total > MAX_ARCHIVE || write_all(output, chunk, (size_t)n)) break;
    }
    close(output);
    return result;
}

static int install(int volume) {
    int existing = root_dir_at(AT_FDCWD, IMAGE);
    if (existing >= 0) { close(existing); return 0; }
    /* Temporary names are internal, under the checked root-owned volume and
     * exclusive lock. Never remove or replace the previously published image. */
    unlink(ARCHIVE);
    char *const clean[] = {"toybox", "rm", "-rf", WORK, NULL};
    pid_t p = tool(clean, -1);
    if (p < 0 || await_child(p) || mkdir(WORK, 0700)) return fail("INSTALL_STAGE_FAILED", 1);
    int result = 1, guest = -1, home = -1, account = -1;
    if (stage_archive() || verified_archive()) {
        fail("ARCHIVE_NOT_VERIFIED", 1);
        goto out;
    }
    char *const extract[] = {"toybox", "tar", "-xzf", ARCHIVE, "-C", WORK, NULL};
    p = tool(extract, -1);
    if (p < 0 || await_child(p)) goto out;
    guest = root_dir_at(AT_FDCWD, WORK);
    if (guest < 0) goto out;
    home = root_dir_at(guest, "home");
    if (home < 0 || mkdirat(home, "agclio", 0700)) goto out;
    account = root_dir_at(home, "agclio");
    if (account < 0 || fchown(account, GUEST_UID, GUEST_GID) || fsync(account) ||
        fsync(home) || fsync(guest) || rename(WORK, IMAGE)) goto out;
    /* The working directory owns the publish operation and remains locked. */
    if (fsync(volume)) goto out;
    result = 0;
out:
    if (account >= 0) close(account);
    if (home >= 0) close(home);
    if (guest >= 0) close(guest);
    unlink(ARCHIVE);
    if (result) {
        p = tool(clean, -1);
        if (p >= 0) (void)await_child(p);
        fail("INSTALL_FAILED", result);
    }
    return result;
}

static int private_devices(void) {
    int dev = root_dir_at(AT_FDCWD, "dev");
    if (dev < 0) return -1;
    close(dev);
    if (mount("agclio-dev", "dev", "tmpfs", MS_NOSUID | MS_NOEXEC, "mode=0755,size=64k")) return -1;
    if (mknod("dev/null", S_IFCHR | 0666, makedev(1, 3)) ||
        mknod("dev/zero", S_IFCHR | 0666, makedev(1, 5)) ||
        mknod("dev/urandom", S_IFCHR | 0666, makedev(1, 9))) return -1;
    return chmod("dev/null", 0666) || chmod("dev/zero", 0666) || chmod("dev/urandom", 0666);
}

static int drop_guest_identity(void) {
    struct __user_cap_header_struct header = {_LINUX_CAPABILITY_VERSION_3, 0};
    struct __user_cap_data_struct caps[2] = {{0}};
    if (prctl(PR_SET_KEEPCAPS, 0, 0, 0, 0) ||
        setgroups(0, NULL) || setresgid(GUEST_GID, GUEST_GID, GUEST_GID) ||
        setresuid(GUEST_UID, GUEST_UID, GUEST_UID) ||
        syscall(SYS_capset, &header, caps) ||
        prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) ||
        prctl(PR_SET_PDEATHSIG, SIGKILL) || getuid() != GUEST_UID || geteuid() != GUEST_UID)
        return -1;
    return 0;
}

static void guest_shell(int image, int slave, int result, int monitor) {
    /* The PTY is the only device inherited from Android. Namespace-local
     * devices are limited to null, zero and urandom; no host paths are bound. */
    if (unshare(CLONE_NEWNS) || mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) ||
        setsid() < 0 || ioctl(slave, TIOCSCTTY, 0) || fchdir(image) ||
        private_devices() || chroot(".") || chdir("/home/agclio") ||
        drop_guest_identity() || dup2(slave, STDIN_FILENO) < 0 || dup2(slave, STDOUT_FILENO) < 0 || dup2(slave, STDERR_FILENO) < 0) {
        (void)write_all(result, "0", 1);
        _exit(126);
    }
    char ignored;
    if (recv(monitor, &ignored, 1, MSG_PEEK | MSG_DONTWAIT) != -1 || errno != EAGAIN) {
        (void)write_all(result, "0", 1);
        _exit(126);
    }
    if (result != 3) {
        if (dup3(result, 3, O_CLOEXEC) < 0) _exit(126);
        result = 3;
    }
    /* Inherited descriptors must never give the guest access outside chroot. */
    if (syscall(SYS_close_range, 4U, ~0U, 0U)) {
        (void)write_all(result, "0", 1);
        _exit(126);
    }
    char *const args[] = {"bash", "--noprofile", "--norc", "-i", NULL};
    char *const env[] = {"HOME=/home/agclio", "USER=agclio", "LOGNAME=agclio", "LANG=C.UTF-8",
        "TERM=xterm-256color", "PATH=/usr/local/bin:/usr/bin:/bin", "TMPDIR=/tmp", NULL};
    execve("/bin/bash", args, env);
    (void)write_all(result, "0", 1);
    _exit(126);
}

static int receive_exact(int fd, char *p, size_t len) {
    size_t total = 0;
    while (total < len) {
        ssize_t n = read(fd, p + total, len - total);
        if (n < 0 && errno == EINTR) continue;
        if (n == 0) return total == 0 ? 0 : -1;
        if (n < 0) return -1;
        total += (size_t)n;
    }
    return 1;
}

static unsigned u16(const unsigned char *p) {
    return ((unsigned)p[0] << 8U) | p[1];
}

static int pty_input(int master) {
    unsigned char header[3];
    int got = receive_exact(STDIN_FILENO, (char *)header, sizeof header);
    if (got <= 0) return got;
    unsigned len = u16(header + 1);
    if (header[0] == 1 && len > 0 && len <= 16384U) {
        char bytes[16384];
        if (receive_exact(STDIN_FILENO, bytes, len) != 1 || write_all(master, bytes, len)) return -1;
        return 1;
    }
    if (header[0] == 2 && len == 4U) {
        unsigned char packed[4];
        if (receive_exact(STDIN_FILENO, (char *)packed, sizeof packed) != 1) return -1;
        unsigned rows = u16(packed), cols = u16(packed + 2);
        if (rows == 0 || cols == 0 || rows > 1000U || cols > 1000U) return -1;
        struct winsize shape = {.ws_row = (unsigned short)rows, .ws_col = (unsigned short)cols};
        return ioctl(master, TIOCSWINSZ, &shape) ? -1 : 1;
    }
    return -1;
}

static int relay(int master) {
    struct pollfd ports[] = {{master, POLLIN, 0}, {STDIN_FILENO, POLLIN, 0}};
    char chunk[16384];
    for (;;) {
        int n = poll(ports, 2, -1);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return -1;
        if (ports[0].revents) {
            ssize_t bytes = read(master, chunk, sizeof chunk);
            if (bytes == 0 || (bytes < 0 && errno == EIO)) return 0;
            if (bytes < 0 || write_all(STDOUT_FILENO, chunk, (size_t)bytes)) return -1;
        }
        if (ports[1].revents) {
            int result = pty_input(master);
            if (result <= 0) return result;
        }
    }
}

struct receipt { char boot[37]; pid_t pid; unsigned long long start; unsigned long long mount; };

static int get_receipt(pid_t pid, struct receipt *out) {
    char path[64], proc[1024];
    FILE *boot = fopen("/proc/sys/kernel/random/boot_id", "re");
    if (!boot) return -1;
    int ok = fscanf(boot, "%36s", out->boot);
    fclose(boot);
    if (ok != 1 || strlen(out->boot) != 36) return -1;
    snprintf(path, sizeof path, "/proc/%d/stat", pid);
    FILE *stat_file = fopen(path, "re");
    if (!stat_file) return -1;
    char *line = fgets(proc, sizeof proc, stat_file);
    fclose(stat_file);
    if (!line) return -1;
    char *end = strrchr(proc, ')');
    if (!end || end[1] != ' ') return -1;
    char *save;
    char *token = strtok_r(end + 2, " ", &save);
    for (int field = 3; token && field < 22; ++field) token = strtok_r(NULL, " ", &save);
    if (!token) return -1;
    errno = 0;
    out->start = strtoull(token, &end, 10);
    if (errno || !out->start || *end) return -1;
    struct stat parent_ns, child_ns;
    snprintf(path, sizeof path, "/proc/%d/ns/mnt", pid);
    if (stat(path, &child_ns) || stat("/proc/self/ns/mnt", &parent_ns) ||
        (child_ns.st_ino == parent_ns.st_ino && child_ns.st_dev == parent_ns.st_dev)) return -1;
    out->pid = pid;
    out->mount = (unsigned long long)child_ns.st_ino;
    return 0;
}

static void record(const char *event, const struct receipt *r) {
    fprintf(stderr, "AGCLIO_ROOT_V1 %s %s %d %llu %llu\n", event, r->boot, r->pid, r->start, r->mount);
    fflush(stderr);
}

static int terminal(int image) {
    if (unshare(CLONE_NEWPID))
        return fail("PRIVATE_NAMESPACE_UNAVAILABLE", 1);
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    char name[128];
    if (master < 0 || grantpt(master) || unlockpt(master) || ptsname_r(master, name, sizeof name))
        return fail("PTY_UNAVAILABLE", 1);
    int slave = open(name, O_RDWR | O_NOCTTY | O_CLOEXEC);
    int ready[2], monitor[2];
    if (slave < 0 || pipe2(ready, O_CLOEXEC) ||
        socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, monitor)) return fail("PTY_UNAVAILABLE", 1);
    struct winsize size = {.ws_row = 24, .ws_col = 80};
    if (ioctl(master, TIOCSWINSZ, &size)) return fail("PTY_UNAVAILABLE", 1);
    pid_t pid = fork();
    if (pid < 0) return fail("PTY_UNAVAILABLE", 1);
    if (!pid) {
        close(master);
        close(ready[0]);
        close(monitor[0]);
        guest_shell(image, slave, ready[1], monitor[1]);
    }
    close(monitor[1]);
    close(ready[1]);
    close(slave);
    char error;
    ssize_t state;
    do { state = read(ready[0], &error, 1); } while (state < 0 && errno == EINTR);
    close(ready[0]);
    int status = 0;
    pid_t observed;
    do { observed = waitpid(pid, &status, WNOHANG); } while (observed < 0 && errno == EINTR);
    struct receipt own;
    bool ready_exact = state == 0 && observed == 0 && !get_receipt(pid, &own);
    int ret = 1;
    if (ready_exact) {
        record("READY", &own);
        ret = relay(master) == 0 ? 0 : 1;
    } else {
        fail("GUEST_START_FAILED", 1);
    }
    close(master);
    close(monitor[0]);
    /* Only reap the live child we own. Its PID namespace init and private mount namespace are not reused. */
    if (observed == 0) {
        if (kill(pid, SIGKILL) && errno != ESRCH) ret = 1;
        do { observed = waitpid(pid, &status, 0); } while (observed < 0 && errno == EINTR);
    }
    if (observed != pid) return fail("CLEANUP_UNCONFIRMED", 1);
    if (ready_exact) record("CLEAN", &own);
    return ret;
}

int main(int argc, char **argv) {
    if (argc != 2 || (strcmp(argv[1], "open") && strcmp(argv[1], "install") && strcmp(argv[1], "status")))
        return fail("INVALID_OPERATION", 64);
    if (getuid() != 0 || geteuid() != 0) return fail("ROOT_NOT_GRANTED", 77);
#if defined(__ANDROID__) && defined(__aarch64__)
    umask(077);
    int parent = root_dir_at(AT_FDCWD, ROOT_PARENT);
    if (parent < 0) return fail("PRIVATE_VOLUME_UNAVAILABLE", 1);
    if (mkdirat(parent, ROOT_VOLUME, 0700) && errno != EEXIST) return fail("PRIVATE_VOLUME_UNAVAILABLE", 1);
    int volume = root_dir_at(parent, ROOT_VOLUME);
    close(parent);
    if (volume < 0 || fchdir(volume) || flock(volume, LOCK_EX | LOCK_NB))
        return fail("PRIVATE_VOLUME_UNAVAILABLE_OR_BUSY", 1);
    if (!strcmp(argv[1], "install")) return install(volume);
    int image = root_dir_at(volume, IMAGE);
    if (image < 0) return fail("UBUNTU_NOT_INSTALLED", 78);
    if (!strcmp(argv[1], "status")) return 0;
    signal(SIGPIPE, SIG_IGN);
    return terminal(image);
#else
    (void)install;
    (void)terminal;
    return fail("ANDROID_ARM64_REQUIRED", 1);
#endif
}
