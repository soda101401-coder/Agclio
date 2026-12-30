/* Manual guest regression, never consulted by production startup. Compile with
 * cc -O2 guest-auxv-probe.c -o /tmp/agclio-auxv; execute absolute path or alias.
 * Also works directly on native Linux >= 6.4 to verify the syscall contract.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/prctl.h>
#include <unistd.h>

#ifndef PR_GET_AUXV
#define PR_GET_AUXV 0x41555856
#endif

extern char **environ;

static int check(int condition, const char *name) {
    printf("auxv.%s=%s\n", name, condition ? "pass" : "fail");
    return condition;
}

static unsigned long tag(const unsigned long *v, size_t bytes, unsigned long key) {
    size_t count = bytes / sizeof(*v);
    for (size_t i = 0; i + 1 < count && v[i]; i += 2)
        if (v[i] == key) return v[i + 1];
    return 0;
}

static size_t read_proc(unsigned long *buf, size_t capacity) {
    int fd = open("/proc/self/auxv", O_RDONLY);
    if (fd < 0) return 0;
    size_t offset = 0;
    while (offset < capacity) {
        ssize_t n = read(fd, (char *)buf + offset, capacity - offset);
        if (n <= 0) break;
        offset += (size_t)n;
    }
    close(fd);
    return offset;
}

static int verify(const char *expected) {
    unsigned long raw[256], proc[256];
    unsigned char prefix[18];
    uid_t uid = getuid(), euid = geteuid();
    int nnp = prctl(PR_GET_NO_NEW_PRIVS, 0UL, 0UL, 0UL, 0UL);
    int ok = 1;
    memset(raw, 0xA5, sizeof(raw));
    int total = prctl(PR_GET_AUXV, (unsigned long)raw, sizeof(raw), 0UL, 0UL);
    if (!check(total > 0 && (size_t)total <= sizeof(raw), "size")) {
        perror("PR_GET_AUXV");
        return 0;
    }
    memset(prefix, 0xA5, sizeof(prefix));
    int short_result = prctl(PR_GET_AUXV, (unsigned long)prefix, 17UL, 0UL, 0UL);
    ok &= check(short_result == total && !memcmp(prefix, raw, 17) && prefix[17] == 0xA5, "short");
    ok &= check(prctl(PR_GET_AUXV, 0UL, 0UL, 0UL, 0UL) == total, "zero");
    errno = 0;
    int bad = prctl(PR_GET_AUXV, 1UL, 17UL, 0UL, 0UL);
    ok &= check(bad == -1 && errno == EFAULT, "bad_pointer");
    errno = 0;
    int flags = prctl(PR_GET_AUXV, (unsigned long)prefix, 17UL, 1UL, 0UL);
    ok &= check(flags == -1 && errno == EINVAL, "flags");
    errno = 0;
    flags = prctl(PR_GET_AUXV, (unsigned long)prefix, 17UL, 0UL, 1UL);
    ok &= check(flags == -1 && errno == EINVAL, "reserved");

    unsigned long from_libc = getauxval(AT_EXECFN);
    unsigned long from_prctl = tag(raw, (size_t)total, AT_EXECFN);
    size_t proc_size = read_proc(proc, sizeof(proc));
    unsigned long from_proc = tag(proc, proc_size, AT_EXECFN);
    int same = from_libc && from_libc == from_prctl && from_libc == from_proc;
    ok &= check(same, "execfn_sources");
    if (from_libc)
        ok &= check(!strcmp((const char *)from_libc, expected), "execfn_path");
    else
        ok = 0;
    ok &= check(getauxval(AT_PAGESZ) == tag(raw, (size_t)total, AT_PAGESZ) &&
                getauxval(AT_ENTRY) == tag(raw, (size_t)total, AT_ENTRY), "image_values");
    ok &= check(uid == getuid() && euid == geteuid() &&
                nnp == prctl(PR_GET_NO_NEW_PRIVS, 0UL, 0UL, 0UL, 0UL), "permissions_unchanged");
    return ok;
}

int main(int argc, char **argv) {
    if (argc == 3 && !strcmp(argv[1], "--child")) {
        int spoofed = !strcmp(argv[0], "agclio-spoofed-argv0");
        return (check(spoofed, "argv0_preserved") && verify(argv[2])) ? 0 : 1;
    }
    if (argc != 1 || argv[0][0] != '/') {
        fprintf(stderr, "Run with an absolute executable path\n");
        return 2;
    }
    if (!verify(argv[0])) return 1;
    char *child[] = {"agclio-spoofed-argv0", "--child", argv[0], NULL};
    fflush(stdout);
    execve(argv[0], child, environ);
    perror("execve");
    return 1;
}
