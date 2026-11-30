/* Explicit device acceptance only. No app-startup hook. */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
#include <linux/sched.h>

#define CHECK(x) do { if (!(x)) { fprintf(stderr, "line %d: %s errno=%d\n", __LINE__, #x, errno); return 1; } } while (0)
static int wait_code(pid_t pid, int expected) {
    int status;
    if (pid <= 0) return 0;
    while (waitpid(pid, &status, 0) < 0) if (errno != EINTR) return 0;
    return WIFEXITED(status) && WEXITSTATUS(status) == expected;
}
static void *worker(void *arg) {
    pid_t pid = fork();
    if (pid == 0) _exit(19);
    return wait_code(pid, 19) ? arg : NULL;
}
static int clone_child(void *arg) {
    *(volatile int *)arg = 42;
    return 17;
}
static void *thread_exec(void *arg) {
    char *path = arg;
    execl(path, path, "exit31", (char *)NULL);
    _exit(90);
}
int main(int argc, char **argv) {
    alarm(30);
    if (argc == 2 && !strcmp(argv[1], "exit31")) return 31;
    if (argc == 2 && !strcmp(argv[1], "thread-exec")) {
        pthread_t t;
        CHECK(pthread_create(&t, NULL, thread_exec, argv[0]) == 0);
        pthread_join(t, NULL);
        return 91;
    }
    if (argc == 2 && !strcmp(argv[1], "signal")) {
        raise(SIGTERM);
        return 92;
    }
    if (argc == 2 && !strcmp(argv[1], "helper-exit")) {
        pid_t pid = fork();
        if (pid == 0) { usleep(100000); _exit(0); }
        CHECK(pid > 0);
        return 23; /* observe outer tracer status, not child's status */
    }
    pthread_t workers[12];
    for (size_t i = 0; i < 12; i++)
        CHECK(pthread_create(&workers[i], NULL, worker, &workers[i]) == 0);
    for (size_t i = 0; i < 12; i++) {
        void *value = NULL;
        CHECK(pthread_join(workers[i], &value) == 0 && value == &workers[i]);
    }
    pid_t pid = vfork();
    if (pid == 0) _exit(13);
    CHECK(wait_code(pid, 13));
    void *stack = malloc(1024 * 1024);
    CHECK(stack != NULL);
    volatile int shared = 0;
    pid = clone(clone_child, (char *)stack + 1024 * 1024, CLONE_VM | SIGCHLD, (void *)&shared);
    CHECK(wait_code(pid, 17) && shared == 42);
    free(stack);
#ifdef SYS_clone3
    struct clone_args args = { .exit_signal = SIGCHLD };
    pid = syscall(SYS_clone3, &args, sizeof(args));
    if (pid == 0) _exit(21);
    if (pid < 0) {
        CHECK(errno == ENOSYS);
        pid = fork(); /* explicit old-kernel fallback */
        if (pid == 0) _exit(21);
    }
    CHECK(wait_code(pid, 21));
#else
    puts("clone3 syscall number unavailable; acceptance incomplete");
#endif
    puts("thread/fork/vfork/clone fixture passed");
    return 0;
}
