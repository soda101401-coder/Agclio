#![cfg_attr(not(test), no_std)]

pub mod auxv;
pub mod domain;
pub mod elf;
#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
mod exec_reclaim;
#[cfg(all(target_arch="aarch64",feature="freestanding-aarch64"))]
mod guest_memory;
pub mod fmt;
pub mod path;
pub mod path_cache;
pub mod procfs_fallback;
pub mod tty;

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
pub mod rewrite;

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
pub mod sigsys;

#[cfg(all(target_arch = "aarch64", feature = "freestanding-aarch64"))]
pub mod sys;
pub mod startup_env;
