/* Manual diagnostic fixture. Run only in a disposable guest with a mounted
 * procfs. Reports observations independently; no startup hooks or installs. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

static int read_target(const char *path, char *value, size_t size) {
    ssize_t n = readlink(path, value, size - 1);
    if (n < 0) {
        printf("%s readlink unavailable errno=%d\n", path, errno);
        return -1;
    }
    if ((size_t)n >= size - 1) {
        printf("%s readlink truncated\n", path);
        return -1;
    }
    value[n] = 0;
    return 0;
}
static int check_link(const char *path, const char *expected) {
    char got[4096];
    if (read_target(path, got, sizeof(got)) < 0) return 1;
    int match = strcmp(got, expected) == 0;
    printf("%s %s got=%s expected=%s\n", path, match ? "pass" : "mismatch", got, expected);
    return !match;
}
static int probe_thread(void) {
    char self[64], thread[128];
    long tid = syscall(SYS_gettid);
    if (tid < 0) return 1;
    snprintf(self, sizeof(self), "%ld", (long)getpid());
    snprintf(thread, sizeof(thread), "%ld/task/%ld", (long)getpid(), tid);
    printf("process=%ld thread=%ld\n", (long)getpid(), tid);
    int issues = check_link("/proc/self", self);
    issues += check_link("/proc/thread-self", thread);
    struct stat a, b;
    if (stat("/proc/self/status", &a) != 0) {
        printf("self status unavailable errno=%d\n", errno);
        issues++;
    } else {
        char explicit_path[128];
        snprintf(explicit_path, sizeof(explicit_path), "/proc/%ld/status", (long)getpid());
        if (stat(explicit_path, &b) != 0) {
            printf("explicit process status unavailable errno=%d\n", errno);
            issues++;
        } else {
            int match = a.st_dev == b.st_dev && a.st_ino == b.st_ino;
            printf("self status inode %s\n", match ? "pass" : "mismatch");
            issues += !match;
        }
    }
    char target[256];
    if (read_target("/proc/self/ns/pid", target, sizeof(target)) == 0)
        printf("pid namespace link=%s\n", target);
    else issues++;
    if (stat("/proc/self/ns/pid", &a) != 0) {
        printf("pid namespace stat unavailable errno=%d\n", errno);
        issues++;
    } else {
        printf("pid namespace stat inode=%ju\n", (uintmax_t)a.st_ino);
        int fd = open("/proc/self/ns/pid", O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            printf("pid namespace open unavailable errno=%d\n", errno);
            issues++;
        } else {
            int match = fstat(fd, &b) == 0 && a.st_dev == b.st_dev && a.st_ino == b.st_ino;
            printf("pid namespace open/fstat %s\n", match ? "pass" : "mismatch");
            issues += !match;
            close(fd);
        }
    }
    return issues;
}
static void *worker(void *arg) {
    *(int *)arg = probe_thread();
    return NULL;
}
int main(int argc, char **argv) {
    alarm(30);
    int issues = probe_thread(), worker_issues = 0;
    pthread_t t;
    int e = pthread_create(&t, NULL, worker, &worker_issues);
    if (e != 0) { printf("pthread_create unavailable error=%d\n", e); return 1; }
    e = pthread_join(t, NULL);
    if (e != 0) { printf("pthread_join failed error=%d\n", e); return 1; }
    issues += worker_issues;
    issues += check_link("/proc/self/root", "/");
    char target[4096];
    if (read_target("/proc/self/exe", target, sizeof(target)) == 0)
        printf("exe link=%s\n", target);
    else issues++;
    /* Pass a known absolute guest path to the running fixture, not argv[0]
     * from a PATH search. Compare inode, not just the displayed link. */
    if (argc == 2 && argv[1][0] == '/') {
        struct stat actual, expected;
        if (stat("/proc/self/exe", &actual) != 0 || stat(argv[1], &expected) != 0) {
            printf("exe inode comparison unavailable errno=%d\n", errno);
            issues++;
        } else {
            int match = actual.st_dev == expected.st_dev && actual.st_ino == expected.st_ino;
            printf("exe inode %s\n", match ? "pass" : "mismatch");
            issues += !match;
        }
    } else puts("exe inode comparison not run: supply absolute guest executable path");
    printf("observed mismatches/unavailable=%d\n", issues);
    return issues ? 1 : 0;
}
