/* Agclio-Executor fixture 94f05d06943de69d4407b019fd18319a18d93c43; APP adaptation: only disposable test paths. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/openat2.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/shm.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

static const char *base=AGCLIO_TEST_TMP "/agclio-common";
static char file[128],childdir[128],linkname[128],abslink[128],unicode[128],renamed[128],socka[128],sockb[128],published[128];
static void rec(const char *name,const char *status,int err,const char *detail){
    printf("COMMON_CASE {\"name\":\"%s\",\"status\":\"%s\",\"errno\":%d,\"detail\":\"%s\"}\n",name,status,err,detail);fflush(stdout);
}
static int unavailable(int err){return err==ENOSYS||err==EOPNOTSUPP||err==EPERM||err==EACCES;}
static void refused(const char*n,int e,const char*d){rec(n,unavailable(e)?"unavailable":"fail",e,d);}
static int open2(int d,const char *p,const struct open_how*h){return (int)syscall(SYS_openat2,d,p,h,sizeof(*h));}
static int samebytes(int fd){char b[8]={0};return fd>=0&&read(fd,b,7)==7&&!memcmp(b,"payload",7);}
static void makepath(char *out,size_t len,const char*name){int n=snprintf(out,len,"%s/%s",base,name);if(n<0||(size_t)n>=len)_exit(2);}
static void test_dirfd(int d){
    int f=openat(-1,"file",O_RDONLY);int e=errno;if(f>=0)close(f);
    int abs=openat(-1,file,O_RDONLY);int f2=open(file,O_RDONLY);
    errno=0;int bad=openat(f2,"child",O_RDONLY);int e2=errno;if(bad>=0)close(bad);if(f2>=0)close(f2);
    if(f==-1&&e==EBADF&&samebytes(abs)&&bad==-1&&e2==ENOTDIR)rec("dirfd_errno","pass",0,"absolute_ignores_invalid_fd_relative_errors");
    else rec("dirfd_errno","fail",f<0&&e!=EBADF?e:(bad<0&&e2!=ENOTDIR?e2:0),"unexpected_fd_semantics");
    if(abs>=0)close(abs);
    struct open_how h={.flags=O_PATH|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC};
    f=open2(d,"sub/",&h);
    if(f<0)refused("openat2_basic",errno,"native_or_emulated_unavailable");
    else {struct stat o,n;int ok=fstat(f,&o)==0&&stat(childdir,&n)==0&&S_ISDIR(o.st_mode)&&o.st_dev==n.st_dev&&o.st_ino==n.st_ino;close(f);rec("openat2_basic",ok?"pass":"fail",0,"fd_identity");}
    h.resolve=RESOLVE_BENEATH;
    f=open2(d,"sub/",&h);
    if(f<0)refused("openat2_beneath",errno,"scoped_operation_unavailable");
    else {
        close(f);int p=open2(d,"../",&h);int pe=errno;if(p>=0)close(p);
        int a=open2(d,childdir,&h);int ae=errno;if(a>=0)close(a);
        int s=open2(d,"abslink/",&h);int se=errno;if(s>=0)close(s);
        rec("openat2_beneath",(p<0&&pe==EXDEV&&a<0&&ae==EXDEV&&s<0&&se==EXDEV)?"pass":"fail",
            p<0&&pe!=EXDEV?pe:(a<0&&ae!=EXDEV?ae:(s<0&&se!=EXDEV?se:0)),"relative_success_parent_absolute_symlink_refused");
    }
}
static void test_link(void){
    if(link(file,linkname)<0){int e=errno;refused("hardlink_identity_delete",e,"link_failed");rec("hardlink_nofollow","not_run",e,"link_prerequisite");return;}
    struct stat a,b;int ok=stat(file,&a)==0&&stat(linkname,&b)==0&&a.st_dev==b.st_dev&&a.st_ino==b.st_ino&&a.st_nlink>=2&&b.st_nlink>=2;
    int identity_error=0;
    int n=open(linkname,O_RDONLY|O_NOFOLLOW|O_CLOEXEC);int e=errno;
    if(n<0)rec("hardlink_nofollow","fail",e,"logical_regular_file_open_nofollow");
    else{int good=samebytes(n);close(n);rec("hardlink_nofollow",good?"pass":"fail",0,"logical_regular_file_data");}
    if(unlink(file)!=0){ok=0;identity_error=errno;}
    int fd=open(linkname,O_RDONLY);if(fd<0)identity_error=errno;
    ok=ok&&samebytes(fd);if(fd>=0)close(fd);
    rec("hardlink_identity_delete",ok?"pass":"fail",identity_error,"same_inode_nlink_and_surviving_destination");
}
static void test_tmpfile(void){
    int fd=open(base,O_TMPFILE|O_RDWR|O_CLOEXEC,0600);
    if(fd<0){int e=errno;refused("tmpfile_io",e,"anonymous_file_unavailable");rec("tmpfile_publish","not_run",e,"tmpfile_prerequisite");return;}
    if(write(fd,"payload",7)!=7||lseek(fd,0,SEEK_SET)!=0||!samebytes(fd)){rec("tmpfile_io","fail",errno,"anonymous_io");close(fd);rec("tmpfile_publish","not_run",0,"tmpfile_prerequisite");return;}
    rec("tmpfile_io","pass",0,"anonymous_io");
    errno=0;int r=linkat(fd,"",AT_FDCWD,published,AT_EMPTY_PATH);int e=errno;
    if(r<0)rec("tmpfile_publish",(unavailable(e)||e==ENOENT)?"unavailable":"fail",e,"at_empty_path_native_or_emulated_refusal");
    else {int out=open(published,O_RDONLY);int ok=samebytes(out);if(out>=0)close(out);rec("tmpfile_publish",ok?"pass":"fail",0,"published_file_bytes");}
    close(fd);
}
static socklen_t addr(struct sockaddr_un*u,const char*p){memset(u,0,sizeof(*u));u->sun_family=AF_UNIX;size_t n=strlen(p);if(n>=sizeof(u->sun_path))_exit(2);memcpy(u->sun_path,p,n+1);return (socklen_t)(offsetof(struct sockaddr_un,sun_path)+n+1);}
static int pathmatch(const struct sockaddr_un*u,socklen_t n,const char*p){size_t len=strlen(p);return n>=offsetof(struct sockaddr_un,sun_path)+len+1&&u->sun_family==AF_UNIX&&!memcmp(u->sun_path,p,len+1);}
static void test_unix(void){
    int a=socket(AF_UNIX,SOCK_DGRAM|SOCK_CLOEXEC,0),b=socket(AF_UNIX,SOCK_DGRAM|SOCK_CLOEXEC,0);
    if(a<0||b<0){int e=errno;refused("unix_name_readback",e,"socket_unavailable");rec("unix_datagram","not_run",e,"socket_prerequisite");goto out;}
    struct sockaddr_un aa,bb,ret; socklen_t an=addr(&aa,socka),bn=addr(&bb,sockb);
    if(bind(a,(struct sockaddr*)&aa,an)!=0||bind(b,(struct sockaddr*)&bb,bn)!=0){int e=errno;refused("unix_name_readback",e,"bind_failed");rec("unix_datagram","not_run",e,"bind_prerequisite");goto out;}
    socklen_t n=sizeof(ret);memset(&ret,0,sizeof(ret));
    int r=getsockname(a,(struct sockaddr*)&ret,&n);
    rec("unix_name_readback",r==0&&pathmatch(&ret,n,socka)?"pass":"fail",r<0?errno:0,"guest_path_expected");
    struct timeval tv={.tv_sec=0,.tv_usec=300000};
    if(setsockopt(b,SOL_SOCKET,SO_RCVTIMEO,&tv,sizeof(tv))!=0){rec("unix_datagram","fail",errno,"receive_timeout_setup");goto out;}
    if(sendto(a,"hi",2,0,(struct sockaddr*)&bb,bn)!=2){int e=errno;refused("unix_datagram",e,"sendto_path");goto out;}
    char data[4]={0};n=sizeof(ret);memset(&ret,0,sizeof(ret));ssize_t z=recvfrom(b,data,sizeof(data),0,(struct sockaddr*)&ret,&n);
    rec("unix_datagram",z==2&&!memcmp(data,"hi",2)&&pathmatch(&ret,n,socka)?"pass":"fail",z<0?errno:0,"payload_and_sender_guest_path");
out:
    if(a>=0)close(a);
    if(b>=0)close(b);
}
static int makefile(const char*p){
    int fd=open(p,O_CREAT|O_EXCL|O_WRONLY,0600);if(fd<0)return 0;
    int ok=write(fd,"payload",7)==7&&fsync(fd)==0;int saved=errno;if(close(fd)!=0)ok=0;if(!ok&&saved)errno=saved;return ok;
}
static void test_workspace(void){
    const char *sentinel=AGCLIO_TEST_BIND "/common_workspace_identity";
    const char *stage=AGCLIO_TEST_BIND "/common_stage",*stage2=AGCLIO_TEST_BIND "/common_stage2",*current=AGCLIO_TEST_BIND "/common_current";
    const char *source=AGCLIO_TEST_BIND "/common_source",*dest=AGCLIO_TEST_BIND "/common_dest";
    int fd=open(sentinel,O_RDONLY);
    int mounted=samebytes(fd);int e=fd<0?errno:0;if(fd>=0)close(fd);
    if(!mounted){rec("workspace_publish","not_run",e,"host_mount_identity_missing");rec("workspace_link_dest_first","not_run",e,"host_mount_identity_missing");return;}
    if(!makefile(stage)||!makefile(stage2)){rec("workspace_publish","fail",errno,"stage_creation");}
    else if(link(stage,current)!=0){refused("workspace_publish",errno,"exclusive_publish_link");}
    else{
        struct stat st;
        int ok=lstat(current,&st)==0&&S_ISREG(st.st_mode);
        int wd=open(AGCLIO_TEST_BIND "",O_RDONLY|O_DIRECTORY|O_CLOEXEC);
        if(wd<0||fsync(wd)!=0)ok=0;
        if(wd>=0)close(wd);
        int r=link(stage2,current), collision=errno;ok=ok&&r<0&&collision==EEXIST;
        if(unlink(stage)!=0)ok=0;
        fd=open(current,O_RDONLY|O_NOFOLLOW);int pe=fd<0?errno:0;ok=ok&&samebytes(fd);if(fd>=0)close(fd);
        rec("workspace_publish",ok?"pass":"fail",pe,"exclusive_collision_regular_destination_source_removed");
    }
    unlink(stage);unlink(stage2);
    // Leave current for host-side regular-file/bytes validation. This mount is
    // a fresh disposable app-owned workspace for this engine only.
    if(!makefile(source)){rec("workspace_link_dest_first","fail",errno,"source_creation");}
    else if(link(source,dest)!=0){refused("workspace_link_dest_first",errno,"same_workspace_link");}
    else{
        int ok=unlink(dest)==0;int er=ok?0:errno;
        fd=open(source,O_RDONLY);if(fd<0)er=errno;ok=ok&&samebytes(fd);if(fd>=0)close(fd);
        rec("workspace_link_dest_first",ok?"pass":"fail",er,"destination_removed_original_source_survives");
    }
    unlink(source);unlink(dest);
}
static void test_shm(void){
    int id=shmget(IPC_PRIVATE,4096,IPC_CREAT|0600);
    if(id<0){refused("sysv_shm",errno,"kernel_or_emulation_unavailable");return;}
    unsigned char *p=shmat(id,NULL,0);
    if(p==(void*)-1){int e=errno;shmctl(id,IPC_RMID,NULL);refused("sysv_shm",e,"attach_failed");return;}
    p[0]=0x5a;int r=shmctl(id,IPC_RMID,NULL);int ok=r==0&&p[0]==0x5a&&shmdt(p)==0;
    rec("sysv_shm",ok?"pass":"fail",ok?0:errno,"attach_write_remove_read_detach");
}
int main(void){
    makepath(file,sizeof(file),"file");makepath(childdir,sizeof(childdir),"sub");makepath(linkname,sizeof(linkname),"hardlink");makepath(abslink,sizeof(abslink),"abslink");
    makepath(unicode,sizeof(unicode),"中文-Ω");makepath(renamed,sizeof(renamed),"改名");makepath(socka,sizeof(socka),"a.sock");makepath(sockb,sizeof(sockb),"b.sock");makepath(published,sizeof(published),"published");
    if(mkdir(base,0700)!=0||mkdir(childdir,0700)!=0){perror("setup");return 2;}
    int fd=open(file,O_CREAT|O_EXCL|O_WRONLY,0600);if(fd<0||write(fd,"payload",7)!=7||close(fd)!=0||symlink(childdir,abslink)!=0)return 2;
    int d=open(base,O_PATH|O_DIRECTORY|O_CLOEXEC);if(d<0)return 2;
    test_dirfd(d);close(d);
    fd=open(unicode,O_CREAT|O_EXCL|O_WRONLY,0600);int uok=fd>=0&&write(fd,"payload",7)==7;if(fd>=0)close(fd);
    uok=uok&&rename(unicode,renamed)==0;fd=open(renamed,O_RDONLY);uok=uok&&samebytes(fd);if(fd>=0)close(fd);rec("unicode_path",uok?"pass":"fail",uok?0:errno,"create_rename_read");
    test_link();test_tmpfile();test_unix();test_workspace();
    // Last, isolate SysV: a broken emulated shmat must not erase other results.
    pid_t p=fork();if(p==0){test_shm();_exit(0);}int st=0;
    if(p<0)rec("sysv_shm","not_run",errno,"fork_failed");
    else if(waitpid(p,&st,0)!=p||!WIFEXITED(st)||WEXITSTATUS(st)!=0)rec("sysv_shm","fail",0,"child_failed_or_signaled");
    unlink(file);unlink(linkname);unlink(abslink);unlink(unicode);unlink(renamed);unlink(socka);unlink(sockb);unlink(published);rmdir(childdir);rmdir(base);
    puts("COMMON_COMPAT_DONE");return 0;
}
