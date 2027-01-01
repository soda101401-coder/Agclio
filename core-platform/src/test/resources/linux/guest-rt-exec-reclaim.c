/* Agclio-Executor fixture 94f05d06943de69d4407b019fd18319a18d93c43; APP adaptation: only disposable test paths. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <inttypes.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>
#include <signal.h>
#include <sched.h>
#include <sys/mman.h>
#include <sys/wait.h>

/* Guarantee whole RX file pages in this small PIE fixture. */
__asm__(".pushsection .text.reclaim_padding,\"ax\"\n.balign 4096\n.space 32768\n.popsection");
__attribute__((aligned(4096),noinline)) static void old_handler(int sig) {
    (void)sig;
#if defined(__aarch64__)
    __asm__ volatile("b 1f\n.space 8192\n1:");
#else
    __asm__ volatile("jmp 1f\n.space 8192\n1:");
#endif
}

/* Observe only our current process maps, against a supplied bundled test ELF. */
static int rx_bytes_detail(const char *path, uint64_t *bytes,int detail) {
    struct stat st;
    if (stat(path,&st)) {perror("stat image");return 1;}
    FILE *maps=fopen("/proc/self/maps","r");
    if(!maps){perror("maps");return 1;}
    char *line=NULL; size_t cap=0; *bytes=0;
    while(getline(&line,&cap,maps)>=0) {
        unsigned long long lo,hi,off,ino; unsigned maj,min; char perms[5];
        if(sscanf(line,"%llx-%llx %4s %llx %x:%x %llu",&lo,&hi,perms,&off,&maj,&min,&ino)!=7 || hi<lo) {
            free(line);fclose(maps);return 1;
        }
        if(perms[2]=='x' && ino==(unsigned long long)st.st_ino &&
           maj==major(st.st_dev) && min==minor(st.st_dev)) {
            *bytes+=hi-lo;
            if(detail)fprintf(stderr,"RETIRED_RX_RANGE lo=%llx hi=%llx offset=%llx dev=%x:%x inode=%llu\n",lo,hi,off,maj,min,ino);
        }
    }
    int bad=ferror(maps);
    free(line);fclose(maps);
    return bad?1:0;
}
static int rx_bytes(const char *path,uint64_t *bytes){return rx_bytes_detail(path,bytes,0);}
static int run_shared_child(void *arg) {
    const char *self=arg;
    char *args[]={AGCLIO_TEST_BIN "/agclio-reclaim-fixed","--require-present",(char *)self,NULL};
    execv(args[0],args);_exit(126);
}

static int wait_ok(pid_t pid) {
    int status;pid_t w;
    do{w=waitpid(pid,&status,0);}while(w<0&&errno==EINTR);
    return w==pid&&WIFEXITED(status)&&WEXITSTATUS(status)==0?0:1;
}


/* Diagnostic only: distinguish repeated exec's old guest stack from total
 * anonymous virtual memory and actual resident/PSS accounting. */
#define RW_ROUNDS_MAX 64
#define RW_TOUCH_BYTES (256 * 1024)
struct rw_measure { unsigned long long rss,pss,dirty,anon,bytes; };
static uint64_t rw_marker(unsigned round) { return UINT64_C(0x72c91b445e008000) + round; }

/* Test-only attribution: dl_iterate_phdr describes current loader-visible
 * images; matching dev/inode in noncurrent VMAs describes older file-backed
 * mappings of the same image, not a license to reclaim arbitrary pages. */
struct rw_range { uintptr_t lo,hi; };
struct rw_identity { unsigned maj,min; unsigned long long ino; };
struct rw_images { struct rw_range r[128]; unsigned n; uintptr_t pg; };
static int rw_phdr(struct dl_phdr_info *p,size_t size,void *opaque) {
    (void)size;
    struct rw_images *i=opaque;
    for(unsigned j=0;j<p->dlpi_phnum;j++){
        const ElfW(Phdr) *h=&p->dlpi_phdr[j];
        if(h->p_type!=PT_LOAD||!h->p_memsz)continue;
        if(i->n>=128)return 1;
        uintptr_t lo=(uintptr_t)p->dlpi_addr+(uintptr_t)h->p_vaddr;
        uintptr_t hi=lo+(uintptr_t)h->p_memsz;
        if(hi<lo||hi>UINTPTR_MAX-i->pg+1)return 1;
        i->r[i->n++]=(struct rw_range){lo&~(i->pg-1),(hi+i->pg-1)&~(i->pg-1)};
    }
    return 0;
}
static int rw_overlaps_image(const struct rw_images *i,unsigned long long lo,unsigned long long hi) {
    for(unsigned j=0;j<i->n;j++)if(lo<i->r[j].hi&&i->r[j].lo<hi)return 1;
    return 0;
}
static int rw_same_id(struct rw_identity a,struct rw_identity b) {
    return a.ino==b.ino&&a.maj==b.maj&&a.min==b.min;
}
enum rw_kind { RW_OLD_STACK,RW_CURRENT_STACK,RW_CURRENT_ELF,RW_OTHER_SAME_ELF,
               RW_HEAP,RW_ANON_RW,RW_ANON_OTHER,RW_FILE_RW,RW_FILE_OTHER,RW_KINDS };
static const char *const rw_labels[RW_KINDS]={
    "old_stack_marker","current_stack","current_elf","same_elf_other_vma",
    "heap","anon_private_rw","anon_other","file_rw","file_other"
};
struct rw_detail {
    struct rw_measure m;
    unsigned long long offset;
    unsigned count;
    char perm[5];
    const char *name;
    enum rw_kind kind;
};
static void rw_flush_detail(struct rw_detail *d,struct rw_detail *groups,
                            int detail,unsigned round) {
    if(!d->count)return;
    struct rw_detail *g=&groups[d->kind];
    g->count++;
    g->m.rss+=d->m.rss;g->m.pss+=d->m.pss;g->m.dirty+=d->m.dirty;
    g->m.anon+=d->m.anon;g->m.bytes+=d->m.bytes;
    if(detail && d->m.bytes>=128*1024 &&
       (d->kind==RW_OLD_STACK||d->kind==RW_HEAP||d->kind==RW_ANON_RW||d->kind==RW_ANON_OTHER)){
        printf("RW_VMA round=%u kind=%s name=%s perms=%s offset=%llu vbytes=%llu rss_kib=%llu pss_kib=%llu dirty_kib=%llu anonymous_kib=%llu\n",
               round,rw_labels[d->kind],d->name,d->perm,d->offset,
               d->m.bytes,d->m.rss,d->m.pss,d->m.dirty,d->m.anon);
    }
}

static int rw_measure_maps(uintptr_t current, const uintptr_t *old, unsigned n,
                           struct rw_measure *total, struct rw_measure *old_stacks,
                           unsigned *maps, unsigned *old_maps, unsigned *old_markers, unsigned round) {
    long page=sysconf(_SC_PAGESIZE);
    if(page<=0)return 1;
    struct rw_images images={.pg=(uintptr_t)page};
    if(dl_iterate_phdr(rw_phdr,&images)!=0)return 1;
    struct rw_identity ids[128]; unsigned id_count=0;
    FILE *mapfile=fopen("/proc/self/maps","r");
    if(!mapfile)return 1;
    char mapline[1024];
    while(fgets(mapline,sizeof mapline,mapfile)) {
        unsigned long long lo,hi,off,ino; unsigned maj,min; char perm[5];
        if(sscanf(mapline,"%llx-%llx %4s %llx %x:%x %llu",&lo,&hi,perm,&off,&maj,&min,&ino)!=7||!ino||!rw_overlaps_image(&images,lo,hi))continue;
        struct rw_identity id={maj,min,ino};int seen=0;
        for(unsigned j=0;j<id_count;j++)if(rw_same_id(ids[j],id))seen=1;
        if(!seen){if(id_count==128){fclose(mapfile);return 1;}ids[id_count++]=id;}
    }
    if(ferror(mapfile)){fclose(mapfile);return 1;}fclose(mapfile);
    struct rw_detail groups[RW_KINDS]={0},d={0};
    int detail=round<=1||round==16||round==64;
    FILE *f=fopen("/proc/self/smaps","r");
    if(!f){perror("smaps");return 1;}
    char line[1024]; unsigned long long lo=0,hi=0,off=0,ino=0;
    unsigned maj=0,min=0; char perm[5]; int have=0,oldmap=0,anon_rw=0;
    int memfd=open("/proc/self/mem",O_RDONLY|O_CLOEXEC);
    if(memfd<0){perror("self/mem");fclose(f);return 1;}
    while(fgets(line,sizeof line,f)) {
        unsigned long long v=0;
        int fields_end=0;
        if(sscanf(line,"%llx-%llx %4s %llx %x:%x %llu %n",&lo,&hi,perm,&off,&maj,&min,&ino,&fields_end)==7 && hi>lo) {
            rw_flush_detail(&d,groups,detail,round); d=(struct rw_detail){.count=1,.offset=off};
            memcpy(d.perm,perm,sizeof d.perm); d.m.bytes=hi-lo;
            const char *name=line+fields_end;
            d.name=!strncmp(name,"[heap]",6)?"[heap]":!strncmp(name,"[stack",6)?"[stack]":!strncmp(name,"[anon:",6)?"[anon:named]":*name=='['?"[special]":ino?"file":"unnamed";
            ++*maps; have=1; oldmap=0;
            anon_rw=perm[0]=='r'&&perm[1]=='w'&&perm[3]=='p'&&ino==0;
            if(anon_rw)total->bytes+=hi-lo;
            /* Only measure the fixture's own marked old stack addresses;
             * an unrelated/new mapping that reuses an address does not count. */
            if(perm[0]=='r' && !(lo<=current && current<hi)) {
                for(unsigned i=0;i<n;i++) {
                    if(old[i]<lo || old[i]>hi-sizeof(uint64_t))continue;
                    uint64_t actual=0;
                    if(pread(memfd,&actual,sizeof actual,(off_t)old[i])==(ssize_t)sizeof actual
                       && actual==rw_marker(i)) {oldmap=1;++*old_markers;}
                }
            }
            if(oldmap){++*old_maps;old_stacks->bytes+=hi-lo;}
            if(oldmap)d.kind=RW_OLD_STACK;
            else if(lo<=current&&current<hi)d.kind=RW_CURRENT_STACK;
            else if(rw_overlaps_image(&images,lo,hi))d.kind=RW_CURRENT_ELF;
            else if(!strcmp(d.name,"[heap]"))d.kind=RW_HEAP;
            else if(!ino)d.kind=anon_rw?RW_ANON_RW:RW_ANON_OTHER;
            else {
                struct rw_identity id={maj,min,ino};int same=0;
                for(unsigned j=0;j<id_count;j++)if(rw_same_id(ids[j],id))same=1;
                d.kind=same?RW_OTHER_SAME_ELF:perm[0]=='r'&&perm[1]=='w'?RW_FILE_RW:RW_FILE_OTHER;
            }
            continue;
        }
        if(!have)continue;
        if(sscanf(line,"Rss: %llu kB",&v)==1){total->rss+=v;d.m.rss=v;if(oldmap)old_stacks->rss+=v;}
        else if(sscanf(line,"Pss: %llu kB",&v)==1){total->pss+=v;d.m.pss=v;if(oldmap)old_stacks->pss+=v;}
        else if(sscanf(line,"Private_Dirty: %llu kB",&v)==1){total->dirty+=v;d.m.dirty=v;if(oldmap)old_stacks->dirty+=v;}
        else if(sscanf(line,"Anonymous: %llu kB",&v)==1){total->anon+=v;d.m.anon=v;if(oldmap)old_stacks->anon+=v;}
    }
    rw_flush_detail(&d,groups,detail,round);
    if(detail)for(unsigned j=0;j<RW_KINDS;j++){
        const struct rw_detail *g=&groups[j];
        printf("RW_GROUP round=%u kind=%s maps=%u vbytes=%llu rss_kib=%llu pss_kib=%llu dirty_kib=%llu anonymous_kib=%llu\n",round,rw_labels[j],g->count,g->m.bytes,g->m.rss,g->m.pss,g->m.dirty,g->m.anon);
    }
    int err=ferror(f);close(memfd);fclose(f);return err?1:0;
}
static int rw_repeat(int argc,char **argv) {
    if(argc<4 || argc>4+RW_ROUNDS_MAX)return 64;
    char *end=NULL;
    unsigned long limit=strtoul(argv[2],&end,10);
    if(*end||limit>RW_ROUNDS_MAX||!limit)return 64;
    unsigned long owner=strtoul(argv[3],&end,10);
    if(*end)return 64;
    if(owner==0)owner=(unsigned long)getpid();
    if(owner!=(unsigned long)getpid())return 1;
    unsigned round=(unsigned)argc-4;
    if(round>limit)return 64;
    uintptr_t old[RW_ROUNDS_MAX];
    for(unsigned i=0;i<round;i++){
        unsigned long long a=strtoull(argv[4+i],&end,16);
        if(*end||a==0)return 64;
        old[i]=(uintptr_t)a;
    }
    volatile uint64_t touch[RW_TOUCH_BYTES/sizeof(uint64_t)];
    long pg=sysconf(_SC_PAGESIZE);
    if(pg<=0 || (unsigned long)pg>RW_TOUCH_BYTES)return 1;
    int sparse=!strcmp(argv[1],"--rw-repeat-sparse");
    for(size_t j=0;j<(sparse?1:RW_TOUCH_BYTES/sizeof(uint64_t));j+=(size_t)pg/sizeof(uint64_t))
        touch[j]=rw_marker(round);
    uintptr_t current=(uintptr_t)&touch[0];
    struct rw_measure total={0},old_stacks={0};
    unsigned maps=0,old_maps=0,old_markers=0;
    if(!sparse||round==0||round==limit){
    if(rw_measure_maps(current,old,round,&total,&old_stacks,&maps,&old_maps,&old_markers,round))return 1;
    printf("RW_REPEAT round=%u pid=%lu maps=%u anon_rw_vbytes=%llu rss_kib=%llu pss_kib=%llu private_dirty_kib=%llu anonymous_kib=%llu old_stack_maps=%u old_stack_markers=%u old_stack_vbytes=%llu old_stack_rss_kib=%llu old_stack_pss_kib=%llu old_stack_dirty_kib=%llu\n",
           round,owner,maps,total.bytes,total.rss,total.pss,total.dirty,total.anon,
           old_maps,old_markers,old_stacks.bytes,old_stacks.rss,old_stacks.pss,old_stacks.dirty);
    if(fflush(stdout))return 1;
    }
    if(round==limit)return 0;
    char pid[32],ptr[32];char *next[RW_ROUNDS_MAX+6];
    snprintf(pid,sizeof pid,"%lu",owner);
    snprintf(ptr,sizeof ptr,"%" PRIxPTR,current);
    for(int i=0;i<argc;i++)next[i]=argv[i];
    next[3]=pid;next[argc]=ptr;next[argc+1]=NULL;
    execv(next[0],next);perror("rw_repeat execv");return 126;
}

int main(int argc,char **argv) {
    if(argc>=2 && (!strcmp(argv[1],"--rw-repeat")||!strcmp(argv[1],"--rw-repeat-sparse")))return rw_repeat(argc,argv);
    if(argc==2&&!strcmp(argv[1],"--signals")) {
        struct sigaction a,b;
        if(sigaction(SIGUSR1,NULL,&a)||sigaction(SIGUSR2,NULL,&b))return 1;
        if(a.sa_handler!=SIG_DFL||b.sa_handler!=SIG_IGN)return 1;
        puts("RECLAIM_SIGNAL_OK");return 0;
    }
    if(argc!=3)return 64;
    if(!strcmp(argv[1],"--failed-exec")) {
        uint64_t before=0,after=0;
        if(rx_bytes(argv[2],&before)||before==0)return 1;
        char *bad[]={"/nonexistent-reclaim-fixture",NULL};
        execv(bad[0],bad);
        if(errno!=ENOENT||rx_bytes(argv[2],&after)||before!=after)return 1;
        puts("RECLAIM_FAILED_EXEC_OK");return 0;
    }
    if(!strcmp(argv[1],"--shared-mm")) {
        uint64_t before=0;
        if(rx_bytes(argv[2],&before)||before==0)return 1;
        size_t size=1024*1024;
        char *stack=mmap(NULL,size,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
        if(stack==MAP_FAILED)return 1;
        pid_t pid=clone(run_shared_child,stack+size,CLONE_VM|SIGCHLD,argv[2]);
        if(pid<0){munmap(stack,size);return 1;}
        int rc=wait_ok(pid);munmap(stack,size);
        uint64_t after=0;
        if(rc||rx_bytes(argv[2],&after)||before!=after)return 1;
        puts("RECLAIM_SHARED_MM_PRESERVED");return 0;
    }
    if(!strcmp(argv[1],"--signal-exec")) {
        struct sigaction a={0};a.sa_handler=old_handler;sigemptyset(&a.sa_mask);
        if(sigaction(SIGUSR1,&a,NULL))return 1;
        a.sa_handler=SIG_IGN;
        if(sigaction(SIGUSR2,&a,NULL))return 1;
        char *args[]={AGCLIO_TEST_BIN "/agclio-reclaim-fixed","--signals",NULL};
        execv(args[0],args);return 126;
    }
    uint64_t bytes=0;
    if(rx_bytes(argv[2],&bytes))return 1;
    printf("OLD_IMAGE_RX_BYTES=%" PRIu64 "\n",bytes);
    if(!strcmp(argv[1],"--require-absent")){
        if(bytes!=0){uint64_t observed=0;(void)rx_bytes_detail(argv[2],&observed,1);return 1;}
        return 0;
    }
    if(!strcmp(argv[1],"--require-present"))return bytes==0;
    return 64;
}
