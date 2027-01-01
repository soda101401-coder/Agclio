//! Exec-commit reclamation of RT-created immutable ELF ranges only.
//! Never sweeps arbitrary guest mmap/stack/heap/TLS or changes a filter.

use core::arch::asm;
use core::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use crate::sys::{
    syscall1, syscall2, syscall3, syscall4, KernelSigAction, AT_FDCWD, CLONE_VM,
    O_RDONLY, O_CLOEXEC, SIGSYS, SIG_BLOCK, SIG_SETMASK, SYS_OPENAT, SYS_CLOSE,
    SYS_READ, SYS_MUNMAP, SYS_RT_SIGACTION, SYS_RT_SIGPROCMASK, SYS_SIGALTSTACK,
};

// Linux asm-generic AArch64 syscall (not an Android permission change).
const SYS_UNSHARE: usize = 97;
const MAX_RANGES: usize = 128;
pub type Span = (usize, usize);

#[derive(Clone, Copy)]
pub struct ImageRx {
    pub span: Span,
    pub offset: u64,
    pub dev: u64,
    pub ino: u64,
}
impl ImageRx {
    pub const EMPTY:Self=Self{span:(0,0),offset:0,dev:0,ino:0};
}

#[derive(Clone, Copy)]
struct Ranges {
    spans: [ImageRx; MAX_RANGES],
    count: usize,
}
impl Ranges {
    const fn new() -> Self { Self { spans: [ImageRx::EMPTY;MAX_RANGES], count:0 } }
    fn push(&mut self, span:ImageRx) -> bool {
        if span.span.0 >= span.span.1 || span.ino == 0 { return false; }
        if self.count == MAX_RANGES { return false; }
        self.spans[self.count]=span; self.count+=1; true
    }
    fn as_slice(&self)->&[ImageRx] { &self.spans[..self.count] }
}

// All non-atomic access is confined to a kernel-proven exclusive mm while
// asynchronous signals are blocked. Fork inherits the last image's COW record.
static TRACKED: AtomicBool = AtomicBool::new(false);
// Monotonic superset of guest-installed caught dispositions. Set BEFORE
// the existing kernel sigaction call: concurrent fork can never inherit a
// new handler without its bit; failed/reset actions merely add a false
// positive, checked against the actual kernel disposition at exec commit.
static CAUGHT_SIGNALS:AtomicU64=AtomicU64::new(0);

#[inline(always)]
pub fn note_caught_handler(sig:usize,handler:usize) {
    if sig>0 && sig<=64 && handler>1 && sig!=SIGSYS {
        CAUGHT_SIGNALS.fetch_or(1u64<<(sig-1),Ordering::SeqCst);
    }
}
static mut CURRENT: Ranges = Ranges::new();
static mut RETIRE: Ranges = Ranges::new();
static mut VERIFIED: Ranges = Ranges::new();
static mut RESTORE_MASK: u64 = 0;
static mut COMMIT_ACTIVE: bool = false;

#[inline]
fn contains(a:Span,v:usize)->bool { a.0 <= v && v < a.1 }

fn hex(bytes:&[u8])->Option<usize> {
    if bytes.is_empty() { return None; }
    let mut n=0usize;
    for &b in bytes {
        let v=match b { b'0'..=b'9'=>b-b'0', b'a'..=b'f'=>b-b'a'+10,
            b'A'..=b'F'=>b-b'A'+10, _=>return None };
        n=n.checked_mul(16)?.checked_add(v as usize)?;
    }
    Some(n)
}

// /proc/self/maps backing identity and page offset. No pathname matching.
fn parse_map(line:&[u8])->Option<(ImageRx,bool)> {
    let mut fields=line.split(|&b|b==b' ' || b==b'\t').filter(|b|!b.is_empty());
    let bounds=fields.next()?;
    let dash=bounds.iter().position(|&b|b==b'-')?;
    let lo=hex(&bounds[..dash])?;
    let hi=hex(&bounds[dash+1..])?;
    if hi<=lo {return None;}
    let immutable=fields.next()?==b"r-xp";
    let offset=hex(fields.next()?)? as u64;
    let device=fields.next()?;
    let colon=device.iter().position(|&b|b==b':')?;
    let maj=hex(&device[..colon])? as u64;
    let min=hex(&device[colon+1..])? as u64;
    // Linux stat's encoded dev_t (same major/minor as proc maps).
    let dev=((maj&0xfff)<<8)|((maj&!0xfff)<<32)|(min&0xff)|((min&!0xff)<<12);
    let mut ino=0u64;
    let bytes=fields.next()?;
    if bytes.is_empty(){return None;}
    for &c in bytes {
        if !c.is_ascii_digit(){return None;}
        ino=ino.checked_mul(10)?.checked_add((c-b'0') as u64)?;
    }
    Some((ImageRx{span:(lo,hi),offset,dev,ino},immutable))
}

fn matching_part(old:ImageRx,mapped:ImageRx,immutable:bool)->Option<ImageRx> {
    if !immutable || old.dev!=mapped.dev || old.ino!=mapped.ino {return None;}
    let lo=old.span.0.max(mapped.span.0);
    let hi=old.span.1.min(mapped.span.1);
    if lo>=hi {return None;}
    let off=old.offset.checked_add((lo-old.span.0) as u64)?;
    if mapped.offset.checked_add((lo-mapped.span.0) as u64)?!=off {return None;}
    Some(ImageRx{span:(lo,hi),offset:off,..old})
}

// From the recorded and protected ranges, retire only current private RX
// intersections with exactly the original file identity and backing offset.
// New mappings, holes and permission changes never count as old RX.
fn current_rx(ranges:&Ranges,verified:&mut Ranges)->bool {
    const MAPS:&[u8]=b"/proc/self/maps\0";
    let fd=unsafe { syscall4(SYS_OPENAT,AT_FDCWD as usize,MAPS.as_ptr() as usize,O_RDONLY|O_CLOEXEC,0) };
    if fd<0 {return false;}
    verified.count=0;
    let mut buf=[0u8;2048];
    let mut line=[0u8;128];
    let mut used=0usize;
    let mut complete=true;
    let mut prev_hi=0usize;
    loop {
        let n=unsafe { syscall3(SYS_READ,fd as usize,buf.as_mut_ptr() as usize,buf.len()) };
        if n<0 { complete=false; break; }
        if n==0 { break; }
        for &b in &buf[..n as usize] {
            if b==b'\n' {
                let Some((mapped,immutable))=parse_map(&line[..used]) else {complete=false;break;};
                if mapped.span.0<prev_hi {complete=false;break;}
                prev_hi=mapped.span.1;
                if immutable {
                    for &old in ranges.as_slice() {
                        if let Some(part)=matching_part(old,mapped,immutable) {
                            if !verified.push(part) {complete=false;break;}
                        }
                    }
                }
                if !complete {break;}
                used=0;
            } else if used<line.len() {
                line[used]=b;used+=1;
            }
        }
        if !complete {break;}
    }
    let _=unsafe { syscall1(SYS_CLOSE,fd as usize) };
    if !complete || used!=0 {verified.count=0;return false;}
    true
}

#[repr(C)]
struct AltStack { sp:usize, flags:i32, pad:u32,size:usize }

fn altstack()->Option<Span> {
    let mut ss=AltStack{sp:0,flags:0,pad:0,size:0};
    let r=unsafe { syscall2(SYS_SIGALTSTACK,0,&mut ss as *mut AltStack as usize) };
    if r<0{return None;}
    Some((ss.sp,ss.sp.checked_add(ss.size)?))
}

fn mask_for_commit()->Option<u64> {
    // SIGSYS must remain available for genuinely refused host syscalls.
    let block=!(1u64<<(SIGSYS-1));
    let mut previous=0u64;
    let r=unsafe {syscall4(SYS_RT_SIGPROCMASK,SIG_BLOCK,&block as *const u64 as usize,
        &mut previous as *mut u64 as usize,8)};
    if r<0 {None} else {Some(previous)}
}
fn restore_mask(mask:u64) {
    let m=mask & !(1u64<<(SIGSYS-1));
    let _=unsafe {syscall4(SYS_RT_SIGPROCMASK,SIG_SETMASK,&m as *const u64 as usize,0,8)};
}

// A caught signal handler/restorer in the outgoing executable must not remain
// callable after its pages are unmapped. Reset those dispositions only, while
// preserving SIG_IGN and the RT's own SIGSYS. Query failures retain old pages.
fn disable_retired_handlers(ranges:&Ranges)->bool {
    let mut reset=0u64;
    let mut touched=CAUGHT_SIGNALS.load(Ordering::Acquire);
    while touched!=0 {
        let sig=touched.trailing_zeros() as usize+1;
        touched&=touched-1;
        if sig==9 || sig==19 || sig==SIGSYS {continue;}
        let mut action=KernelSigAction{handler:0,flags:0,restorer:0,mask:0};
        let r=unsafe {syscall4(SYS_RT_SIGACTION,sig,0,&mut action as *mut KernelSigAction as usize,8)};
        if r<0 {return false;}
        if action.handler>1 && ranges.as_slice().iter().any(|&s|
            contains(s.span,action.handler)||contains(s.span,action.restorer)) {
            reset|=1u64<<(sig-1);
        }
    }
    let default=KernelSigAction{handler:0,flags:0,restorer:0,mask:0};
    while reset!=0 {
        let sig=reset.trailing_zeros() as usize+1;
        reset&=reset-1;
        let r=unsafe {syscall4(SYS_RT_SIGACTION,sig,&default as *const KernelSigAction as usize,0,8)};
        if r<0 {return false;}
    }
    true
}

// Split at protected boundaries instead of discarding an entire large old
// executable when a small new ET_EXEC reuses the first page at e.g. 0x400000.
fn subtract_protected(out:&mut Ranges,r:ImageRx,protected:&[Span],main_rx:&[ImageRx],interp_rx:&[ImageRx],alt:Span)->bool {
    let (lo,hi)=r.span;
    let mut cursor=lo;
    while cursor<hi {
        let mut skip=cursor;
        let mut next=hi;
        for &p in protected.iter().chain(main_rx.iter().map(|r| &r.span)).chain(interp_rx.iter().map(|r| &r.span)).chain(core::iter::once(&alt)) {
            if p.0>=p.1 {continue;}
            if p.0<=cursor && cursor<p.1 {skip=skip.max(p.1.min(hi));}
            else if p.0>cursor {next=next.min(p.0);}
        }
        if skip>cursor {cursor=skip;continue;}
        let Some(offset)=r.offset.checked_add((cursor-lo) as u64) else{return false;};
        if !out.push(ImageRx{span:(cursor,next),offset,..r}) {return false;}
        cursor=next;
    }
    true
}

// The initial native kernel exec has no earlier guest and cannot share its
// address space with an older guest. No ownership syscall on cold launch.
pub unsafe fn record_initial(rx:&[ImageRx],interp_rx:&[ImageRx]) {unsafe {
    let current=&mut *(&raw mut CURRENT);
    current.count=0;
    for &r in rx.iter().chain(interp_rx.iter()) {
        if !current.push(r) {TRACKED.store(false,Ordering::Release);return;}
    }
    TRACKED.store(true,Ordering::Release);
}}

/// Begin only AFTER the new image, argv/env and auxv are fully ready.
/// On any inability to prove ownership, preserve existing mappings and keep
/// the ordinary exec route. No alternative syscall or permission fallback.
/// Returns true with the signal mask held iff the commit trampoline must run.
pub unsafe fn prepare(new_rx:&[ImageRx], interp_rx:&[ImageRx], protected:&[Span],page:usize)->bool { unsafe {
    let Some(mask)=mask_for_commit() else {TRACKED.store(false,Ordering::Release);return false;};
    // Linux validates exclusivity across threads *and other CLONE_VM tasks*.
    // A successful call with only CLONE_VM changes no namespace or mm.
    if syscall1(SYS_UNSHARE,CLONE_VM)!=0 {
        TRACKED.store(false,Ordering::Release);
        restore_mask(mask);
        return false;
    }
    let current=&mut *(&raw mut CURRENT);
    let retired=&mut *(&raw mut RETIRE);
    let verified=&mut *(&raw mut VERIFIED);
    retired.count=0;
    verified.count=0;
    let had_previous=TRACKED.load(Ordering::Acquire);
    if had_previous {
        if let Some(alt)=altstack().and_then(|(lo,hi)|Some((lo&!(page-1),hi.checked_add(page-1)?&!(page-1)))) {
            for &r in current.as_slice() {
                if !subtract_protected(retired,r,protected,new_rx,interp_rx,alt) {retired.count=0;break;}
            }
        }
    }
    current.count=0;
    for &r in new_rx.iter().chain(interp_rx.iter()) {
        if !current.push(r) {
            TRACKED.store(false,Ordering::Release);
            retired.count=0;
            restore_mask(mask);
            return false;
        }
    }
    TRACKED.store(true,Ordering::Release);
    if retired.count==0 || !current_rx(retired,verified) || verified.count==0 || !disable_retired_handlers(verified) {
        retired.count=0;
        verified.count=0;
        restore_mask(mask);
        return false;
    }
    RESTORE_MASK=mask;
    COMMIT_ACTIVE=true;
    true
}}

/// Entered on the *new* guest stack, not the SIGSYS frame or outgoing stack.
/// Only immutable executable pages recorded by the outgoing loader are freed.
/// RW image data, old stack, arbitrary application mmap/TLS/heap remain untouched.
#[inline(never)]
pub unsafe extern "C" fn enter(sp:usize,entry:usize)->! { unsafe {
    if COMMIT_ACTIVE {
        let retired=&mut *(&raw mut VERIFIED);
        for r in retired.as_slice() {
            let (lo,hi)=r.span;
            let _=syscall2(SYS_MUNMAP,lo,hi-lo);
        }
        retired.count=0;
        (*(&raw mut RETIRE)).count=0;
        COMMIT_ACTIVE=false;
        restore_mask(RESTORE_MASK);
    }
    asm!("mov sp, x9","mov x0, #0","mov x29, #0","mov x30, #0","br x10",
        in("x9")sp,in("x10")entry,options(noreturn));
}}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn match_only_actual_old_file_segments_except_new_image() {
        let old=ImageRx{span:(0x1000,0x4000),offset:0x1000,dev:0x801,ino:99};
        let (m,x)=parse_map(b"1000-2000 r-xp 00001000 08:01 99 /node").unwrap();
        assert_eq!(m.dev,0x801);
        assert_eq!(matching_part(old,m,x).unwrap().span,(0x1000,0x2000));
        let (m,x)=parse_map(b"2000-3000 rw-p 00002000 08:01 99 /node").unwrap();
        assert!(matching_part(old,m,x).is_none());
        let (m,x)=parse_map(b"2000-3000 r-xp 00002000 08:01 42 /other").unwrap();
        assert!(matching_part(old,m,x).is_none());
        let (m,x)=parse_map(b"2000-3000 r-xp 00005000 08:01 99 /node").unwrap();
        assert!(matching_part(old,m,x).is_none());
        let (m,x)=parse_map(b"3000-4000 r-xp 00003000 08:01 99 /node").unwrap();
        assert_eq!(matching_part(old,m,x).unwrap().span,(0x3000,0x4000));
        let mut remainder=Ranges::new();
        let new=[ImageRx{span:(0x1000,0x2000),..old}];
        assert!(subtract_protected(&mut remainder,old,&[(0x3000,0x3800)],&new,&[],(0,0)));
        assert_eq!(remainder.count,2);
        assert_eq!(remainder.spans[0].span,(0x2000,0x3000));
        assert_eq!(remainder.spans[0].offset,0x2000);
        assert_eq!(remainder.spans[1].span,(0x3800,0x4000));
        assert_eq!(remainder.spans[1].offset,0x3800);
    }
}
