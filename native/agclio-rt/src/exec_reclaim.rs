//! Exec-commit retirement. Keep the strict immutable RX fallback; an exclusive
//! successful exec may additionally retire the complement of the monitor floor
//! and incoming image when kernel pointer-bearing state is accounted for.

use core::arch::asm;
use core::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use crate::sys::{
    syscall1, syscall2, syscall3, syscall4, KernelSigAction, AT_FDCWD, CLONE_VM,
    O_RDONLY, O_CLOEXEC, SIGSYS, SIG_BLOCK, SIG_SETMASK, SYS_OPENAT, SYS_CLOSE,
    SYS_GETPID, SYS_READ, SYS_MUNMAP, SYS_RT_SIGACTION, SYS_RT_SIGPROCMASK, SYS_SIGALTSTACK,
};

// Linux asm-generic AArch64 syscall (not an Android permission change).
const SYS_UNSHARE: usize = 97;
const SYS_SET_TID_ADDRESS:usize=96;
pub const SYS_SET_ROBUST_LIST:usize=99;
const SYS_GET_ROBUST_LIST:usize=100;
pub const SYS_TIMER_CREATE:usize=107;
pub const SYS_RSEQ:usize=293;
const SYS_BRK:usize=214;
const EINVAL:isize=22;
const RSEQ_UNREGISTER:usize=1;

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

const MAX_SWEEP_SPANS:usize=2048;
struct SpanTable { spans:[Span;MAX_SWEEP_SPANS], count:usize }
impl SpanTable {
    const fn new()->Self{Self{spans:[(0,0);MAX_SWEEP_SPANS],count:0}}
    fn as_slice(&self)->&[Span]{&self.spans[..self.count]}
    fn push(&mut self, s:Span)->bool{
        if s.1<=s.0{return true;}
        if self.count>0 && self.spans[self.count-1].1==s.0 {
            self.spans[self.count-1].1=s.1;return true;
        }
        if self.count==MAX_SWEEP_SPANS{return false;}
        self.spans[self.count]=s;self.count+=1;true
    }
}
static mut FLOOR:SpanTable=SpanTable::new();
static FLOOR_READY:AtomicBool=AtomicBool::new(false);
static mut SWEEP:SpanTable=SpanTable::new();
static mut SWEEP_ACTIVE:bool=false;
static mut BRK_ZERO:usize=0;
static mut RESET_BRK:usize=0;

// Only registration syscalls, never mmap/brk/path hot calls. Survives private
// fork without relying on recycled TIDs. A lost/partially published record
// disarms broad reclaim, not execution. Legacy RX retirement remains available.
const MAX_RSEQ_TUPLES:usize=128;
struct RseqTuple { area:AtomicUsize, shape:AtomicU64, tp:AtomicUsize }
impl RseqTuple{const fn new()->Self{Self{area:AtomicUsize::new(0),shape:AtomicU64::new(0),tp:AtomicUsize::new(0)}}}
static RSEQ_TUPLES:[RseqTuple;MAX_RSEQ_TUPLES]=[const{RseqTuple::new()};MAX_RSEQ_TUPLES];
static RSEQ_LOST:AtomicBool=AtomicBool::new(false);
static LIFECYCLE_INFLIGHT:AtomicUsize=AtomicUsize::new(0);
// PID of the process that called timer_create (0 = none, -1 = unknown/sticky).
// POSIX timers are not inherited across fork(2), so a child with a new PID is
// not poisoned by the parent's timers.
static TIMER_PID:AtomicI32=AtomicI32::new(0);

// On kernels/sandboxes where SYS_GET_ROBUST_LIST is denied (e.g. Android
// Zygote outer seccomp returns -ENOSYS), probe once at startup and fall back
// to tracking SYS_SET_ROBUST_LIST per guest tpidr_el0.
const MAX_ROBUST_TUPLES:usize=256;
struct RobustTuple { tp_key:AtomicUsize, head:AtomicUsize, len:AtomicUsize }
impl RobustTuple{const fn new()->Self{Self{tp_key:AtomicUsize::new(0),head:AtomicUsize::new(0),len:AtomicUsize::new(0)}}}
static ROBUST_GET_SUPPORTED:AtomicBool=AtomicBool::new(true);
static ROBUST_TUPLES:[RobustTuple;MAX_ROBUST_TUPLES]=[const{RobustTuple::new()};MAX_ROBUST_TUPLES];
static ROBUST_LOST:AtomicBool=AtomicBool::new(false);
static LAST_SWEEP_FAIL_REASON:AtomicU32=AtomicU32::new(0);

#[inline(never)]
fn current_tpidr_el0()->usize{
    #[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
    unsafe {
        let tp:usize;
        asm!("mrs {}, tpidr_el0", out(reg) tp, options(nomem, nostack, preserves_flags));
        tp
    }
    #[cfg(not(all(target_arch = "aarch64", feature = "freestanding-aarch64")))]
    { 0 }
}

#[inline]
fn encode_tp_key(tp:usize)->Option<usize>{
    if tp>=usize::MAX-1{None}else{Some(tp+2)}
}

/// Probe once at startup (after SIGSYS handler install, before seccomp filter)
/// whether SYS_GET_ROBUST_LIST is permitted by the host kernel/sandbox.
#[inline(never)]
pub unsafe fn probe_robust_list_query()->bool{unsafe{
    let mut head=0usize;let mut len=0usize;
    let r=syscall3(SYS_GET_ROBUST_LIST,0,&mut head as *mut usize as usize,&mut len as *mut usize as usize);
    let ok=r>=0;
    ROBUST_GET_SUPPORTED.store(ok,Ordering::Release);
    ok
}}

#[inline]
pub fn robust_get_supported()->bool{
    ROBUST_GET_SUPPORTED.load(Ordering::Acquire)
}

#[inline(never)]
pub fn note_robust_list(head:usize,len:usize){
    note_robust_list_for_tp(current_tpidr_el0(),head,len);
}

fn note_robust_list_for_tp(tp:usize,head:usize,len:usize){
    let Some(key)=encode_tp_key(tp) else {ROBUST_LOST.store(true,Ordering::Release);return;};
    // First try updating an existing entry for this thread's tpidr_el0 in place.
    for e in &ROBUST_TUPLES {
        if e.tp_key.load(Ordering::Acquire)==key {
            if e.tp_key.compare_exchange(key,1,Ordering::AcqRel,Ordering::Relaxed).is_ok() {
                e.head.store(head,Ordering::Relaxed);
                e.len.store(len,Ordering::Relaxed);
                e.tp_key.store(key,Ordering::Release);
                return;
            }
        }
    }
    for e in &ROBUST_TUPLES {
        if e.tp_key.compare_exchange(0,1,Ordering::AcqRel,Ordering::Relaxed).is_ok() {
            e.head.store(head,Ordering::Relaxed);
            e.len.store(len,Ordering::Relaxed);
            e.tp_key.store(key,Ordering::Release);
            return;
        }
    }
    ROBUST_LOST.store(true,Ordering::Release);
}

fn lookup_recorded_robust_for_tp(tp:usize)->Option<(usize,usize)>{
    if ROBUST_LOST.load(Ordering::Acquire){return None;}
    let key=encode_tp_key(tp)?;
    let zero_key=encode_tp_key(0)?;
    let mut zero_fallback:Option<(usize,usize)>=None;
    for e in &ROBUST_TUPLES {
        let k=e.tp_key.load(Ordering::Acquire);
        if k==1{return None;}
        if k==key{
            return Some((e.head.load(Ordering::Relaxed),e.len.load(Ordering::Relaxed)));
        }
        if tp!=0 && k==zero_key {
            let h=e.head.load(Ordering::Relaxed);
            if h!=0{zero_fallback=Some((h,e.len.load(Ordering::Relaxed)));}
        }
    }
    Some(zero_fallback.unwrap_or((0,0)))
}

fn clear_recorded_robust(){
    for e in &ROBUST_TUPLES {
        if e.tp_key.load(Ordering::Acquire)!=0 {
            e.head.store(0,Ordering::Relaxed);
            e.len.store(0,Ordering::Relaxed);
            e.tp_key.store(0,Ordering::Release);
        }
    }
    ROBUST_LOST.store(false,Ordering::Release);
}

#[inline(never)]
pub fn note_rseq(area:usize,len:usize,flags:usize,sig:usize){
    note_rseq_for_tp(current_tpidr_el0(),area,len,flags,sig);
}

fn note_rseq_for_tp(tp:usize,area:usize,len:usize,flags:usize,sig:usize){
    if area<=1 || len>u32::MAX as usize || len==0 || sig>u32::MAX as usize{
        if flags&RSEQ_UNREGISTER==0{RSEQ_LOST.store(true,Ordering::Release);}
        return;
    }
    let shape=(len as u64)|((sig as u64)<<32);
    if flags&RSEQ_UNREGISTER!=0{
        for e in &RSEQ_TUPLES {
            if e.area.load(Ordering::Acquire)==area && e.shape.load(Ordering::Relaxed)==shape {
                let _=e.area.compare_exchange(area,0,Ordering::AcqRel,Ordering::Relaxed);
                return;
            }
        }
        return;
    }
    for e in &RSEQ_TUPLES {
        if e.area.load(Ordering::Acquire)==area && e.shape.load(Ordering::Relaxed)==shape{
            e.tp.store(tp,Ordering::Relaxed);
            return;
        }
    }
    for e in &RSEQ_TUPLES {
        if e.area.compare_exchange(0,1,Ordering::AcqRel,Ordering::Relaxed).is_ok(){
            e.shape.store(shape,Ordering::Relaxed);
            e.tp.store(tp,Ordering::Relaxed);
            e.area.store(area,Ordering::Release);return;
        }
    }
    RSEQ_LOST.store(true,Ordering::Release);
}
pub fn begin_pointer_registration(){LIFECYCLE_INFLIGHT.fetch_add(1,Ordering::AcqRel);}
pub fn end_pointer_registration(nr:usize,result:isize){
    if result==0 && nr==SYS_TIMER_CREATE {
        let pid=unsafe{syscall1(SYS_GETPID,0)} as i32;
        TIMER_PID.store(if pid>0{pid}else{-1},Ordering::Release);
    }
    LIFECYCLE_INFLIGHT.fetch_sub(1,Ordering::AcqRel);
}
fn overlaps(a:Span,b:Span)->bool{a.0<b.1&&b.0<a.1}
fn range_overlaps_any(r:Span,floor:&[Span],protected:&[Span],incoming:&[Span],alt:Span)->bool{
    if r.0>=r.1{return false;}
    overlaps(r,alt)
        ||protected.iter().chain(incoming.iter()).chain(floor.iter()).any(|&p|overlaps(r,p))
}
fn known_overlap(r:Span,protected:&[Span],incoming:&[Span],alt:Span)->bool{
    range_overlaps_any(r,unsafe{(*(&raw const FLOOR)).as_slice()},protected,incoming,alt)
}
fn timer_blocks_pid(recorded_pid:i32,current_pid:i32)->bool{
    if recorded_pid==0{return false;}
    if recorded_pid<0 || current_pid<=0{return true;}
    recorded_pid==current_pid
}
fn lifecycle_available(protected:&[Span],incoming:&[Span],alt:Span)->bool{
    if !FLOOR_READY.load(Ordering::Acquire){LAST_SWEEP_FAIL_REASON.store(1<<0,Ordering::Relaxed);return false;}
    if RSEQ_LOST.load(Ordering::Acquire){LAST_SWEEP_FAIL_REASON.store(1<<1,Ordering::Relaxed);return false;}
    if LIFECYCLE_INFLIGHT.load(Ordering::Acquire)!=0{LAST_SWEEP_FAIL_REASON.store(1<<2,Ordering::Relaxed);return false;}
    let tpid=TIMER_PID.load(Ordering::Acquire);
    if tpid!=0 {
        let cur=unsafe{syscall1(SYS_GETPID,0)} as i32;
        if timer_blocks_pid(tpid,cur){LAST_SWEEP_FAIL_REASON.store(1<<3,Ordering::Relaxed);return false;}
    }
    for e in &RSEQ_TUPLES {
        let a=e.area.load(Ordering::Acquire);
        if a==0{continue;} if a==1{LAST_SWEEP_FAIL_REASON.store(1<<4,Ordering::Relaxed);return false;}
        let n=e.shape.load(Ordering::Relaxed) as u32 as usize;
        let Some(end)=a.checked_add(n) else{LAST_SWEEP_FAIL_REASON.store(1<<4,Ordering::Relaxed);return false;};
        if known_overlap((a,end),protected,incoming,alt){LAST_SWEEP_FAIL_REASON.store(1<<5,Ordering::Relaxed);return false;}
    }
    true
}
// A real exec releases robust futex ownership. A non-empty list cannot be
// honestly emulated by merely nulling the pointer. Only an empty list is
// cleared here; otherwise keep the old address space.
fn empty_robust_head(protected:&[Span],incoming:&[Span],alt:Span)->Option<usize>{
    let (head,len)=if ROBUST_GET_SUPPORTED.load(Ordering::Acquire){
        let mut h=0usize;let mut l=0usize;
        let r=unsafe{syscall3(SYS_GET_ROBUST_LIST,0,&mut h as *mut usize as usize,&mut l as *mut usize as usize)};
        if r<0{LAST_SWEEP_FAIL_REASON.store(1<<6,Ordering::Relaxed);return None;}
        (h,l)
    }else{
        match lookup_recorded_robust_for_tp(current_tpidr_el0()){
            Some(v)=>v,
            None=>{LAST_SWEEP_FAIL_REASON.store(1<<7,Ordering::Relaxed);return None;}
        }
    };
    if head==0{return Some(0);}
    if len!=24 || known_overlap((head,head.checked_add(len)?),protected,incoming,alt){
        LAST_SWEEP_FAIL_REASON.store(1<<8,Ordering::Relaxed);return None;
    }
    let mut data=[0u8;24];
    // prepare holds the real async mask and kernel-proven exclusive mm.
    // Do not repeat two signal-mask syscalls around this single kernel copy.
    if unsafe{crate::guest_memory::read_exact_exec_masked(head,&mut data)}.is_err(){
        LAST_SWEEP_FAIL_REASON.store(1<<9,Ordering::Relaxed);return None;
    }
    let next=usize::from_ne_bytes(data[..8].try_into().ok()?);
    let pending=usize::from_ne_bytes(data[16..24].try_into().ok()?);
    if next==head&&pending==0{Some(head)}else{LAST_SWEEP_FAIL_REASON.store(1<<10,Ordering::Relaxed);None}
}
fn unregister_rseq()->bool{
    let cur_tp=current_tpidr_el0();
    let mut all_absent=true;let mut removed=false;
    // Fast pass: try entries registered on the current thread's tpidr_el0 first.
    for e in &RSEQ_TUPLES{
        let a=e.area.load(Ordering::Acquire);
        if a==0{continue;}
        if a==1{return false;}
        if e.tp.load(Ordering::Relaxed)!=cur_tp{continue;}
        let shape=e.shape.load(Ordering::Relaxed);
        let r=unsafe{syscall4(SYS_RSEQ,a,shape as u32 as usize,RSEQ_UNREGISTER,(shape>>32) as usize)};
        if r==0{removed=true;break;}
        if r!=-EINVAL{all_absent=false;}
    }
    if !removed{
        for e in &RSEQ_TUPLES{
            let a=e.area.load(Ordering::Acquire);
            if a==0{continue;}
            if a==1{return false;}
            if e.tp.load(Ordering::Relaxed)==cur_tp{continue;}
            let shape=e.shape.load(Ordering::Relaxed);
            let r=unsafe{syscall4(SYS_RSEQ,a,shape as u32 as usize,RSEQ_UNREGISTER,(shape>>32) as usize)};
            if r==0{removed=true;break;}
            if r!=-EINVAL{all_absent=false;}
        }
    }
    if !removed&&!all_absent{LAST_SWEEP_FAIL_REASON.store(1<<11,Ordering::Relaxed);return false;}
    for e in &RSEQ_TUPLES{
        if e.area.load(Ordering::Acquire)!=0{
            e.area.store(0,Ordering::Release);
        }
    }
    true
}
fn reset_pointer_state(robust:usize)->bool{
    if !unregister_rseq(){return false;}
    if robust!=0 && unsafe{syscall2(SYS_SET_ROBUST_LIST,0,24)}!=0{
        LAST_SWEEP_FAIL_REASON.store(1<<12,Ordering::Relaxed);return false;
    }
    if unsafe{syscall1(SYS_SET_TID_ADDRESS,0)}<0{
        LAST_SWEEP_FAIL_REASON.store(1<<13,Ordering::Relaxed);return false;
    }
    if !ROBUST_GET_SUPPORTED.load(Ordering::Acquire){clear_recorded_robust();}
    TIMER_PID.store(0,Ordering::Release);
    true
}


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

// Only used at single-threaded startup (record_monitor_floor) or inside
// prepare() under mask_for_commit() + unshare(CLONE_VM). Keeps 16 KiB off
// the 64 KiB SIGSYS altstack and reads typical /proc/self/maps in one syscall.
static mut MAPS_BUF:[u8;16384]=[0u8;16384];

fn walk_maps(mut visit:impl FnMut(ImageRx,bool,&[u8])->bool)->bool {
    const MAPS:&[u8]=b"/proc/self/maps\0";
    let fd=unsafe { syscall4(SYS_OPENAT,AT_FDCWD as usize,MAPS.as_ptr() as usize,O_RDONLY|O_CLOEXEC,0) };
    if fd<0{return false;}
    let buf=unsafe { &mut *(&raw mut MAPS_BUF) };
    let mut line=[0u8;128];
    let mut used=0usize;
    let mut complete=true;
    let mut prev_hi=0usize;
    loop {
        let n=unsafe {syscall3(SYS_READ,fd as usize,buf.as_mut_ptr() as usize,buf.len())};
        if n<0 {complete=false;break;}
        if n==0 {break;}
        let mut pos=0usize;
        let end=n as usize;
        while pos<end {
            let chunk=&buf[pos..end];
            if let Some(nl)=chunk.iter().position(|&b|b==b'\n'){
                let slice=if used==0 {
                    &chunk[..nl.min(line.len())]
                } else {
                    let avail=line.len()-used;
                    let take=nl.min(avail);
                    if take>0 {line[used..used+take].copy_from_slice(&chunk[..take]);used+=take;}
                    &line[..used]
                };
                let Some((mapped,immutable))=parse_map(slice) else{complete=false;break;};
                if mapped.span.0<prev_hi {complete=false;break;}
                prev_hi=mapped.span.1;
                if !visit(mapped,immutable,slice){complete=false;break;}
                used=0;
                pos+=nl+1;
            } else {
                let avail=line.len()-used;
                let take=chunk.len().min(avail);
                if take>0 {line[used..used+take].copy_from_slice(&chunk[..take]);used+=take;}
                break;
            }
        }
        if !complete{break;}
    }
    let _=unsafe{syscall1(SYS_CLOSE,fd as usize)};
    complete&&used==0&&prev_hi!=0
}
fn kernel_mapping(line:&[u8])->bool{
    let mut fields=line.split(|&b|b==b' '||b==b'\t').filter(|b|!b.is_empty());
    for _ in 0..5{if fields.next().is_none(){return true;}}
    let name=fields.next().unwrap_or(&[]);
    // Android [anon:...] is ordinary application memory.
    [b"[heap]".as_slice(),b"[stack",b"[vdso]",b"[vvar",b"[sigpage]",b"[vectors]",b"[uprobes]",b"[vsyscall]"]
       .iter().any(|prefix|name.starts_with(prefix))
}
pub unsafe fn record_monitor_floor(){unsafe{
    let floor=&mut *(&raw mut FLOOR);
    floor.count=0;
    let brk=syscall1(SYS_BRK,0);
    BRK_ZERO=if brk>0{brk as usize}else{0};
    let ok=walk_maps(|m,_,_|floor.push(m.span));
    FLOOR_READY.store(ok,Ordering::Release);
}}
fn push_sweep_coalesced(out:&mut SpanTable,s:Span,floor:&[Span],protected:&[Span],incoming:&[Span],alt:Span,last_barrier_hi:usize)->bool{
    if s.1<=s.0{return true;}
    if out.count>0 {
        let prev=out.spans[out.count-1];
        if prev.1==s.0 || (prev.1<s.0 && last_barrier_hi<=prev.1 && !range_overlaps_any((prev.1,s.0),floor,protected,incoming,alt)) {
            out.spans[out.count-1].1=s.1;
            return true;
        }
    }
    out.push(s)
}
fn add_sweep_parts_coalesced(out:&mut SpanTable,r:Span,floor:&[Span],protected:&[Span],incoming:&[Span],alt:Span,last_barrier_hi:usize)->bool{
    let mut cursor=r.0;
    while cursor<r.1{
        let mut skip=cursor;let mut next=r.1;
        for &p in floor.iter().chain(protected.iter()).chain(incoming.iter()).chain(core::iter::once(&alt)){
            if p.0>=p.1{continue;}
            if p.0<=cursor&&cursor<p.1{skip=skip.max(p.1.min(r.1));}
            else if p.0>cursor{next=next.min(p.0);}
        }
        if skip>cursor{cursor=skip;continue;}
        if !push_sweep_coalesced(out,(cursor,next),floor,protected,incoming,alt,last_barrier_hi){return false;}
        cursor=next;
    }
    true
}
fn current_rx(ranges:&Ranges,verified:&mut Ranges,mut full:bool,
              protected:&[Span],incoming:&[Span],alt:Span)->(bool,bool) {
    verified.count=0;
    let sweep=unsafe{&mut *(&raw mut SWEEP)};sweep.count=0;
    let mut last_barrier_hi=0usize;
    let complete=walk_maps(|mapped,immutable,line|{
        if immutable {
            for &old in ranges.as_slice(){
                if let Some(part)=matching_part(old,mapped,immutable){
                    if !verified.push(part){return false;}
                }
            }
        }
        if full {
            if kernel_mapping(line) {
                last_barrier_hi=last_barrier_hi.max(mapped.span.1);
            } else if !add_sweep_parts_coalesced(sweep,mapped.span,unsafe{(*(&raw const FLOOR)).as_slice()},protected,incoming,alt,last_barrier_hi) {
                sweep.count=0;full=false;
            }
        }
        true
    });
    if !complete{verified.count=0;sweep.count=0;}
    (complete,complete&&full)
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
fn disable_retired_handlers(ranges:&Ranges,all:bool)->bool {
    let mut reset=0u64;
    let mut touched=CAUGHT_SIGNALS.load(Ordering::Acquire);
    while touched!=0 {
        let sig=touched.trailing_zeros() as usize+1;
        touched&=touched-1;
        if sig==9 || sig==19 || sig==SIGSYS {continue;}
        let mut action=KernelSigAction{handler:0,flags:0,restorer:0,mask:0};
        let r=unsafe {syscall4(SYS_RT_SIGACTION,sig,0,&mut action as *mut KernelSigAction as usize,8)};
        if r<0 {return false;}
        if action.handler>1 && (all || ranges.as_slice().iter().any(|&s|
            contains(s.span,action.handler)||contains(s.span,action.restorer))) {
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

pub unsafe fn prepare(new_rx:&[ImageRx], interp_rx:&[ImageRx], protected:&[Span],
                      incoming:&[Span],page:usize)->bool { unsafe {
    let Some(mask)=mask_for_commit() else {TRACKED.store(false,Ordering::Release);return false;};
    // The kernel checks other threads and all other CLONE_VM users.
    if syscall1(SYS_UNSHARE,CLONE_VM)!=0 {
        TRACKED.store(false,Ordering::Release);restore_mask(mask);return false;
    }
    let current=&mut *(&raw mut CURRENT);
    let retired=&mut *(&raw mut RETIRE);
    let verified=&mut *(&raw mut VERIFIED);
    retired.count=0;verified.count=0;SWEEP_ACTIVE=false;RESET_BRK=0;
    let alt=altstack().and_then(|(lo,hi)|Some((lo&!(page-1),hi.checked_add(page-1)?&!(page-1))));
    let had_previous=TRACKED.load(Ordering::Acquire);
    if had_previous {
        if let Some(alt)=alt{
            for &r in current.as_slice(){
                if !subtract_protected(retired,r,protected,new_rx,interp_rx,alt){retired.count=0;break;}
            }
        }
    }
    current.count=0;
    for &r in new_rx.iter().chain(interp_rx.iter()){
        if !current.push(r){
            TRACKED.store(false,Ordering::Release);retired.count=0;restore_mask(mask);return false;
        }
    }
    TRACKED.store(true,Ordering::Release);
    let robust=alt.and_then(|a|if lifecycle_available(protected,incoming,a){
        empty_robust_head(protected,incoming,a)
    }else{None});
    let full=robust.is_some();
    if retired.count==0&&!full{restore_mask(mask);return false;}
    let (complete,full)=current_rx(retired,verified,full,protected,incoming,alt.unwrap_or((0,0)));
    if complete&&full&&reset_pointer_state(robust.unwrap())&&disable_retired_handlers(verified,true){
        SWEEP_ACTIVE=true;
        // The freestanding RT never allocates via brk. Rewind only the
        // grown guest heap when the incoming/monitor ranges are disjoint.
        let base=BRK_ZERO;
        let cur=syscall1(SYS_BRK,0);
        if let Some(lo)=base.checked_add(page-1).map(|v|v&!(page-1)){
            if base!=0&&cur>0&&cur as usize>lo&&
               !known_overlap((lo,cur as usize),protected,incoming,alt.unwrap_or((0,0))){
                RESET_BRK=base;
            }
        }
    }else if !complete||verified.count==0||!disable_retired_handlers(verified,false){
        retired.count=0;verified.count=0;(*(&raw mut SWEEP)).count=0;
        restore_mask(mask);return false;
    }
    RESTORE_MASK=mask; COMMIT_ACTIVE=true;true
}}


fn for_uncovered(r:Span,covered:&[Span],mut visit:impl FnMut(Span)){
    let mut cursor=r.0;
    for &(lo,hi) in covered{
        if lo>=hi||hi<=cursor{continue;}
        if lo>=r.1{break;}
        if lo>cursor{visit((cursor,lo.min(r.1)));}
        cursor=cursor.max(hi.min(r.1));
        if cursor>=r.1{return;}
    }
    if cursor<r.1{visit((cursor,r.1));}
}

/// This runs on the new stack. Old guest signal frames are no longer used.
/// Reclaim only after a complete floor+incoming scan and native pointer-state
/// cleanup; otherwise retain the original immutable RX-only retirement.
#[inline(never)]
pub unsafe extern "C" fn enter(sp:usize,entry:usize)->! { unsafe {
    if COMMIT_ACTIVE{
        let retired=&mut *(&raw mut VERIFIED);
        let sweep=&mut *(&raw mut SWEEP);
        if SWEEP_ACTIVE{
            crate::sigsys::reset_scratch_after_exec();
            // A broad incoming reservation deliberately includes sparse
            // ET_EXEC holes. Exact old RX identity remains stronger than that
            // conservative envelope. Retire only verified parts not already
            // removed by the broad sweep; a refused broad munmap does not
            // count as coverage and still gets the original RX attempt.
            for span in &mut sweep.spans[..sweep.count]{
                let (lo,hi)=*span;
                if syscall2(SYS_MUNMAP,lo,hi-lo)!=0{*span=(0,0);}
            }
            for r in retired.as_slice(){
                // Floor is kept even for exact RX. Incoming actual
                // file-backed executable pages were already subtracted by
                // new_rx/interp_rx; an incoming anonymous or writable page
                // cannot satisfy matching_part's current r-xp file identity.
                for_uncovered(r.span,(*(&raw const FLOOR)).as_slice(),|part|{
                    for_uncovered(part,sweep.as_slice(),|(lo,hi)|{
                        let _=syscall2(SYS_MUNMAP,lo,hi-lo);
                    });
                });
            }
            if RESET_BRK!=0{let _=syscall1(SYS_BRK,RESET_BRK);}
            // Native exec begins with no outgoing guest TLS register.
            asm!("msr tpidr_el0, xzr",options(nostack,preserves_flags));
            CAUGHT_SIGNALS.store(0,Ordering::Release);
        }else{
            crate::elf::loader::reset_exec_work_after_exec();
            crate::rewrite::reset_after_exec();
            for r in retired.as_slice(){
                let (lo,hi)=r.span;let _=syscall2(SYS_MUNMAP,lo,hi-lo);
            }
        }
        sweep.count=0;retired.count=0;(*(&raw mut RETIRE)).count=0;
        SWEEP_ACTIVE=false;RESET_BRK=0;COMMIT_ACTIVE=false;
        restore_mask(RESTORE_MASK);
    }
    asm!("mov sp, x9","mov x0, #0","mov x29, #0","mov x30, #0","br x10",
        in("x9")sp,in("x10")entry,options(noreturn));
}}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sweep_subtracts_floor_incoming_and_actual_altstack() {
        let mut spans=SpanTable::new();
        assert!(add_sweep_parts_coalesced(&mut spans,(0x1000,0xa000),&[(0x2000,0x3000)],
            &[(0x6000,0x7000)],&[(0x3000,0x5000)],(0x8000,0x9000),0));
        assert_eq!(spans.as_slice(),&[(0x1000,0x2000),(0x5000,0x6000),(0x7000,0x8000),(0x9000,0xa000)]);
        assert!(spans.push((0xa000,0xb000)));
        assert_eq!(spans.as_slice().last(),Some(&(0x9000,0xb000)));
    }

    #[test]
    fn sweep_coalesces_empty_holes_without_crossing_keep_or_kernel_barriers() {
        let mut spans=SpanTable::new();
        let floor=[(0x7000_0000usize,0x7002_0000usize)];
        let protected=[(0x9000_0000usize,0x9001_0000usize)];
        let incoming=[(0x4000_0000usize,0x4005_0000usize)];
        let alt=(0x8000_0000usize,0x8001_0000usize);
        // Two disjoint old VMAs before incoming coalesce into one munmap interval.
        assert!(add_sweep_parts_coalesced(&mut spans,(0x1000_0000,0x1001_0000),&floor,&protected,&incoming,alt,0));
        assert!(add_sweep_parts_coalesced(&mut spans,(0x2000_0000,0x2002_0000),&floor,&protected,&incoming,alt,0));
        assert_eq!(spans.as_slice(),&[(0x1000_0000,0x2002_0000)]);
        // A VMA past incoming must NOT coalesce across incoming.
        assert!(add_sweep_parts_coalesced(&mut spans,(0x4100_0000,0x4101_0000),&floor,&protected,&incoming,alt,0));
        assert_eq!(spans.as_slice(),&[(0x1000_0000,0x2002_0000),(0x4100_0000,0x4101_0000)]);
        // A kernel barrier (e.g. [heap] at 0x4200_0000..0x4201_0000) prevents merging across it.
        assert!(add_sweep_parts_coalesced(&mut spans,(0x4300_0000,0x4302_0000),&floor,&protected,&incoming,alt,0x4201_0000));
        assert_eq!(spans.as_slice(),&[(0x1000_0000,0x2002_0000),(0x4100_0000,0x4101_0000),(0x4300_0000,0x4302_0000)]);
        // Another VMA after the barrier with no keep/barrier in between merges with the third span.
        assert!(add_sweep_parts_coalesced(&mut spans,(0x5000_0000,0x5001_0000),&floor,&protected,&incoming,alt,0x4201_0000));
        assert_eq!(spans.as_slice(),&[(0x1000_0000,0x2002_0000),(0x4100_0000,0x4101_0000),(0x4300_0000,0x5001_0000)]);
    }

    #[test]
    fn robust_fallback_tracks_per_tp_updates_and_resets() {
        clear_recorded_robust();
        assert_eq!(lookup_recorded_robust_for_tp(0x1000),Some((0,0)));
        note_robust_list_for_tp(0x1000,0x2000,24);
        note_robust_list_for_tp(0x3000,0x4000,24);
        assert_eq!(lookup_recorded_robust_for_tp(0x1000),Some((0x2000,24)));
        assert_eq!(lookup_recorded_robust_for_tp(0x3000),Some((0x4000,24)));
        // In-place update on same tp (e.g. fork child or clear) must not leak slots.
        note_robust_list_for_tp(0x1000,0,24);
        assert_eq!(lookup_recorded_robust_for_tp(0x1000),Some((0,24)));
        clear_recorded_robust();
        assert_eq!(lookup_recorded_robust_for_tp(0x3000),Some((0,0)));
    }

    #[test]
    fn timer_pid_blocks_only_same_process_and_rseq_unregister_recycles_slots() {
        assert!(!timer_blocks_pid(0,100));
        assert!(timer_blocks_pid(100,100));
        assert!(!timer_blocks_pid(100,101));
        assert!(timer_blocks_pid(-1,101));
        for e in &RSEQ_TUPLES { e.area.store(0,Ordering::Release); }
        RSEQ_LOST.store(false,Ordering::Release);
        for i in 0..(MAX_RSEQ_TUPLES + 16) {
            let area = 0x10000 + i * 64;
            note_rseq_for_tp(0x5000, area, 32, 0, 0x1234);
            note_rseq_for_tp(0x5000, area, 32, RSEQ_UNREGISTER, 0x1234);
        }
        assert!(!RSEQ_LOST.load(Ordering::Acquire));
    }

    #[test]
    fn precise_rx_keeps_reservation_holes_and_avoids_duplicate_unmaps() {
        let mut out=SpanTable::new();
        for_uncovered((0x1000,0x9000),&[(0x2000,0x3000),(0,0),(0x4000,0x6000),(0x8000,0xa000)],|r|{
            assert!(out.push(r));
        });
        assert_eq!(out.as_slice(),&[(0x1000,0x2000),(0x3000,0x4000),(0x6000,0x8000)]);
        out.count=0;
        for_uncovered((0x2000,0x3000),&[(0x1000,0x5000)],|r|{assert!(out.push(r));});
        assert!(out.as_slice().is_empty());
    }

    #[test]
    fn kernel_special_names_are_not_android_allocator_names() {
        assert!(kernel_mapping(b"1000-2000 rw-p 00000000 00:00 0 [heap]"));
        assert!(kernel_mapping(b"1000-2000 r--p 00000000 00:00 0 [vvar_vclock]"));
        assert!(!kernel_mapping(b"1000-2000 rw-p 00000000 00:00 0 [anon:scudo:primary]"));
        assert!(!kernel_mapping(b"1000-2000 rw-p 00000000 00:00 0"));
    }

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
