/* Optional standalone Linux guest acceptance fixture. Not run at app startup.
 * Compile and execute only during explicitly authorized device acceptance.
 * Each result describes an actual operation, not mere directory presence.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/futex.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/shm.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

static void report(const char *name, int ok) {
    printf("%s=%s\n", name, ok ? "available" : "unavailable");
    fflush(stdout);
}

static int child_ok(pid_t pid) {
    int status;
    if (pid <= 0) return 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return 0;
    }
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

/* Each child changes the mapping and exits. The parent must observe it. */
static int shared_mapping(volatile int *p) {
    *p = 17;
    pid_t child = fork();
    if (child == 0) {
        if (*p != 17) _exit(1);
        *p = 42;
        _exit(0);
    }
    return child_ok(child) && *p == 42;
}

static int fd_mapping(int fd) {
    if (fd < 0) return 0;
    if (ftruncate(fd, 4096) < 0) return 0;
    void *p = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) return 0;
    int ok = shared_mapping(p);
    munmap(p, 4096);
    return ok;
}

static int posix_shm_probe(void) {
    char name[64];
    snprintf(name, sizeof(name), "/agclio-probe-%ld", (long)getpid());
    int fd = shm_open(name, O_CREAT | O_EXCL | O_RDWR, 0600);
    if (fd < 0) return 0;
    /* Open the same object by name in a separate process, not just inherit
       the original fd or mapping. Unlink after re-open has been verified. */
    if (ftruncate(fd, 4096) < 0) {
        close(fd);
        shm_unlink(name);
        return 0;
    }
    void *mapping = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (mapping == MAP_FAILED) {
        close(fd);
        shm_unlink(name);
        return 0;
    }
    volatile int *parent = mapping;
    *parent = 17;
    pid_t child = fork();
    if (child == 0) {
        close(fd);
        munmap(mapping, 4096);
        int reopened = shm_open(name, O_RDWR, 0);
        if (reopened < 0) _exit(1);
        void *p = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, reopened, 0);
        close(reopened);
        if (p == MAP_FAILED) _exit(2);
        volatile int *v = p;
        if (*v != 17) _exit(3);
        *v = 42;
        munmap(p, 4096);
        _exit(0);
    }
    int ok = child_ok(child) && *parent == 42;
    munmap(mapping, 4096);
    close(fd);
    if (shm_unlink(name) < 0) ok = 0;
    return ok;
}

static int sysv_shm_probe(void) {
    int id = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
    if (id < 0) return 0;
    void *p = shmat(id, NULL, 0);
    if (p == (void *)-1) {
        shmctl(id, IPC_RMID, NULL);
        return 0;
    }
    /* Mark for deletion before forking, so normal detach releases it. */
    if (shmctl(id, IPC_RMID, NULL) < 0) {
        shmdt(p);
        return 0;
    }
    int ok = shared_mapping(p);
    if (shmdt(p) < 0) ok = 0;
    return ok;
}

static int memfd_probe(void) {
#ifdef SYS_memfd_create
    int fd = (int)syscall(SYS_memfd_create, "agclio-probe", 0);
    if (fd < 0) return 0;
    int ok = fd_mapping(fd);
    close(fd);
    return ok;
#else
    return 0;
#endif
}

/* A mismatched wait must return EAGAIN; wake on a valid address must work.
 * This is a syscall probe, not a cross-session synchronization test. */
static int futex_probe(void) {
#ifdef SYS_futex
    int value = 7;
    errno = 0;
    int mismatch = syscall(SYS_futex, &value, FUTEX_WAIT_PRIVATE, 8, NULL, NULL, 0) == -1
        && errno == EAGAIN;
    return mismatch && syscall(SYS_futex, &value, FUTEX_WAKE_PRIVATE, 1, NULL, NULL, 0) >= 0;
#else
    return 0;
#endif
}

static int unix_socket_probe(const char *directory) {
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    if (snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/socket", directory)
        >= (int)sizeof(addr.sun_path)) return 0;
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0) return 0;
    int ok = 0;
    if (bind(server, (struct sockaddr *)&addr, sizeof(addr)) < 0) goto done;
    if (listen(server, 1) < 0) goto done;
    pid_t child = fork();
    if (child == 0) {
        close(server);
        int client = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (client < 0 || connect(client, (struct sockaddr *)&addr, sizeof(addr)) < 0) _exit(1);
        int wrote = write(client, "X", 1) == 1;
        close(client);
        _exit(wrote ? 0 : 2);
    }
    if (child > 0) {
        struct pollfd ready = { .fd = server, .events = POLLIN };
        if (poll(&ready, 1, 2000) > 0 && (ready.revents & POLLIN)) {
            int peer = accept(server, NULL, NULL);
            if (peer >= 0) {
                char value = 0;
                struct pollfd input = { .fd = peer, .events = POLLIN };
                ok = poll(&input, 1, 2000) > 0 && read(peer, &value, 1) == 1 && value == 'X';
                close(peer);
            }
        }
        if (!child_ok(child)) ok = 0;
    }
done:
    close(server);
    unlink(addr.sun_path);
    return ok;
}

static int inotify_probe(const char *directory) {
    int fd = inotify_init1(IN_CLOEXEC | IN_NONBLOCK);
    if (fd < 0) return 0;
    int ok = 0;
    char path[256];
    snprintf(path, sizeof(path), "%s/event", directory);
    if (inotify_add_watch(fd, directory, IN_CREATE) < 0) goto done;
    int created = open(path, O_CREAT | O_EXCL | O_WRONLY, 0600);
    if (created < 0) goto done;
    close(created);
    struct pollfd ready = { .fd = fd, .events = POLLIN };
    if (poll(&ready, 1, 2000) > 0) {
        union {
            struct inotify_event event;
            char bytes[4096];
        } buffer;
        ssize_t n = read(fd, buffer.bytes, sizeof(buffer.bytes));
        size_t i = 0;
        while (n > 0 && i + sizeof(struct inotify_event) <= (size_t)n) {
            struct inotify_event *event = (void *)(buffer.bytes + i);
            size_t length = sizeof(*event) + event->len;
            if (length > (size_t)n - i) break;
            if ((event->mask & IN_CREATE) && event->len &&
                !strcmp(event->name, "event")) ok = 1;
            i += length;
        }
    }
done:
    close(fd);
    unlink(path);
    return ok;
}

static int tmpfile_probe(const char *directory) {
#ifdef O_TMPFILE
    int fd = open(directory, O_TMPFILE | O_RDWR, 0600);
    if (fd < 0) return 0;
    char source[64], target[256];
    snprintf(source, sizeof(source), "/proc/self/fd/%d", fd);
    snprintf(target, sizeof(target), "%s/linked", directory);
    int ok = write(fd, "T", 1) == 1 &&
        linkat(AT_FDCWD, source, AT_FDCWD, target, AT_SYMLINK_FOLLOW) == 0;
    if (ok) {
        int linked = open(target, O_RDONLY);
        char value = 0;
        ok = linked >= 0 && read(linked, &value, 1) == 1 && value == 'T';
        if (linked >= 0) close(linked);
    }
    close(fd);
    unlink(target);
    return ok;
#else
    return 0;
#endif
}

/* fcntl record locks are not equivalent to flock. Check them separately. */
static int record_lock_probe(const char *directory) {
    char path[256];
    snprintf(path, sizeof(path), "%s/lock", directory);
    int fd = open(path, O_CREAT | O_EXCL | O_RDWR, 0600);
    if (fd < 0) return 0;
    struct flock lock = { .l_type = F_WRLCK, .l_whence = SEEK_SET };
    int ok = 0;
    if (fcntl(fd, F_SETLK, &lock) == 0) {
        pid_t child = fork();
        if (child == 0) {
            int other = open(path, O_RDWR);
            if (other < 0) _exit(1);
            errno = 0;
            int denied = fcntl(other, F_SETLK, &lock) < 0 &&
                (errno == EACCES || errno == EAGAIN);
            close(other);
            _exit(denied ? 0 : 2);
        }
        ok = child_ok(child);
    }
    close(fd);
    unlink(path);
    return ok;
}

int main(void) {
    char directory[] = "/tmp/agclio-ipc-XXXXXX";
    if (!mkdtemp(directory)) {
        perror("mkdtemp");
        return 1;
    }
    report("posix-shm-cross-process", posix_shm_probe());
    report("sysv-shm-fork", sysv_shm_probe());
    report("memfd-shared-mapping", memfd_probe());
    report("futex-syscall", futex_probe());
    report("unix-path-socket", unix_socket_probe(directory));
    report("inotify-create", inotify_probe(directory));
    report("o-tmpfile-linkat", tmpfile_probe(directory));
    report("fcntl-record-lock", record_lock_probe(directory));
    if (rmdir(directory) < 0) {
        perror("rmdir");
        return 2;
    }
    /* Missing optional features are reported individually, not hidden by a
       single overall exit code. This does not certify package installation. */
    return 0;
}
