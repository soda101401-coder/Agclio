/*
 * Host-side ownership regression for the JNI entry point. From repository root:
 *   cc -D_GNU_SOURCE -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
 *     native/termux-jni/tests/jni_ownership_fixture.c -o /tmp/jni-ownership
 *   /tmp/jni-ownership
 * Real PTY setup, fake fork/JNI/allocators; no Android or subprocess is launched.
 */
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef struct { const char *text; int fail; } TestString;
typedef struct { jsize length; jobject values[4]; jint pid; } TestArray;
static int allocations, incorrect_release, outstanding_refs, pending, forks, fail_strdup;

static void *count_malloc(size_t size) {
    void *ptr=malloc(size); if (ptr) allocations++; return ptr;
}
static void *count_calloc(size_t n,size_t size) {
    void *ptr=calloc(n,size); if (ptr) allocations++; return ptr;
}
static char *count_strdup(const char *value) {
    if (fail_strdup) return NULL;
    char *ptr=strdup(value); if (ptr) allocations++; return ptr;
}
static void count_free(void *ptr) { if(ptr) { allocations--; free(ptr); } }
static pid_t fixture_fork(void) { forks++; return 12345; }

#define malloc count_malloc
#define calloc count_calloc
#define strdup count_strdup
#define free count_free
#define fork fixture_fork
#include "../termux.c"
#undef malloc
#undef calloc
#undef strdup
#undef free
#undef fork

static jsize JNICALL array_length(JNIEnv *env, jarray ar) { (void)env; return ((TestArray*)ar)->length; }
static jobject JNICALL object_at(JNIEnv *env, jobjectArray ar, jsize i) {
    (void)env; jobject ref=((TestArray*)ar)->values[i]; if(ref) outstanding_refs++; return ref;
}
static const char * JNICALL utf_chars(JNIEnv *env,jstring str,jboolean *copy) {
    (void)env;(void)copy;
    if (!str || ((TestString*)str)->fail) { pending=1;return NULL; }
    return ((TestString*)str)->text;
}
static void JNICALL release_utf(JNIEnv *env,jstring str,const char *p) {
    (void)env; if (!str || ((TestString*)str)->text!=p) incorrect_release++;
}
static void JNICALL delete_ref(JNIEnv *env,jobject obj) { (void)env;(void)obj;outstanding_refs--; }
static jboolean JNICALL has_exception(JNIEnv *env) { (void)env;return pending?JNI_TRUE:JNI_FALSE; }
static jclass JNICALL find_class(JNIEnv *env,const char *name) {
    (void)env;(void)name;outstanding_refs++;return (jclass)(void*)1;
}
static jint JNICALL throw_new(JNIEnv *env,jclass klass,const char *message) {
    (void)env;(void)klass;(void)message;pending=1;return JNI_OK;
}
static void * JNICALL critical(JNIEnv *env,jarray ar,jboolean *copy) {
    (void)env;(void)copy;return &((TestArray*)ar)->pid;
}
static void JNICALL release_critical(JNIEnv *env,jarray ar,void *p,jint mode) { (void)env;(void)ar;(void)p;(void)mode; }
static void JNICALL set_int_region(JNIEnv *env,jintArray ar,jsize start,jsize len,const jint *data) {
    (void)env; if(start==0&&len==1&&((TestArray*)ar)->length>0) ((TestArray*)ar)->pid=*data; else pending=1;
}
static const struct JNINativeInterface_ functions={
    .GetArrayLength=array_length,.GetObjectArrayElement=object_at,
    .GetStringUTFChars=utf_chars,.ReleaseStringUTFChars=release_utf,
    .DeleteLocalRef=delete_ref,.ExceptionCheck=has_exception,.FindClass=find_class,
    .ThrowNew=throw_new,.GetPrimitiveArrayCritical=critical,
    .ReleasePrimitiveArrayCritical=release_critical,.SetIntArrayRegion=set_int_region,
};
static int invoke(TestString *cmd, TestString *cwd, TestArray *args, TestArray *env, TestArray *pid) {
    JNIEnv iface=&functions;
    int fd=Java_com_termux_terminal_JNI_createSubprocess(&iface,NULL,(jstring)cmd,(jstring)cwd,
            (jobjectArray)args,(jobjectArray)env,(jintArray)pid,24,80,10,20);
    if (fd>=0) close(fd);
    return fd;
}
static void reset(void) { allocations=incorrect_release=outstanding_refs=pending=forks=fail_strdup=0; }

int main(void) {
    TestString cmd={"/bin/sh",0}, cwd={"/tmp",0}, arg={"-c",0}, broken={"broken",1}, var={"PATH=/bin",0};
    TestArray args={2,{(jobject)&cmd,(jobject)&arg},0}, env={1,{(jobject)&var},0}, pid={1,{NULL},0};
    int defects=0;
    reset();int ok=invoke(&cmd,&cwd,&args,&env,&pid);
    if(ok<0 || pending || pid.pid!=12345 || allocations || incorrect_release || outstanding_refs){
        fprintf(stderr,"normal ownership: fd=%d pid=%d pending=%d allocated=%d wrong_release=%d refs=%d\n",ok,pid.pid,pending,allocations,incorrect_release,outstanding_refs);defects++;
    }
    reset();args.values[1]=(jobject)&broken;
    if(invoke(&cmd,&cwd,&args,&env,&pid)>=0||!pending||allocations||outstanding_refs||forks){
        fprintf(stderr,"argv failure cleanup: allocated=%d refs=%d forks=%d\n",allocations,outstanding_refs,forks);defects++;
    }
    reset();args.values[1]=(jobject)&arg;env.values[0]=(jobject)&broken;
    if(invoke(&cmd,&cwd,&args,&env,&pid)>=0||!pending||allocations||outstanding_refs||forks){
        fprintf(stderr,"environment failure cleanup: allocated=%d refs=%d forks=%d\n",allocations,outstanding_refs,forks);defects++;
    }
    reset();env.values[0]=(jobject)&var;fail_strdup=1;
    if(invoke(&cmd,&cwd,&args,&env,&pid)>=0||!pending||allocations||outstanding_refs||forks){
        fprintf(stderr,"strdup failure cleanup: allocated=%d refs=%d forks=%d\n",allocations,outstanding_refs,forks);defects++;
    }
    reset();pid.length=0;
    if(invoke(&cmd,&cwd,&args,&env,&pid)>=0||!pending||allocations||outstanding_refs||forks){
        fprintf(stderr,"invalid pid array admitted subprocess: allocated=%d refs=%d forks=%d\n",allocations,outstanding_refs,forks);defects++;
    }
    if(defects)return 1;
    puts("JNI ownership and failure cleanup OK (5 cases)");
    return 0;
}
