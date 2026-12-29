#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define TERMUX_UNUSED(x) x __attribute__((__unused__))
#ifdef __APPLE__
# define LACKS_PTSNAME_R
#endif

static int throw_runtime_exception(JNIEnv* env, char const* message)
{
    // JNI may already have raised an exception (for example, OOM).
    if (!(*env)->ExceptionCheck(env)) {
        jclass exClass = (*env)->FindClass(env, "java/lang/RuntimeException");
        if (exClass != NULL) {
            (*env)->ThrowNew(env, exClass, message);
            (*env)->DeleteLocalRef(env, exClass);
        }
    }
    return -1;
}

static int create_subprocess(JNIEnv* env,
        char const* cmd,
        char const* cwd,
        char* const argv[],
        char** envp,
        int* pProcessId,
        jint rows,
        jint columns,
        jint cell_width,
        jint cell_height)
{
    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) return throw_runtime_exception(env, "Cannot open /dev/ptmx");

#ifdef LACKS_PTSNAME_R
    char* devname;
#else
    char devname[64];
#endif
    if (grantpt(ptm) || unlockpt(ptm) ||
#ifdef LACKS_PTSNAME_R
            (devname = ptsname(ptm)) == NULL
#else
            ptsname_r(ptm, devname, sizeof(devname))
#endif
       ) {
        close(ptm);
        return throw_runtime_exception(env, "Cannot grantpt()/unlockpt()/ptsname_r() on /dev/ptmx");
    }

    // Enable UTF-8 mode and disable flow control to prevent Ctrl+S from locking up the display.
    struct termios tios;
    if (tcgetattr(ptm, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tios.c_iflag &= ~(IXON | IXOFF);
        tcsetattr(ptm, TCSANOW, &tios);
    }

    /** Set initial winsize. */
    struct winsize sz = { .ws_row = (unsigned short) rows, .ws_col = (unsigned short) columns, .ws_xpixel = (unsigned short) (columns * cell_width), .ws_ypixel = (unsigned short) (rows * cell_height)};
    ioctl(ptm, TIOCSWINSZ, &sz);

    pid_t pid = fork();
    if (pid < 0) {
        close(ptm);
        return throw_runtime_exception(env, "Fork failed");
    } else if (pid > 0) {
        *pProcessId = (int) pid;
        return ptm;
    } else {
        // Clear signals which the Android java process may have blocked:
        sigset_t signals_to_unblock;
        sigfillset(&signals_to_unblock);
        sigprocmask(SIG_UNBLOCK, &signals_to_unblock, 0);

        close(ptm);
        setsid();

        int pts = open(devname, O_RDWR);
        if (pts < 0) exit(-1);

        dup2(pts, 0);
        dup2(pts, 1);
        dup2(pts, 2);

        DIR* self_dir = opendir("/proc/self/fd");
        if (self_dir != NULL) {
            int self_dir_fd = dirfd(self_dir);
            struct dirent* entry;
            while ((entry = readdir(self_dir)) != NULL) {
                int fd = atoi(entry->d_name);
                if (fd > 2 && fd != self_dir_fd) close(fd);
            }
            closedir(self_dir);
        }

        clearenv();
        if (envp) for (; *envp; ++envp) putenv(*envp);

        if (chdir(cwd) != 0) {
            char* error_message;
            // No need to free asprintf()-allocated memory since doing execvp() or exit() below.
            if (asprintf(&error_message, "chdir(\"%s\")", cwd) == -1) error_message = "chdir()";
            perror(error_message);
            fflush(stderr);
        }
        execvp(cmd, argv);
        // Show terminal output about failing exec() call:
        char* error_message;
        if (asprintf(&error_message, "exec(\"%s\")", cmd) == -1) error_message = "exec()";
        perror(error_message);
        _exit(1);
    }
}

static void free_java_strings(char** strings)
{
    if (strings != NULL) {
        for (char** item = strings; *item != NULL; ++item) free(*item);
        free(strings);
    }
}

static int copy_java_strings(JNIEnv* env, jobjectArray array, char*** result)
{
    *result = NULL;
    jsize size = array ? (*env)->GetArrayLength(env, array) : 0;
    if (size == 0) return 0;
    char** strings = calloc((size_t) size + 1, sizeof(*strings));
    if (strings == NULL) return throw_runtime_exception(env, "Couldn't allocate string array");

    for (jsize i = 0; i < size; ++i) {
        jstring str = (jstring) (*env)->GetObjectArrayElement(env, array, i);
        if (str == NULL) goto failed;
        char const* utf = (*env)->GetStringUTFChars(env, str, NULL);
        if (utf == NULL) {
            (*env)->DeleteLocalRef(env, str);
            goto failed;
        }
        strings[i] = strdup(utf);
        (*env)->ReleaseStringUTFChars(env, str, utf);
        (*env)->DeleteLocalRef(env, str);
        if (strings[i] == NULL) goto failed;
    }
    *result = strings;
    return 0;

failed:
    free_java_strings(strings);
    return throw_runtime_exception(env, "Couldn't copy argument or environment string");
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_createSubprocess(
        JNIEnv* env,
        jclass TERMUX_UNUSED(clazz),
        jstring cmd,
        jstring cwd,
        jobjectArray args,
        jobjectArray envVars,
        jintArray processIdArray,
        jint rows,
        jint columns,
        jint cell_width,
        jint cell_height)
{
    // Validate the output before spawning; never hold a critical JNI array across fork.
    if (cmd == NULL || cwd == NULL || processIdArray == NULL ||
            (*env)->GetArrayLength(env, processIdArray) < 1) {
        return throw_runtime_exception(env, "Invalid subprocess arguments");
    }

    char** argv = NULL;
    char** envp = NULL;
    char const* cmd_cwd = NULL;
    char const* cmd_utf8 = NULL;
    int procId = 0;
    int ptm = -1;
    if (copy_java_strings(env, args, &argv) != 0 ||
            copy_java_strings(env, envVars, &envp) != 0) goto cleanup;

    cmd_cwd = (*env)->GetStringUTFChars(env, cwd, NULL);
    if (cmd_cwd == NULL) goto invalid_string;
    cmd_utf8 = (*env)->GetStringUTFChars(env, cmd, NULL);
    if (cmd_utf8 == NULL) goto invalid_string;

    ptm = create_subprocess(env, cmd_utf8, cmd_cwd, argv, envp, &procId, rows, columns, cell_width, cell_height);
    if (ptm >= 0) {
        jint process_id = (jint) procId;
        (*env)->SetIntArrayRegion(env, processIdArray, 0, 1, &process_id);
        if ((*env)->ExceptionCheck(env)) {
            // The caller cannot own a child whose PID it failed to receive.
            close(ptm);
            if (procId > 0) {
                kill((pid_t) procId, SIGKILL);
                while (waitpid((pid_t) procId, NULL, 0) < 0 && errno == EINTR) {}
            }
            ptm = -1;
        }
    }
    goto cleanup;

invalid_string:
    throw_runtime_exception(env, "Couldn't copy command or working directory");
cleanup:
    if (cmd_utf8 != NULL) (*env)->ReleaseStringUTFChars(env, cmd, cmd_utf8);
    if (cmd_cwd != NULL) (*env)->ReleaseStringUTFChars(env, cwd, cmd_cwd);
    free_java_strings(argv);
    free_java_strings(envp);
    return ptm;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyWindowSize(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd, jint rows, jint cols, jint cell_width, jint cell_height)
{
    struct winsize sz = { .ws_row = (unsigned short) rows, .ws_col = (unsigned short) cols, .ws_xpixel = (unsigned short) (cols * cell_width), .ws_ypixel = (unsigned short) (rows * cell_height) };
    ioctl(fd, TIOCSWINSZ, &sz);
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyUTF8Mode(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd)
{
    struct termios tios;
    tcgetattr(fd, &tios);
    if ((tios.c_iflag & IUTF8) == 0) {
        tios.c_iflag |= IUTF8;
        tcsetattr(fd, TCSANOW, &tios);
    }
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_waitFor(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint pid)
{
    int status;
    waitpid(pid, &status, 0);
    if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        return -WTERMSIG(status);
    } else {
        // Should never happen - waitpid(2) says "One of the first three macros will evaluate to a non-zero (true) value".
        return 0;
    }
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_close(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fileDescriptor)
{
    close(fileDescriptor);
}
