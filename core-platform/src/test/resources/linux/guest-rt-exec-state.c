/* Agclio-Executor fixture 94f05d06943de69d4407b019fd18319a18d93c43; APP adaptation: only disposable test paths. */
/* Diagnostic lifecycle contract. Compare native semantics with current RT's
 * deliberately conservative preserved-state fallback. No external data. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <linux/futex.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/rseq.h>
#include <time.h>
#include <unistd.h>

#define MARK UINT64_C(0x4a9137ec2d8b061f)
static int read_marker(uintptr_t p) {
    int fd=open("/proc/self/mem",O_RDONLY|O_CLOEXEC);
    if(fd<0){perror("self/mem");return -1;}
    uint64_t v=0;
    ssize_t n=pread(fd,&v,sizeof v,(off_t)p);
    int e=errno;close(fd);
    if(n==(ssize_t)sizeof v)return v==MARK;
    if(n<0&&(e==EIO||e==EFAULT))return 0;
    fprintf(stderr,"unexpected marker read: %zd errno=%d\n",n,e);return -1;
}
static int robust_state(void) {
    struct robust_list_head *h=NULL; size_t len=0;
    if(syscall(SYS_get_robust_list,0,&h,&len)<0)return -1;
    if(!h)return 0;
    if(len!=sizeof *h)return -1;
    return h->list.next!=&h->list||h->list_op_pending!=NULL;
}
static int rseq_active(void) {
    /* Glibc's exported registration size is zero if unavailable. CPU id is
     * the kernel-updated field, not an inferred provider status. */
    if(!__rseq_size)return 0;
    const struct rseq *r=(const struct rseq *)((const char *)__builtin_thread_pointer()+__rseq_offset);
    return r->cpu_id!=UINT32_MAX&&r->cpu_id!=UINT32_MAX-1;
}
static int check(const char *mode,const char *engine,uintptr_t old,uintptr_t alt,int timerid,int oldrseq) {
    int present=read_marker(old);
    if(present<0)return 1;
    int baseline=!strcmp(engine,"baseline");
    int native=!strcmp(engine,"native");
    int expected=baseline||(!native&&(!strcmp(mode,"robust")||!strcmp(mode,"timer")));
    if(present!=expected){fprintf(stderr,"marker mode=%s engine=%s actual=%d expected=%d\n",mode,engine,present,expected);return 1;}
    if(!strcmp(mode,"normal")&&oldrseq&&!baseline&&!rseq_active()){
        fprintf(stderr,"rseq was active before successful exec but unavailable after\n");return 1;
    }
    if(!strcmp(mode,"timer")){
        struct itimerspec now={0};
        errno=0;long r=syscall(SYS_timer_gettime,timerid,&now);
        if(native){if(r>=0||errno!=EINVAL)return 1;}
        else {if(r<0||now.it_value.tv_sec<=0)return 1;(void)syscall(SYS_timer_delete,timerid);}
    }
    if(!strcmp(mode,"altstack")){
        stack_t ss={0};
        if(sigaltstack(NULL,&ss)<0)return 1;
        if(native){if(!(ss.ss_flags&SS_DISABLE))return 1;}
        else if((ss.ss_flags&SS_DISABLE)||(uintptr_t)ss.ss_sp!=alt||read_marker(alt)!=1)return 1;
    }
    printf("EXEC_STATE mode=%s engine=%s old_marker=%d rseq_before=%d rseq_after=%d legacy_preserved=%d\n",
           mode,engine,present,oldrseq,rseq_active(),!native&&expected);
    return 0;
}
int main(int argc,char **argv){
    if(argc==8&&!strcmp(argv[1],"--check")){
        return check(argv[2],argv[3],(uintptr_t)strtoull(argv[4],NULL,16),
                     (uintptr_t)strtoull(argv[5],NULL,16),atoi(argv[6]),atoi(argv[7]));
    }
    if(argc!=3)return 64;
    const char *mode=argv[1],*engine=argv[2];
    if(strcmp(engine,"native")&&strcmp(engine,"baseline")&&strcmp(engine,"candidate"))return 64;
    if(strcmp(mode,"normal")&&strcmp(mode,"robust")&&strcmp(mode,"timer")&&strcmp(mode,"altstack")&&strcmp(mode,"failed"))return 64;
    volatile uint64_t marker=MARK;
    int oldrseq=rseq_active(),timerid=-1;uintptr_t alt=0;
    pthread_mutex_t lock;
    if(!strcmp(mode,"robust")){
        pthread_mutexattr_t a;
        if(pthread_mutexattr_init(&a)||pthread_mutexattr_setrobust(&a,PTHREAD_MUTEX_ROBUST)||
           pthread_mutex_init(&lock,&a)||pthread_mutex_lock(&lock))return 2;
        pthread_mutexattr_destroy(&a);
        if(robust_state()!=1){fprintf(stderr,"robust head not active\n");return 3;}
    }
    if(!strcmp(mode,"timer")||!strcmp(mode,"failed")){
        struct sigevent event={0};event.sigev_notify=SIGEV_NONE;
        if(syscall(SYS_timer_create,CLOCK_MONOTONIC,&event,&timerid)<0){perror("timer_create");return 4;}
        struct itimerspec ts={0};ts.it_value.tv_sec=3600;
        if(syscall(SYS_timer_settime,timerid,0,&ts,NULL)<0){perror("timer_settime");return 4;}
    }
    if(!strcmp(mode,"altstack")){
        size_t len=128*1024;
        void *mem=mmap(NULL,len,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
        if(mem==MAP_FAILED)return 5;
        *(uint64_t *)mem=MARK;alt=(uintptr_t)mem;
        stack_t ss={.ss_sp=mem,.ss_size=len};
        if(sigaltstack(&ss,NULL)<0)return 6;
    }
    if(!strcmp(mode,"failed")){
        char *bad[]={AGCLIO_TEST_TMP "/nonexistent-exec-state-fixture",NULL};
        execv(bad[0],bad);
        if(errno!=ENOENT||marker!=MARK||read_marker((uintptr_t)&marker)!=1||rseq_active()!=oldrseq)return 7;
        struct itimerspec now={0};
        if(syscall(SYS_timer_gettime,timerid,&now)<0||now.it_value.tv_sec<=0)return 7;
        (void)syscall(SYS_timer_delete,timerid);
        printf("EXEC_STATE mode=failed engine=%s preserved=1\n",engine);return 0;
    }
    char addr[32],altaddr[32],timer[24],rseq[24];
    snprintf(addr,sizeof addr,"%" PRIxPTR,(uintptr_t)&marker);
    snprintf(altaddr,sizeof altaddr,"%" PRIxPTR,alt);
    snprintf(timer,sizeof timer,"%d",timerid);snprintf(rseq,sizeof rseq,"%d",oldrseq);
    char *next[]={argv[0],"--check",argv[1],argv[2],addr,altaddr,timer,rseq,NULL};
    execv(next[0],next);perror("exec state");return 126;
}
