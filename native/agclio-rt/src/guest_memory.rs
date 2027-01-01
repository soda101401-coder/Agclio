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


// The successful exec commit already has its real async signal mask held
// and the kernel has confirmed exclusive mm. No guest instruction or fork
// can intervene between the actual self PID and this kernel copy.
// SAFETY: call only within that existing commit scope.
pub(crate) unsafe fn read_exact_exec_masked(ptr:usize,out:&mut [u8])->Result<(),isize>{
    if out.is_empty(){return Ok(());}
    if ptr==0||ptr.checked_add(out.len()).is_none(){return Err(-EFAULT);}
    let local=Iovec{base:out.as_mut_ptr() as usize,len:out.len()};
    let remote=Iovec{base:ptr,len:out.len()};
    let n=transfer(self_pid()?,SYS_PROCESS_VM_READV,&local,&[remote])?;
    if n!=out.len(){Err(-EFAULT)}else{Ok(())}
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

// exec input vectors are copied only at the guest exec boundary. The caller
// supplies scratch in its freshly allocated, disjoint new stack; keep one
// signal-mask/PID scope for both argv and env and batch short strings.
pub(crate) struct ExecReader { pid:usize, new_stack:(usize,usize) }

pub(crate) fn with_exec_reader<T>(new_stack:(usize,usize),f:impl FnOnce(&ExecReader)->Result<T,isize>)->Result<T,isize>{
    with_self(|pid| f(&ExecReader{pid,new_stack}))
}

const EXEC_BATCH:usize=16;
const EXEC_CHUNK:usize=256;
const EXEC_SHORT_BYTES:usize=EXEC_BATCH*EXEC_CHUNK;
const EXEC_E2BIG:isize=crate::sys::E2BIG;

impl ExecReader {
    fn read(&self,dst:&mut [u8],remote:&[Iovec])->Result<usize,isize>{
        // The new stack did not exist at the guest syscall boundary. Do not
        // make a formerly invalid guest pointer valid by mapping it ourselves.
        for r in remote{
            let end=r.base.checked_add(r.len).ok_or(-EFAULT)?;
            if self.new_stack.0<end && r.base<self.new_stack.1{return Err(-EFAULT);}
        }
        let local=Iovec{base:dst.as_mut_ptr() as usize,len:dst.len()};
        transfer(self.pid,SYS_PROCESS_VM_READV,&local,remote)
    }

    // Existing prefix was copied by the batch syscall; continue by page,
    // never reading guest memory twice or speculatively dereferencing one.
    fn finish_string(&self,ptr:usize,prefix:&[u8],page:usize,buf:&mut [u8])->Result<(usize,usize),isize>{
        let mut off=prefix.len();
        if off>=buf.len(){return Err(-EXEC_E2BIG);}
        buf[..off].copy_from_slice(prefix);
        loop{
            if off==buf.len(){return Err(-EXEC_E2BIG);}
            let addr=ptr.checked_add(off).ok_or(-EFAULT)?;
            let want=(buf.len()-off).min(page-(addr&(page-1)));
            let end=addr.checked_add(want).ok_or(-EFAULT)?;
            // Also exclude any rare, newly allocated large-page scratch.
            let local=buf.as_ptr() as usize;
            if local<end && addr<local+buf.len(){return Err(-EFAULT);}
            let n=self.read(&mut buf[off..off+want],&[Iovec{base:addr,len:want}])?;
            if n>want{return Err(-EFAULT);}
            if let Some(end)=buf[off..off+n].iter().position(|&b|b==0){
                // Return amount actually copied too, so caller clears even
                // bytes read past the terminator within the readable page.
                return Ok((off+end,off+n));
            }
            if n<want{return Err(-EFAULT);}
            off+=n;
        }
    }

    fn long_string(&self,ptr:usize,prefix:&[u8],page:usize,max:usize,scratch:&mut [u8],
        on_arg:&mut impl FnMut(&[u8])->Result<(),isize>)->Result<(),isize>{
        let cap=max.min(scratch.len());
        match self.finish_string(ptr,prefix,page,&mut scratch[..cap]){
            Ok((len,written))=>{
                let r=on_arg(&scratch[..len]);
                scratch[..written].fill(0);
                return r;
            }
            Err(e) if e==-EXEC_E2BIG && cap<max=>{}
            Err(e)=>return Err(e),
        }
        // Only a large-page host with an argument exceeding the existing
        // reserve requires this mapping. Continue from the bytes already
        // copied; preserve the native 32-page string limit on 16 KiB hosts.
        let tmp=unsafe{syscall6(crate::sys::SYS_MMAP,0,max,
            crate::sys::PROT_READ|crate::sys::PROT_WRITE,
            crate::sys::MAP_PRIVATE|crate::sys::MAP_ANONYMOUS,usize::MAX,0)};
        if tmp<0{return Err(tmp);}
        let buf=unsafe{core::slice::from_raw_parts_mut(tmp as *mut u8,max)};
        let res=self.finish_string(ptr,&scratch[..cap],page,buf).and_then(|(n,_)|on_arg(&buf[..n]));
        scratch[..cap].fill(0);
        let _=unsafe{crate::sys::syscall2(crate::sys::SYS_MUNMAP,tmp as usize,max)};
        res
    }

    /// Calls on_arg exactly once per non-null vector element, in source order.
    /// NULL vectors are Linux's empty-vector case. A NUL pointer at the last
    /// readable word of a page does not cause a spurious next-page EFAULT.
    #[inline(never)]
    pub(crate) fn copy_vector(&self,vec:usize,limit:usize,page:usize,scratch:&mut [u8],
        mut on_arg:impl FnMut(&[u8])->Result<(),isize>)->Result<usize,isize>{
        if vec==0{return Ok(0);}
        if page<4096 || !page.is_power_of_two() || scratch.len()<=EXEC_SHORT_BYTES{return Err(-EFAULT);}
        let max_str=page.checked_mul(32).ok_or(-EXEC_E2BIG)?;
        let (short,long)=scratch.split_at_mut(EXEC_SHORT_BYTES);
        let word=core::mem::size_of::<usize>();
        let mut pos=0usize;
        loop{
            let addr=vec.checked_add(pos.checked_mul(word).ok_or(-EFAULT)?).ok_or(-EFAULT)?;
            // Copy complete words only; an unaligned word crossing a page is
            // a single kernel read and must fully succeed.
            let page_words=((page-(addr&(page-1)))/word).max(1);
            let words=EXEC_BATCH.min(page_words).min(limit.saturating_sub(pos).saturating_add(1));
            let want=words*word;
            let mut ptrs=[0usize;EXEC_BATCH];
            let bytes=unsafe{core::slice::from_raw_parts_mut(ptrs.as_mut_ptr().cast::<u8>(),want)};
            let n=self.read(bytes,&[Iovec{base:addr,len:want}])?;
            if n>want{return Err(-EFAULT);}
            let complete=n/word;
            if complete==0{return Err(-EFAULT);}
            let mut count=0usize;
            while count<complete && ptrs[count]!=0{
                if pos+count>=limit{return Err(-EXEC_E2BIG);}
                count+=1;
            }
            let ended=count<complete;
            if count!=0{
                let mut remote=[const {Iovec{base:0,len:0}};EXEC_BATCH];
                let mut total=0usize;
                for i in 0..count{
                    let address=ptrs[i];
                    let take=EXEC_CHUNK.min(page-(address&(page-1)));
                    address.checked_add(take).ok_or(-EFAULT)?;
                    remote[i]=Iovec{base:address,len:take};
                    total+=take;
                }
                let got=self.read(&mut short[..total],&remote[..count])?;
                if got>total{return Err(-EFAULT);}
                let mut off=0usize;
                for i in 0..count{
                    let take=remote[i].len;
                    let have=got.saturating_sub(off).min(take);
                    if have==0{return Err(-EFAULT);}
                    let prefix=&short[off..off+have];
                    if let Some(len)=prefix.iter().position(|&b|b==0){
                        on_arg(&prefix[..len])?;
                    }else{
                        if have<take{return Err(-EFAULT);}
                        self.long_string(ptrs[i],prefix,page,max_str,long,&mut on_arg)?;
                    }
                    off+=take;
                }
                short[..got].fill(0);
                pos+=count;
            }
            if ended{return Ok(pos);}
            if n<want{return Err(-EFAULT);}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exec_vector_snapshot_batches_and_never_reads_past_vector_terminator() {
        unsafe extern "C" {fn getpagesize()->i32;}
        let page=unsafe{getpagesize()} as usize;
        let short=b"ok\0";
        let mut long=std::vec![b'x';page+17];
        long.push(0);
        let mut ptrs=[short.as_ptr() as usize;20];
        ptrs[18]=long.as_ptr() as usize;
        ptrs[19]=0;
        let mut scratch=std::vec![0u8;320*1024];
        let mut seen=0usize;
        with_exec_reader((0,0),|r|{
            let n=r.copy_vector(ptrs.as_ptr() as usize,19,page,&mut scratch,|s|{
                if seen==18{assert_eq!(s,&long[..long.len()-1]);}
                else{assert_eq!(s,b"ok");}
                seen+=1;
                Ok(())
            })?;
            assert_eq!(n,19);
            Ok(())
        }).unwrap();
        assert_eq!(seen,19);
        assert!(scratch.iter().all(|&b|b==0));

        let invalid=[1usize,0];
        assert_eq!(with_exec_reader((0,0),|r|r.copy_vector(invalid.as_ptr() as usize,2,page,
            &mut scratch,|_|Ok(()))),Err(-EFAULT));
        let mem=unsafe{syscall6(crate::sys::SYS_MMAP,0,2*page,
            crate::sys::PROT_READ|crate::sys::PROT_WRITE,
            crate::sys::MAP_PRIVATE|crate::sys::MAP_ANONYMOUS,usize::MAX,0)};
        assert!(mem>=0);
        assert_eq!(unsafe{crate::sys::syscall3(crate::sys::SYS_MPROTECT,mem as usize+page,page,crate::sys::PROT_NONE)},0);
        let end=(mem as usize+page-2*core::mem::size_of::<usize>()) as *mut usize;
        unsafe{*end=short.as_ptr() as usize;*end.add(1)=0;}
        assert_eq!(with_exec_reader((0,0),|r|r.copy_vector(end as usize,2,page,&mut scratch,
            |s|{assert_eq!(s,b"ok");Ok(())})),Ok(1));
        unsafe{*end.add(1)=short.as_ptr() as usize;}
        assert_eq!(with_exec_reader((0,0),|r|r.copy_vector((unsafe{end.add(1)}) as usize,2,page,
            &mut scratch,|_|Ok(()))),Err(-EFAULT));
        let _=unsafe{crate::sys::syscall2(crate::sys::SYS_MUNMAP,mem as usize,2*page)};
    }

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
