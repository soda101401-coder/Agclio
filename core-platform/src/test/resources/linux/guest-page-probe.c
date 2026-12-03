/* Manual guest page/auxv, file mapping, dynamic loader and TLS probe.
 * Compile separately in a disposable guest after explicit authorization.
 * Pass the absolute path of a guest shared object exporting agclio_page_fixture.
 * Exit 0 is only evidence for this binary, loader and device combination.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <unistd.h>

static _Thread_local int tls = 19;
static void *worker(void *arg) {
    int *ok = arg;
    *ok = tls == 19;
    tls = 71;
    return NULL;
}

int main(int argc, char **argv) {
    long page = sysconf(_SC_PAGESIZE);
    unsigned long aux = getauxval(AT_PAGESZ);
    printf("sysconf=%ld getpagesize=%d auxv=%lu\n", page, getpagesize(), aux);
    if ((page != 4096 && page != 16384) || page != getpagesize() || (unsigned long)page != aux)
        return 1;
    char name[] = "/tmp/agclio-page-XXXXXX";
    int fd = mkstemp(name);
    if (fd < 0) { perror("mkstemp"); return 2; }
    if (unlink(name) || ftruncate(fd, 2 * page) || pwrite(fd, "x", 1, page) != 1) {
        perror("file preparation"); close(fd); return 3;
    }
    char *mem = mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_SHARED, fd, page);
    if (mem == MAP_FAILED) { perror("mmap"); close(fd); return 4; }
    int ok = mem[0] == 'x';
    mem[0] = 'y';
    if (msync(mem, page, MS_SYNC) || mprotect(mem, page, PROT_READ)) {
        perror("msync/mprotect"); ok = 0;
    }
    if (mem[0] != 'y') ok = 0;
    if (munmap(mem, page)) { perror("munmap"); ok = 0; }
    char byte = 0;
    if (pread(fd, &byte, 1, page) != 1 || byte != 'y') ok = 0;
    close(fd);
    pthread_t thread;
    int thread_ok = 0;
    if (pthread_create(&thread, NULL, worker, &thread_ok)) return 5;
    if (pthread_join(thread, NULL) || !thread_ok || tls != 19) return 6;
    if (argc != 2 || argv[1][0] != '/') {
        fprintf(stderr, "Supply an absolute guest fixture .so path\n");
        return 77;
    }
    void *handle = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!handle) { fprintf(stderr, "dlopen: %s\n", dlerror()); return 7; }
    int (*check)(void) = (int (*)(void))dlsym(handle, "agclio_page_fixture");
    if (!check || check() != 37) ok = 0;
    if (dlclose(handle)) ok = 0;
    printf("mapping_tls_dynamic=%s\n", ok ? "pass" : "fail");
    return ok ? 0 : 8;
}
