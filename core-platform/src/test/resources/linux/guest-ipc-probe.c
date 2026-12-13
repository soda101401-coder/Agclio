/* Optional standalone Linux guest acceptance fixture. Not run at app startup.
 * Compile and execute only during explicitly authorized device acceptance.
 * Each result describes an actual operation, not mere directory presence.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/futex.h>
#include <linux/memfd.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <signal.h>
#include <time.h>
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
    printf("%s=%s\n", name, ok < 0 ? "fail" : ok ? "available" : "unavailable");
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
    if (mprotect(p, 4096, PROT_READ) < 0 || *(volatile int *)p != 42 ||
        mprotect(p, 4096, PROT_READ | PROT_WRITE) < 0) ok = 0;
    else *(volatile int *)p = 43;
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

/* Reattach by id in the child; inherited mapping alone is insufficient. */
static int sysv_reattach_probe(void) {
    int id = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
    if (id < 0) return 0;
    volatile int *p = shmat(id, NULL, 0);
    if (p == (void *)-1) { shmctl(id, IPC_RMID, NULL); return 0; }
    *p = 17;
    pid_t child = fork();
    if (child == 0) {
        if (shmdt((void *)p) < 0) _exit(1);
        volatile int *q = shmat(id, NULL, 0);
        if (q == (void *)-1 || *q != 17) _exit(2);
        *q = 42;
        _exit(shmdt((void *)q) == 0 ? 0 : 3);
    }
    int ok = child_ok(child) && *p == 42;
    if (shmctl(id, IPC_RMID, NULL) < 0) ok = 0;
    /* Linux permits another attachment after RMID while p is still live. */
    struct shmid_ds info;
    if (shmctl(id, IPC_STAT, &info) < 0) ok = 0;
    void *late = shmat(id, NULL, SHM_RDONLY);
    if (late == (void *)-1) ok = 0;
    /* Detach the lower address first. Adjacent mappings of the same
     * segment are independent, even after IPC_RMID. */
    if (late != (void *)-1 && (uintptr_t)late < (uintptr_t)p) {
        void *higher = (void *)p;
        p = late;
        late = higher;
    }
    if (shmdt((void *)p) < 0) ok = 0;
    if (late != (void *)-1) {
        if (*(volatile int *)late != 42 || shmctl(id, IPC_STAT, &info) < 0) ok = 0;
        if (shmdt(late) < 0) ok = 0;
    }
    errno = 0;
    if (shmctl(id, IPC_STAT, &info) != -1 || (errno != EINVAL && errno != EIDRM)) ok = 0;
    late = shmat(id, NULL, 0);
    if (late != (void *)-1) { shmdt(late); ok = 0; }
    else if (errno != EINVAL && errno != EIDRM) ok = 0;
    /* The segment was created and attached, so a lifecycle failure is real. */
    return ok ? 1 : -1;
}

/* Bounded cross-process futex handshake: a wake without a waiter is not enough. */
static int futex_shared_probe(void) {
#ifdef SYS_futex
    _Atomic int *p = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) return 0;
    atomic_init(p, 0);
    pid_t child = fork();
    if (child == 0) {
        struct timespec timeout = { .tv_sec = 2 };
        while (atomic_load(p) == 0) {
            if (syscall(SYS_futex, p, FUTEX_WAIT, 0, &timeout, NULL, 0) < 0 && errno != EAGAIN)
                _exit(1);
        }
        _exit(atomic_load(p) == 42 ? 0 : 2);
    }
    /* Keep value unchanged while looking for an actual blocked waiter.
       A successful wake is followed by a second state-changing wake. */
    int woke = 0;
    for (int i = 0; child > 0 && i < 100; i++) {
        if (syscall(SYS_futex, p, FUTEX_WAKE, 1, NULL, NULL, 0) == 1) { woke = 1; break; }
        usleep(10000);
    }
    atomic_store(p, 42);
    int wake_ok = syscall(SYS_futex, p, FUTEX_WAKE, 1, NULL, NULL, 0) >= 0;
    int ok = child_ok(child) && woke && wake_ok;
    munmap(p, 4096);
    return ok;
#else
    return 0;
#endif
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

/* Memfd with sealing is not interchangeable with an ashmem descriptor. */
static int memfd_seal_probe(void) {
#if defined(SYS_memfd_create) && defined(F_ADD_SEALS) && defined(F_SEAL_GROW)
    int fd = syscall(SYS_memfd_create, "agclio-seal", MFD_ALLOW_SEALING | MFD_CLOEXEC);
    if (fd < 0) return 0;
    int ok = ftruncate(fd, 4096) == 0 &&
        fcntl(fd, F_ADD_SEALS, F_SEAL_GROW) == 0 &&
        (fcntl(fd, F_GET_SEALS) & F_SEAL_GROW) != 0;
    errno = 0;
    if (ftruncate(fd, 8192) != -1 || errno != EPERM) ok = 0;
    close(fd);
    return ok;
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
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + strlen(addr.sun_path) + 1;
    if (bind(server, (struct sockaddr *)&addr, len) < 0) goto done;
    struct sockaddr_un actual = {0};
    socklen_t actual_len = sizeof(actual);
    if (getsockname(server, (struct sockaddr *)&actual, &actual_len) < 0 ||
        actual_len != len || strcmp(actual.sun_path, addr.sun_path)) goto done;
    if (listen(server, 1) < 0) goto done;
    pid_t child = fork();
    if (child == 0) {
        close(server);
        int client = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (client < 0 || connect(client, (struct sockaddr *)&addr, len) < 0) _exit(1);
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

/* Rootfs expansion may exceed sun_path although the guest path fits. */
static int unix_long_host_probe(const char *directory) {
    char nested[100];
    int len = snprintf(nested, sizeof(nested), "%s/%060d", directory, 0);
    if (len < 0 || len + (int)sizeof("/socket") > (int)sizeof(((struct sockaddr_un *)0)->sun_path) ||
        len >= (int)sizeof(nested) || mkdir(nested, 0700) < 0) return 0;
    int ok = unix_socket_probe(nested);
    if (rmdir(nested) < 0) ok = 0;
    return ok;
}

static int abstract_socket_probe(void) {
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    int n = snprintf(addr.sun_path + 1, sizeof(addr.sun_path) - 1, "agclio-%ld", (long)getpid());
    if (n < 0 || n >= (int)sizeof(addr.sun_path) - 1) return 0;
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + n;
    int server = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    int client = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    int ok = 0;
    if (server >= 0 && client >= 0 && bind(server, (struct sockaddr *)&addr, len) == 0) {
        struct sockaddr_un result = {0};
        socklen_t actual = sizeof(result);
        if (getsockname(server, (struct sockaddr *)&result, &actual) == 0 && actual == len &&
            memcmp(result.sun_path, addr.sun_path, 1 + n) == 0 &&
            sendto(client, "A", 1, 0, (struct sockaddr *)&addr, len) == 1) {
            struct pollfd ready = { .fd = server, .events = POLLIN };
            char c = 0;
            ok = poll(&ready, 1, 2000) > 0 && recv(server, &c, 1, 0) == 1 && c == 'A';
        }
    }
    if (server >= 0) close(server);
    if (client >= 0) close(client);
    return ok;
}

static int named_temp_commit(const char *directory) {
    char temp[256], target[256];
    snprintf(temp, sizeof(temp), "%s/named-XXXXXX", directory);
    snprintf(target, sizeof(target), "%s/committed", directory);
    int fd = mkstemp(temp);
    if (fd < 0) return 0;
    int ok = write(fd, "N", 1) == 1 && fsync(fd) == 0;
    if (close(fd) < 0) ok = 0;
    if (ok) ok = rename(temp, target) == 0;
    if (ok) {
        char c = 0;
        fd = open(target, O_RDONLY);
        ok = fd >= 0 && read(fd, &c, 1) == 1 && c == 'N';
        if (fd >= 0) close(fd);
    }
    unlink(temp);
    unlink(target);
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

static int tmpfile_probe(const char *directory, int empty_path) {
#ifdef O_TMPFILE
    int fd = open(directory, O_TMPFILE | O_RDWR, 0600);
    if (fd < 0) return 0;
    char source[64], target[256];
    snprintf(source, sizeof(source), "/proc/self/fd/%d", fd);
    snprintf(target, sizeof(target), "%s/linked", directory);
    int ok = write(fd, "T", 1) == 1;
    if (ok) {
        int occupied = open(target, O_CREAT | O_EXCL | O_WRONLY, 0600);
        ok = occupied >= 0 && write(occupied, "K", 1) == 1;
        if (occupied >= 0 && close(occupied) < 0) ok = 0;
        if (ok) {
            errno = 0;
            int rc = empty_path ? linkat(fd, "", AT_FDCWD, target, AT_EMPTY_PATH) :
                linkat(AT_FDCWD, source, AT_FDCWD, target, AT_SYMLINK_FOLLOW);
            int link_error = errno;
            int check = open(target, O_RDONLY);
            char value = 0;
            ok = rc < 0 && link_error == EEXIST && check >= 0 &&
                read(check, &value, 1) == 1 && value == 'K';
            if (check >= 0) close(check);
        }
        if (unlink(target) < 0) ok = 0;
    }
    if (ok) ok = (empty_path ? linkat(fd, "", AT_FDCWD, target, AT_EMPTY_PATH) :
        linkat(AT_FDCWD, source, AT_FDCWD, target, AT_SYMLINK_FOLLOW)) == 0;
    if (ok) {
        int linked = open(target, O_RDONLY);
        char value = 0;
        struct stat original, published;
        ok = linked >= 0 && read(linked, &value, 1) == 1 && value == 'T' &&
            fstat(fd, &original) == 0 && fstat(linked, &published) == 0 &&
            original.st_dev == published.st_dev && original.st_ino == published.st_ino &&
            pwrite(fd, "U", 1, 0) == 1 && pread(linked, &value, 1, 0) == 1 && value == 'U';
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
    alarm(45); /* supervisor must reap descendants on timeout */
    char directory[] = "/tmp/agclio-ipc-XXXXXX";
    if (!mkdtemp(directory)) {
        perror("mkdtemp");
        return 1;
    }
    report("posix-shm-cross-process", posix_shm_probe());
    report("sysv-shm-fork", sysv_shm_probe());
    report("sysv-shm-reattach-rmid", sysv_reattach_probe());
    report("memfd-shared-mapping", memfd_probe());
    report("memfd-sealing", memfd_seal_probe());
    report("futex-syscall", futex_probe());
    report("futex-cross-process-wake", futex_shared_probe());
    report("unix-path-socket", unix_socket_probe(directory));
    report("unix-expanded-path-socket", unix_long_host_probe(directory));
    report("unix-abstract-socket", abstract_socket_probe());
    report("inotify-create", inotify_probe(directory));
    report("o-tmpfile-procfd-shared-inode", tmpfile_probe(directory, 0));
    report("o-tmpfile-empty-path-shared-inode", tmpfile_probe(directory, 1));
    report("named-temp-commit", named_temp_commit(directory));
    report("fcntl-record-lock", record_lock_probe(directory));
    if (rmdir(directory) < 0) {
        perror("rmdir");
        return 2;
    }
    /* Missing optional features are reported individually, not hidden by a
       single overall exit code. This does not certify package installation. */
    return 0;
}
