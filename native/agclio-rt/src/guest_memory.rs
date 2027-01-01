//! Experimental kernel-checked self memory transfers. No external PID,
//! no /proc/self/mem or permission alternative. Native refusal propagates.
use crate::sys::{syscall1,syscall4,syscall6,SYS_GETPID,SYS_RT_SIGPROCMASK,SIGSYS,SIG_BLOCK,SIG_SETMASK};
const SYS_PROCESS_VM_READV:usize=270;
const SYS_PROCESS_VM_WRITEV:usize=271;
const EFAULT:isize=14;
const EINTR:isize=4;
const ENAMETOOLONG:isize=36;
#[repr(C)]
struct Iovec {base:usize,len:usize}

fn retry_eintr(mut f:impl FnMut()->isize)->isize {
    loop {let r=f();if r != -EINTR{return r;}}
}
fn self_pid()->Result<usize,isize> {
    let p=unsafe {syscall1(SYS_GETPID,0)};
    if p<0{Err(p)}else{Ok(p as usize)}
}
fn transfer(pid:usize,nr:usize,local:&Iovec,remote:&[Iovec])->Result<usize,isize> {
    let r=retry_eintr(||unsafe {syscall6(nr,pid,local as *const Iovec as usize,1,
        remote.as_ptr() as usize,remote.len(),0)});
    if r<0{Err(r)}else{Ok(r as usize)}
}

// No guest async handler may fork between acquiring our PID and the kernel
// copy. Keep SIGSYS for real outer-filter errors, and restore the exact mask
// on every success/error path. Actual synchronous faults are not swallowed.
fn with_self<T>(f:impl FnOnce(usize)->Result<T,isize>)->Result<T,isize>{
    let blocked=!(1u64<<(SIGSYS-1));
    let mut previous=0u64;
    let r=unsafe{syscall4(SYS_RT_SIGPROCMASK,SIG_BLOCK,&blocked as *const u64 as usize,&mut previous as *mut u64 as usize,8)};
    if r<0{return Err(r);}
    let result=self_pid().and_then(f);
    let r=unsafe{syscall4(SYS_RT_SIGPROCMASK,SIG_SETMASK,&previous as *const u64 as usize,0,8)};
    if r<0 {Err(r)} else {result}
}

pub fn read_exact(ptr:usize,out:&mut [u8])->Result<(),isize>{
    if out.is_empty(){return Ok(());}
    if ptr==0 || ptr.checked_add(out.len()).is_none(){return Err(-EFAULT);}
    let local=Iovec{base:out.as_mut_ptr() as usize,len:out.len()};
    let remote=Iovec{base:ptr,len:out.len()};
    with_self(|pid|{let n=transfer(pid,SYS_PROCESS_VM_READV,&local,&[remote])?;
        if n!=out.len(){Err(-EFAULT)}else{Ok(())}})
}

pub fn write_exact(ptr:usize,bytes:&[u8])->Result<(),isize>{
    if bytes.is_empty(){return Ok(());}
    if ptr==0 || ptr.checked_add(bytes.len()).is_none(){return Err(-EFAULT);}
    let local=Iovec{base:bytes.as_ptr() as usize,len:bytes.len()};
    let remote=Iovec{base:ptr,len:bytes.len()};
    with_self(|pid|{let n=transfer(pid,SYS_PROCESS_VM_WRITEV,&local,&[remote])?;
        if n!=bytes.len(){Err(-EFAULT)}else{Ok(())}})
}

/// Read in 256-byte chunks, splitting the remote iovec at the real page
/// boundary. If the next page is unreadable, a NUL in the successfully
/// transferred first page is sufficient; without a NUL it is EFAULT.
pub fn read_cstr(ptr:usize,out:&mut [u8],page:usize)->Result<usize,isize>{
    if ptr==0{return Err(-EFAULT);}
    if page<4096 || !page.is_power_of_two(){return Err(-EFAULT);}
    with_self(|pid|{
    let mut off=0usize;
    while off<out.len(){
        let addr=ptr.checked_add(off).ok_or(-EFAULT)?;
        let want=(out.len()-off).min(256);
        let first=want.min(page-(addr&(page-1)));
        let next=addr.checked_add(first).ok_or(-EFAULT)?;
        let rv=[Iovec{base:addr,len:first},Iovec{base:next,len:want-first}];
        let lv=Iovec{base:out[off..].as_mut_ptr() as usize,len:want};
        let n=transfer(pid,SYS_PROCESS_VM_READV,&lv,&rv[..if first==want{1}else{2}])?;
        if n>want{return Err(-EFAULT);}
        if let Some(i)=out[off..off+n].iter().position(|&x|x==0){return Ok(off+i);}
        if n<want{return Err(-EFAULT);}
        off+=n;
    }
    Err(-ENAMETOOLONG)
    })
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn mask_restores_pending_handler_fork_on_error_and_shared_mm_uses_own_pid() {
        use core::sync::atomic::{AtomicU32,Ordering};
        use core::ffi::c_void;
        static HIT:AtomicU32=AtomicU32::new(0);
        unsafe extern "C" {
            fn signal(sig:i32,handler:usize)->usize;
            fn raise(sig:i32)->i32;
            fn fork()->i32;
            fn waitpid(pid:i32,status:*mut i32,opts:i32)->i32;
            fn _exit(status:i32)->!;
            fn clone(func:extern "C" fn(*mut c_void)->i32,stack:*mut c_void,flags:i32,arg:*mut c_void,...)->i32;
        }
        extern "C" fn on_signal(_:i32) {unsafe{
            let p=fork();
            if p==0 {
                let b=[0x51u8];
                let mut out=[0u8];
                let ok=read_exact(b.as_ptr() as usize,&mut out).is_ok()&&out==b;
                _exit(if ok{0}else{1});
            }
            let mut status=0;
            if p>0&&waitpid(p,&mut status,0)==p&&status==0{HIT.store(1,Ordering::Release);}
        }}
        extern "C" fn shared(arg:*mut c_void)->i32{
            let parent=arg as usize;
            let b=[0x53u8];
            let mut out=[0u8];
            let ok=with_self(|pid|{
                if pid==parent{return Err(-EFAULT);}
                let local=Iovec{base:out.as_mut_ptr() as usize,len:1};
                let remote=Iovec{base:b.as_ptr() as usize,len:1};
                if transfer(pid,SYS_PROCESS_VM_READV,&local,&[remote])?!=1{return Err(-EFAULT);}
                Ok(())
            }).is_ok()&&out==b;
            if ok{0}else{1}
        }
        HIT.store(0,Ordering::Release);
        let old=unsafe{signal(10,on_signal as *const () as usize)};
        assert_ne!(old,usize::MAX);
        let err:Result<(),isize>=with_self(|_|{
            assert_eq!(unsafe{raise(10)},0);
            assert_eq!(HIT.load(Ordering::Acquire),0);
            Err(-EFAULT)
        });
        let delivered=HIT.load(Ordering::Acquire);
        let _=unsafe{signal(10,old)};
        assert_eq!(err,Err(-EFAULT));
        assert_eq!(delivered,1);
        let parent=self_pid().unwrap();
        let len=1024*1024;
        let stack=unsafe{syscall6(crate::sys::SYS_MMAP,0,len,crate::sys::PROT_READ|crate::sys::PROT_WRITE,
            crate::sys::MAP_PRIVATE|crate::sys::MAP_ANONYMOUS,usize::MAX,0)};
        assert!(stack>=0);
        let p=unsafe{clone(shared,(stack as usize+len) as *mut c_void,(crate::sys::CLONE_VM as i32)|17,parent as *mut c_void)};
        let mut status=0;
        let ok=p>0&&unsafe{waitpid(p,&mut status,0)}==p&&status==0;
        let _=unsafe{crate::sys::syscall2(crate::sys::SYS_MUNMAP,stack as usize,len)};
        assert!(ok);
    }

    #[test]
    fn retries_only_eintr() {
        let mut calls=0;
        assert_eq!(retry_eintr(||{calls+=1;if calls==1{-EINTR}else{-EFAULT}}),-EFAULT);
        assert_eq!(calls,2);
        let mut calls=0;
        assert_eq!(retry_eintr(||{calls+=1;-1}),-1);
        assert_eq!(calls,1);
    }
}
