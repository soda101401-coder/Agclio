/* Agclio-Executor fixture 94f05d06943de69d4407b019fd18319a18d93c43; APP adaptation: only disposable test paths. */
/* Real guest exec argument fault/copy regression. Build into /bin/agclio-exec-input.
 * --execveat-only selects the conservative candidate; default also verifies execve. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static const char target[]=AGCLIO_TEST_BIN "/agclio-exec-input";
static int failures;
static void expect(int at,const char *label,const char *path,char *const *argv,char *const *envp,int want){
    pid_t p=fork();
    if(p==0){
        if(at)syscall(SYS_execveat,AT_FDCWD,path,argv,envp,0);
        else syscall(SYS_execve,path,argv,envp);
        _exit(100+errno);
    }
    int st=0;
    if(p<0||waitpid(p,&st,0)!=p||!WIFEXITED(st)||WEXITSTATUS(st)!=want){
        fprintf(stderr,"FAIL %s %s status=%d expected=%d\n",at?"execveat":"execve",label,st,want);
        failures++;
    }else printf("PASS %s %s\n",at?"execveat":"execve",label);
}
int main(int argc,char **argv){
    long page=sysconf(_SC_PAGESIZE);
    if(page<4096)return 2;
    if(argc>=2&&!strcmp(argv[1],"--child")){
        if(argc==3){
            size_t len=(size_t)page+17;
            if(strlen(argv[2])!=len)return 3;
            for(size_t i=0;i<len;i++)if(argv[2][i]!='x')return 4;
            const char *v=getenv("AGCLIO_LAST");
            if(!v||strcmp(v,"value"))return 5;
        }
        return 47;
    }
    int at_only=argc==2&&!strcmp(argv[1],"--execveat-only");
    char *bad=mmap(NULL,(size_t)page*2,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
    if(bad==MAP_FAILED||mprotect(bad+page,(size_t)page,PROT_NONE)<0)return 6;
    char *hole=bad+page;
    char *goodv[]={(char*)target,(char*)"--child",NULL};
    char *goode[]={NULL};
    char *badarg[]={(char*)target,hole,NULL};
    char *badenv[]={hole,NULL};
    char **endv=(char**)(bad+page-3*sizeof(char*));
    endv[0]=(char*)target;endv[1]=(char*)"--child";endv[2]=NULL;
    char **badend=(char**)(bad+page-sizeof(char*));
    char *longstr=mmap(NULL,(size_t)page*3,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
    if(longstr==MAP_FAILED)return 7;
    memset(longstr,'x',(size_t)page+17);
    longstr[page+17]='\0';
    char *longv[]={(char*)target,(char*)"--child",longstr,NULL};
    size_t maxstr=(size_t)page*32;
    char *over=mmap(NULL,maxstr+(size_t)page,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
    if(over==MAP_FAILED)return 8;
    memset(over,'x',maxstr);
    over[maxstr]='\0';
    char *overv[]={(char*)target,(char*)"--child",over,NULL};
    char *multi[21];
    char values[19][24];
    for(int i=0;i<19;i++){snprintf(values[i],sizeof values[i],"AGCLIO_%d=ok",i);multi[i]=values[i];}
    multi[19]=(char*)"AGCLIO_LAST=value";multi[20]=NULL;
    for(int at=at_only?1:0;at<=1;at++){
        expect(at,"valid",target,goodv,goode,47);
        expect(at,"null_path",NULL,goodv,goode,100+EFAULT);
        expect(at,"path_unmapped",hole,goodv,goode,100+EFAULT);
        expect(at,"argv_unmapped",target,(char**)hole,goode,100+EFAULT);
        expect(at,"envp_unmapped",target,goodv,(char**)hole,100+EFAULT);
        expect(at,"arg_string_unmapped",target,badarg,goode,100+EFAULT);
        expect(at,"env_string_unmapped",target,goodv,badenv,100+EFAULT);
        endv[2]=NULL;
        expect(at,"vector_terminator_at_page_end",target,endv,goode,47);
        *badend=(char*)target;
        expect(at,"vector_crosses_unmapped_page",target,badend,goode,100+EFAULT);
        char *edge=bad+page-4;
        memcpy(edge,"x=y\0",4);
        char *edgeenv[]={edge,NULL};
        expect(at,"string_terminator_at_page_end",target,goodv,edgeenv,47);
        memset(edge,'y',4);
        char *edgev[]={(char*)target,edge,NULL};
        expect(at,"string_crosses_unmapped_page",target,edgev,goode,100+EFAULT);
        expect(at,"batch_vectors_and_long_string",target,longv,multi,47);
        expect(at,"argument_larger_than_native_max",target,overv,goode,100+E2BIG);
    }
    munmap(over,maxstr+(size_t)page);
    munmap(longstr,(size_t)page*3);munmap(bad,(size_t)page*2);
    if(failures)return 1;
    puts("EXEC_INPUT_COMPAT_PASS");
    return 0;
}
