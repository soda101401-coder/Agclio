#define main act_as_built_driver_main
#include "root_ubuntu.c"
#undef main
#include <assert.h>

int main(void) {
    struct receipt unowned;
    assert(get_receipt(getpid(), &unowned) < 0);
    int in[2], out[2];
    assert(pipe(in) == 0 && pipe(out) == 0);
    int master = posix_openpt(O_RDWR | O_NOCTTY);
    assert(master >= 0 && !grantpt(master) && !unlockpt(master));
    char name[128];
    assert(!ptsname_r(master, name, sizeof name));
    int slave = open(name, O_RDWR | O_NOCTTY);
    assert(slave >= 0);
    struct termios mode;
    assert(!tcgetattr(slave, &mode));
    cfmakeraw(&mode);
    assert(!tcsetattr(slave, TCSANOW, &mode));
    pid_t relay_pid = fork();
    assert(relay_pid >= 0);
    if (!relay_pid) {
        close(in[1]); close(out[0]); close(slave);
        assert(dup2(in[0], STDIN_FILENO) >= 0 && dup2(out[1], STDOUT_FILENO) >= 0);
        _exit(relay(master) == 0 ? 0 : 1);
    }
    close(in[0]); close(out[1]); close(master);
    char buf[16];
    assert(write_all(in[1], "\x02\x00\x04\x00\x2a\x00\x64\x01\x00\x03" "abc", 13) == 0);
    assert(read(slave, buf, sizeof buf) == 3 && !memcmp(buf, "abc", 3));
    struct winsize resized;
    assert(ioctl(slave, TIOCGWINSZ, &resized) == 0 && resized.ws_row == 42 && resized.ws_col == 100);
    assert(write_all(slave, "xyz", 3) == 0);
    assert(read(out[0], buf, sizeof buf) == 3 && !memcmp(buf, "xyz", 3));
    close(in[1]);
    assert(await_child(relay_pid) == 0);
    close(slave); close(out[0]);
    puts("PTY relay: bidirectional bytes, resize and orderly EOF pass using an ordinary host PTY.");
    return 0;
}
