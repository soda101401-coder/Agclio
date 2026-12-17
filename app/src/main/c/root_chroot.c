#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <libgen.h>
#include <limits.h>
#include <sched.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <unistd.h>

#define VERSION_STRING "agclio-root-chroot 1.1"

typedef struct {
    char *src;
    char *dst;
    bool read_only;
    bool non_recursive;
    bool optional;
} BindSpec;

static int mkdir_p(const char *path, mode_t mode) {
    char buf[PATH_MAX];
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(buf)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    memcpy(buf, path, len + 1);
    for (char *p = buf + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            if (mkdir(buf, mode) != 0 && errno != EEXIST) {
                struct stat st;
                if (stat(buf, &st) != 0 || !S_ISDIR(st.st_mode)) return -1;
            }
            *p = '/';
        }
    }
    if (mkdir(buf, mode) != 0 && errno != EEXIST) {
        struct stat st;
        if (stat(buf, &st) != 0 || !S_ISDIR(st.st_mode)) return -1;
    }
    return 0;
}

static int join_root_path(char *out, size_t out_size, const char *root, const char *guest) {
    while (*guest == '/') guest++;
    int n = (*guest == '\0')
        ? snprintf(out, out_size, "%s", root)
        : snprintf(out, out_size, "%s/%s", root, guest);
    if (n < 0 || (size_t)n >= out_size) {
        errno = ENAMETOOLONG;
        return -1;
    }
    return 0;
}

static int parse_bind(const char *spec, bool optional, BindSpec *out) {
    size_t len = strlen(spec);
    bool ro = false;
    bool norec = false;

    for (;;) {
        if (len > 3 && memcmp(spec + len - 3, ":ro", 3) == 0) {
            ro = true;
            len -= 3;
        } else if (len > 6 && memcmp(spec + len - 6, ":norec", 6) == 0) {
            norec = true;
            len -= 6;
        } else {
            break;
        }
    }

    const char *colon = memchr(spec, ':', len);
    if (!colon || colon == spec || (size_t)(colon - spec + 1) >= len) {
        return -1;
    }
    size_t src_len = (size_t)(colon - spec);
    size_t dst_len = len - src_len - 1;
    char *src = malloc(src_len + 1);
    char *dst = malloc(dst_len + 1);
    if (!src || !dst) {
        free(src);
        free(dst);
        return -1;
    }
    memcpy(src, spec, src_len);
    src[src_len] = '\0';
    memcpy(dst, colon + 1, dst_len);
    dst[dst_len] = '\0';
    out->src = src;
    out->dst = dst;
    out->read_only = ro;
    out->non_recursive = norec;
    out->optional = optional;
    return 0;
}

static bool enter_global_mount_ns(void) {
    int fd = open("/proc/1/ns/mnt", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    bool ok = (setns(fd, CLONE_NEWNS) == 0);
    close(fd);
    return ok;
}

static int apply_bind(const char *root, const BindSpec *spec) {
    struct stat src_st;
    if (stat(spec->src, &src_st) != 0) {
        if (spec->optional) {
            return 0;
        }
        fprintf(stderr, "agclio-root-chroot: bind source missing %s: %s\n",
                spec->src, strerror(errno));
        return -1;
    }
    char target[PATH_MAX];
    if (join_root_path(target, sizeof(target), root, spec->dst) != 0) {
        if (spec->optional) return 0;
        fprintf(stderr, "agclio-root-chroot: bind target too long: %s\n", spec->dst);
        return -1;
    }
    if (S_ISDIR(src_st.st_mode)) {
        if (mkdir_p(target, 0755) != 0) {
            if (spec->optional) return 0;
            fprintf(stderr, "agclio-root-chroot: mkdir %s failed: %s\n",
                    target, strerror(errno));
            return -1;
        }
    } else {
        char parent_buf[PATH_MAX];
        snprintf(parent_buf, sizeof(parent_buf), "%s", target);
        char *parent = dirname(parent_buf);
        if (mkdir_p(parent, 0755) != 0) {
            if (spec->optional) return 0;
            fprintf(stderr, "agclio-root-chroot: mkdir parent %s failed: %s\n",
                    parent, strerror(errno));
            return -1;
        }
        int fd = open(target, O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
        if (fd >= 0) close(fd);
    }

    unsigned long flags = (S_ISDIR(src_st.st_mode) && !spec->non_recursive)
        ? (MS_BIND | MS_REC)
        : MS_BIND;
    if (mount(spec->src, target, NULL, flags, NULL) != 0) {
        if (flags == (MS_BIND | MS_REC) && mount(spec->src, target, NULL, MS_BIND, NULL) == 0) {
            /* Non-recursive fallback succeeded. */
        } else {
            if (spec->optional) return 0;
            fprintf(stderr, "agclio-root-chroot: bind %s -> %s failed: %s\n",
                    spec->src, target, strerror(errno));
            return -1;
        }
    }

    if (spec->read_only) {
        if (mount(NULL, target, NULL, MS_REMOUNT | MS_BIND | MS_RDONLY, NULL) != 0) {
            (void)mount(NULL, target, NULL,
                        MS_REMOUNT | MS_BIND | MS_RDONLY | MS_NOSUID | MS_NODEV, NULL);
        }
    }
    return 0;
}

static int mount_system_fs(const char *root) {
    char path[PATH_MAX];

    if (join_root_path(path, sizeof(path), root, "/proc") == 0) {
        (void)mkdir_p(path, 0555);
        if (mount("proc", path, "proc", 0, NULL) != 0) {
            if (mount("/proc", path, NULL, MS_BIND | MS_REC, NULL) != 0) {
                fprintf(stderr, "agclio-root-chroot: mount /proc failed: %s\n", strerror(errno));
                return -1;
            }
        }
    }

    if (join_root_path(path, sizeof(path), root, "/sys") == 0) {
        (void)mkdir_p(path, 0555);
        if (mount("sysfs", path, "sysfs", MS_NOSUID | MS_NOEXEC | MS_NODEV, NULL) != 0) {
            (void)mount("/sys", path, NULL, MS_BIND | MS_REC, NULL);
        }
    }

    if (join_root_path(path, sizeof(path), root, "/dev") == 0) {
        (void)mkdir_p(path, 0755);
        if (mount("/dev", path, NULL, MS_BIND | MS_REC, NULL) != 0) {
            fprintf(stderr, "agclio-root-chroot: bind /dev failed: %s\n", strerror(errno));
            return -1;
        }
    }

    if (join_root_path(path, sizeof(path), root, "/dev/shm") == 0) {
        if (mkdir_p(path, 01777) == 0) {
            (void)mount("tmpfs", path, "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");
        }
    }

    if (join_root_path(path, sizeof(path), root, "/tmp") == 0) {
        if (mkdir_p(path, 01777) == 0) {
            (void)chmod(path, 01777);
        }
    }

    return 0;
}

static const char *find_env_value(char *const envp[], const char *key) {
    size_t key_len = strlen(key);
    for (size_t i = 0; envp[i] != NULL; i++) {
        if (strncmp(envp[i], key, key_len) == 0 && envp[i][key_len] == '=') {
            return envp[i] + key_len + 1;
        }
    }
    return NULL;
}

static void exec_guest(char *const argv[], char *const envp[]) {
    if (strchr(argv[0], '/') != NULL) {
        execve(argv[0], argv, envp);
        fprintf(stderr, "agclio-root-chroot: execve %s failed: %s\n", argv[0], strerror(errno));
        _exit(errno == ENOENT ? 127 : 126);
    }

    const char *path_env = find_env_value(envp, "PATH");
    if (!path_env || !*path_env) {
        path_env = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    }

    int last_errno = ENOENT;
    const char *p = path_env;
    while (*p) {
        const char *colon = strchr(p, ':');
        size_t dir_len = colon ? (size_t)(colon - p) : strlen(p);
        char candidate[PATH_MAX];
        int n = (dir_len == 0)
            ? snprintf(candidate, sizeof(candidate), "./%s", argv[0])
            : snprintf(candidate, sizeof(candidate), "%.*s/%s", (int)dir_len, p, argv[0]);
        if (n > 0 && (size_t)n < sizeof(candidate)) {
            execve(candidate, argv, envp);
            if (errno != ENOENT && errno != ENOTDIR) {
                last_errno = errno;
            }
        }
        if (!colon) break;
        p = colon + 1;
    }
    fprintf(stderr, "agclio-root-chroot: command not found: %s (%s)\n",
            argv[0], strerror(last_errno));
    _exit(last_errno == ENOENT ? 127 : 126);
}

static int run_probe(void) {
    if (geteuid() != 0) {
        fprintf(stderr, "agclio-root-chroot: root privileges required (euid=%u)\n",
                (unsigned)geteuid());
        return 126;
    }
    bool global_ns = enter_global_mount_ns();
    if (unshare(CLONE_NEWNS) != 0) {
        fprintf(stderr, "agclio-root-chroot: unshare(CLONE_NEWNS) failed: %s\n", strerror(errno));
        return 126;
    }
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) != 0) {
        fprintf(stderr, "agclio-root-chroot: mount private root failed: %s\n", strerror(errno));
        return 126;
    }
    printf("%s (uid=0, mount-ns=ok, global-ns=%s)\n",
           VERSION_STRING, global_ns ? "ok" : "fallback");
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-V") == 0 || strcmp(argv[1], "--version") == 0)) {
        printf("%s\n", VERSION_STRING);
        return 0;
    }
    if (argc >= 2 && strcmp(argv[1], "--probe") == 0) {
        return run_probe();
    }

    const char *root = NULL;
    const char *work_dir = "/root";
    BindSpec *binds = NULL;
    size_t bind_count = 0, bind_cap = 0;
    char **envs = NULL;
    size_t env_count = 0, env_cap = 0;
    int cmd_index = -1;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--") == 0) {
            cmd_index = i + 1;
            break;
        } else if (strcmp(argv[i], "--root") == 0 && i + 1 < argc) {
            root = argv[++i];
        } else if (strcmp(argv[i], "--work-dir") == 0 && i + 1 < argc) {
            work_dir = argv[++i];
        } else if ((strcmp(argv[i], "--bind") == 0 || strcmp(argv[i], "--bind-optional") == 0) && i + 1 < argc) {
            bool is_optional = (strcmp(argv[i], "--bind-optional") == 0);
            if (bind_count == bind_cap) {
                size_t next_cap = bind_cap ? bind_cap * 2 : 16;
                BindSpec *grown = realloc(binds, next_cap * sizeof(BindSpec));
                if (!grown) return 126;
                binds = grown;
                bind_cap = next_cap;
            }
            if (parse_bind(argv[++i], is_optional, &binds[bind_count]) != 0) {
                fprintf(stderr, "agclio-root-chroot: invalid bind spec: %s\n", argv[i]);
                return 2;
            }
            bind_count++;
        } else if (strcmp(argv[i], "--env") == 0 && i + 1 < argc) {
            if (env_count + 1 >= env_cap) {
                size_t next_cap = env_cap ? env_cap * 2 : 32;
                char **grown = realloc(envs, next_cap * sizeof(char *));
                if (!grown) return 126;
                envs = grown;
                env_cap = next_cap;
            }
            envs[env_count++] = argv[++i];
        } else {
            fprintf(stderr, "agclio-root-chroot: unknown argument: %s\n", argv[i]);
            return 2;
        }
    }

    if (!root || !*root || cmd_index < 0 || cmd_index >= argc) {
        fprintf(stderr, "usage: agclio-root-chroot --root <dir> [--work-dir <dir>] [--bind|--bind-optional <src>:<dst>[:ro][:norec]] [--env <K=V>] -- <cmd...>\n");
        return 2;
    }

    if (geteuid() != 0) {
        fprintf(stderr, "agclio-root-chroot: root privileges required (euid=%u)\n",
                (unsigned)geteuid());
        return 126;
    }

    /* Enter PID 1's global mount namespace first (equivalent to su --mount-master)
     * so Android host paths (/data/adb, /storage/emulated/0, /system, etc.) reflect
     * the real system-wide mount table, then unshare into a private mount tree so
     * chroot bind mounts are auto-reclaimed by the kernel on process exit. */
    (void)enter_global_mount_ns();

    if (unshare(CLONE_NEWNS) != 0) {
        fprintf(stderr, "agclio-root-chroot: unshare(CLONE_NEWNS) failed: %s\n", strerror(errno));
        return 126;
    }
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) != 0) {
        fprintf(stderr, "agclio-root-chroot: mount private root failed: %s\n", strerror(errno));
        return 126;
    }

    if (mount_system_fs(root) != 0) {
        return 126;
    }

    for (size_t i = 0; i < bind_count; i++) {
        if (apply_bind(root, &binds[i]) != 0) {
            return 126;
        }
    }

    if (chdir(root) != 0 || chroot(".") != 0) {
        fprintf(stderr, "agclio-root-chroot: chroot %s failed: %s\n", root, strerror(errno));
        return 126;
    }

    if (chdir(work_dir) != 0 && chdir("/") != 0) {
        fprintf(stderr, "agclio-root-chroot: chdir %s failed: %s\n", work_dir, strerror(errno));
        return 126;
    }

    umask(022);

    if (env_count + 1 >= env_cap) {
        char **grown = realloc(envs, (env_count + 2) * sizeof(char *));
        if (!grown) return 126;
        envs = grown;
    }
    envs[env_count] = NULL;

    exec_guest(&argv[cmd_index], envs);
    return 126;
}
