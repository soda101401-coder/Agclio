#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static void dest(char *out,size_t n,const char *base,const char *name){
    if(snprintf(out,n,"%s/%s",base,name)<0||strlen(out)>=n-1)exit(64);
}
static int errlink(int fd,const char *name,int flags){
    errno=0;
    if(linkat(fd,"",AT_FDCWD,name,flags)==0)return 0;
    return errno;
}
static int tmpfd(const char *dir,int extra){
    return open(dir,O_TMPFILE|O_RDWR|O_CLOEXEC|extra,0600);
}
int main(int argc,char **argv){
    if(argc!=4)return 64;
    const char *base=argv[1],*foreign=argv[2],*mode=argv[3];
    int guest=strcmp(mode,"native")!=0,forced=!strcmp(mode,"forced"),rc=0;
    char pub[4096],cross[4096],excl[4096],bad[4096];
    dest(pub,sizeof(pub),base,"agclio-rt-tmpfile-publish");
    dest(cross,sizeof(cross),foreign,"agclio-rt-tmpfile-cross");
    dest(excl,sizeof(excl),base,"agclio-rt-tmpfile-excl");
    dest(bad,sizeof(bad),base,"agclio-rt-tmpfile-invalid");
    unlink(pub);unlink(cross);unlink(excl);unlink(bad);
    int fd=tmpfd(base,0);
    if(fd<0){printf("TMPFILE_OPEN_ERRNO=%d\n",errno);return 1;}
    int fl=fcntl(fd,F_GETFL);struct stat before,after,named;
    if(fl<0||fstat(fd,&before)<0||before.st_nlink!=0||write(fd,"abc",3)!=3)return 2;
    int is_tmp=(fl&(O_TMPFILE&~O_DIRECTORY))!=0;
    printf("TMPFILE_REAL_FLAG=%d\n",is_tmp);
    if(is_tmp==forced)rc=1;
    int duplicate=dup(fd);
    if(duplicate<0)return 3;
    close(fd);fd=duplicate;
    int bad_flags=errlink(fd,bad,AT_EMPTY_PATH|0x40000000);
    int invalid_fd=errlink(-1,bad,AT_EMPTY_PATH);
    printf("TMPFILE_BAD_FLAGS_ERRNO=%d\nTMPFILE_BAD_FD_ERRNO=%d\n",bad_flags,invalid_fd);
    if(bad_flags==0||invalid_fd==0||access(bad,F_OK)==0)rc=1;
    if(guest){
        int cross_errno=errlink(fd,cross,AT_EMPTY_PATH);
        printf("TMPFILE_CROSS_ERRNO=%d\n",cross_errno);
        if(cross_errno!=EXDEV||access(cross,F_OK)==0)rc=1;
    }
    int e=errlink(fd,pub,AT_EMPTY_PATH);
    printf("TMPFILE_PUBLISH_ERRNO=%d\n",e);
    if(e==0){
        int out=open(pub,O_RDONLY|O_CLOEXEC);char buf[4]={0};
        int ok=out>=0&&fstat(fd,&after)==0&&fstat(out,&named)==0&&
            before.st_dev==named.st_dev&&before.st_ino==named.st_ino&&
            after.st_ino==named.st_ino&&after.st_nlink==1&&named.st_nlink==1&&
            pwrite(fd,"xyz",3,0)==3&&read(out,buf,3)==3&&!memcmp(buf,"xyz",3);
        if(out>=0)close(out);
        printf("TMPFILE_INODE_IDENTITY=%d\n",ok);if(!ok||forced)rc=1;
        int second=tmpfd(base,0);
        if(second<0)return 4;
        int collision=errlink(second,pub,AT_EMPTY_PATH);
        printf("TMPFILE_COLLISION_ERRNO=%d\n",collision);
        if(collision!=EEXIST)rc=1;
        close(second);
    }else{
        if(access(pub,F_OK)==0||pwrite(fd,"xyz",3,0)!=3)rc=1;
        printf("TMPFILE_INODE_IDENTITY=unavailable\n");
    }
    close(fd);
    int no=tmpfd(base,O_EXCL);
    if(no<0)return 5;
    int x=errlink(no,excl,AT_EMPTY_PATH);
    printf("TMPFILE_EXCL_ERRNO=%d\n",x);
    if(x==0||access(excl,F_OK)==0)rc=1;
    close(no);
    unlink(pub);unlink(cross);unlink(excl);unlink(bad);
    printf("TMPFILE_FIXTURE_%s\n",rc?"FAIL":"PASS");
    return rc;
}
