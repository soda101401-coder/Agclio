/* Agclio-Executor fixture 94f05d06943de69d4407b019fd18319a18d93c43; APP adaptation: only disposable test paths. */
/* Standalone ARM64/Linux/RT probe. Run as /bin/agclio-execveat after copying
 * this executable to the guest /bin. Each attempt is in a child; failed exec
 * returns the actual errno as a distinct exit code. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static const char target[]=AGCLIO_TEST_BIN "/agclio-execveat";
static int failures;
static void expect(const char *label,int fd,const char *path,int flags,int want) {
    pid_t pid=fork();
    if(pid==0){
        char *const args[]={(char *)target,(char *)"--child",NULL};
        char *const env[]={NULL};
        syscall(SYS_execveat,fd,path,args,env,flags);
        _exit(100+errno);
    }
    int status=0;
    if(pid<0 || waitpid(pid,&status,0)!=pid || !WIFEXITED(status) || WEXITSTATUS(status)!=want){
        fprintf(stderr,"FAIL %s status=%d expected_exit=%d\n",label,status,want);
        failures++;
    }else printf("PASS %s\n",label);
}
int main(int argc,char **argv){
    if(argc==2 && !strcmp(argv[1],"--child")) return 47;
    if(chdir("/")<0) return 2;
    int d=open(AGCLIO_TEST_BIN,O_RDONLY|O_DIRECTORY|O_CLOEXEC);
    int fd=open(target,O_RDONLY|O_CLOEXEC);
    int op=open(target,O_PATH|O_CLOEXEC);
    if(d<0||fd<0||op<0) return 3;
    expect("absolute_ignores_bad_dirfd",-42,target,0,47);
    expect("unknown_flags",d,target,0x80000000,100+EINVAL);
    expect("relative_uses_dirfd",d,"agclio-execveat",0,47);
    expect("relative_bad_fd",-42,"agclio-execveat",0,100+EBADF);
    expect("relative_file_fd",fd,"agclio-execveat",0,100+ENOTDIR);
    expect("empty_without_flag",fd,"",0,100+ENOENT);
    expect("empty_bad_fd",-42,"",AT_EMPTY_PATH,100+EBADF);
    expect("empty_cwd",AT_FDCWD,"",AT_EMPTY_PATH,100+EACCES);
    expect("empty_directory",d,"",AT_EMPTY_PATH,100+EACCES);
    expect("empty_read_fd",fd,"",AT_EMPTY_PATH,47);
    expect("empty_path_fd",op,"",AT_EMPTY_PATH,47);
    expect("null_path",d,NULL,0,100+EFAULT);

    char linkname[]=AGCLIO_TEST_TMP "/agclio-execveat-symlink-XXXXXX";
    int tmp=mkstemp(linkname);
    if(tmp<0) return 4;
    close(tmp);
    if(unlink(linkname)<0||symlink(target,linkname)<0) return 5;
    expect("absolute_nofollow_symlink",AT_FDCWD,linkname,AT_SYMLINK_NOFOLLOW,100+ELOOP);
    expect("absolute_follow_symlink",AT_FDCWD,linkname,0,47);
    int sl=open(linkname,O_PATH|O_NOFOLLOW|O_CLOEXEC);
    if(sl<0) return 6;
    expect("empty_symlink_descriptor",sl,"",AT_EMPTY_PATH,100+ELOOP);
    close(sl); unlink(linkname);

    char renamed[]=AGCLIO_TEST_TMP "/agclio-execveat-fd-XXXXXX";
    int dst=mkstemp(renamed);
    if(dst<0) return 7;
    char buf[4096];
    ssize_t n;
    while((n=read(fd,buf,sizeof buf))>0){
        ssize_t off=0;
        while(off<n){
            ssize_t w=write(dst,buf+off,(size_t)(n-off));
            if(w<=0) return 8;
            off+=w;
        }
    }
    if(n<0) return 9;
    if(fchmod(dst,0600)<0) return 10;
    close(dst);
    expect("readable_not_executable",AT_FDCWD,renamed,0,100+EACCES);
    if(chmod(renamed,0700)<0) return 11;
    int held=open(renamed,O_RDONLY|O_CLOEXEC);
    char moved[128];
    if(snprintf(moved,sizeof moved,"%s.moved",renamed)<0||held<0||rename(renamed,moved)<0) return 12;
    dst=open(renamed,O_CREAT|O_WRONLY|O_EXCL|O_CLOEXEC,0700);
    if(dst<0) return 13;
    if(write(dst,"not ELF",7)!=7) return 14;
    close(dst);
    expect("empty_pinned_file_after_rename",held,"",AT_EMPTY_PATH,47);
    close(held);unlink(renamed);unlink(moved);
    close(op);close(fd);close(d);
    if(failures) return 1;
    puts("EXECVEAT_COMPAT_PASS");
    return 0;
}
