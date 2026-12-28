//! Hop for Windows and Linux, without its window: see docs/protocol.md.
pub mod bluetooth;
pub mod identity;
#[cfg(target_os = "linux")]
pub mod install;
pub mod library;
pub mod linking;
pub mod network;
pub mod pairing;
pub mod receive;
pub mod send;
pub mod service;
#[cfg_attr(windows, path = "system/windows.rs")]
#[cfg_attr(target_os = "linux", path = "system/linux.rs")]
pub mod system;
pub mod tls;
pub mod wire;
