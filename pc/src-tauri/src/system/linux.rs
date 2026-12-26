//! What Hop asks of Linux, apart from Bluetooth.
use crate::network::Adapter;
use crate::wire::{hop, Result};
use gio::prelude::*;
use std::collections::HashMap;
use std::ffi::{CStr, CString};
use std::fs;
use std::io;
use std::net::{Ipv4Addr, Shutdown, TcpStream};
use std::os::fd::AsRawFd;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::Path;

/// What a desktop could run when it is opened.
pub const PROGRAMS: &[&str] = &["desktop", "appimage", "run", "sh", "bash", "py", "pl", "bin", "deb", "rpm", "flatpakref", "jar", "exe", "msi", "bat"];

pub fn free_space(folder: &Path) -> io::Result<u64> {
    let folder = CString::new(folder.as_os_str().as_bytes())?;
    let mut info = unsafe { std::mem::zeroed::<libc::statvfs>() };
    if unsafe { libc::statvfs(folder.as_ptr(), &mut info) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(info.f_bavail as u64 * info.f_frsize as u64)
}

/// The dot in its name already does it.
pub fn hide(_: &Path) {}

/// The key of this device is in the folder.
pub fn keep_private(folder: &Path) -> io::Result<()> {
    fs::set_permissions(folder, fs::Permissions::from_mode(0o700))
}

pub fn in_spanish() -> bool {
    gio::glib::language_names().first().is_some_and(|name| name.split(['_', '.', '@']).next() == Some("es"))
}

pub fn computer_name() -> Option<String> {
    fs::read_to_string("/proc/sys/kernel/hostname").ok().map(|name| name.trim().to_string()).filter(|name| !name.is_empty())
}

/// The hour, for the log.
pub fn clock() -> String {
    gio::glib::DateTime::now_local().and_then(|now| now.format("%H:%M:%S")).map(|text| text.to_string()).unwrap_or_default()
}

/// When a file got to its place, in seconds.
pub fn made(info: &fs::Metadata) -> Option<u64> {
    info.ctime().try_into().ok()
}

/// To the trash of the desktop.
pub fn recycle(path: &Path) -> Result<()> {
    if gio::File::for_path(path).trash(gio::Cancellable::NONE).is_err() || fs::symlink_metadata(path).is_ok() {
        return hop("not_deleted");
    }
    Ok(())
}

/// Ends a connection from another thread, which wakes the one that reads.
pub fn cut(sock: &TcpStream) {
    // Closing it then resets the connection. Otherwise, a sender that was waiting for room here would wait a whole minute.
    let now = libc::linger { l_onoff: 1, l_linger: 0 };
    unsafe { libc::setsockopt(sock.as_raw_fd(), libc::SOL_SOCKET, libc::SO_LINGER, &now as *const _ as _, std::mem::size_of_val(&now) as _) };
    let _ = sock.shutdown(Shutdown::Both);
}

/// Whether there is something to read, or the other side closed.
pub fn readable(sock: &TcpStream) -> bool {
    let mut one = libc::pollfd { fd: sock.as_raw_fd(), events: libc::POLLIN, revents: 0 };
    unsafe { libc::poll(&mut one, 1, 0) != 0 }
}

/// The router of each network card.
fn gateways() -> HashMap<String, Ipv4Addr> {
    // Iface Destination Gateway..., in hexadecimal and backwards.
    fs::read_to_string("/proc/net/route").unwrap_or_default().lines().skip(1).filter_map(|line| {
        let words: Vec<_> = line.split_whitespace().collect();
        let gateway = u32::from_str_radix(words.get(2)?, 16).ok().filter(|&gateway| gateway != 0 && words[1] == "00000000")?;
        Some((words[0].to_string(), Ipv4Addr::from(gateway.to_ne_bytes())))
    }).collect()
}

unsafe fn address_of(address: *const libc::sockaddr) -> Option<Ipv4Addr> {
    if address.is_null() || (*address).sa_family != libc::AF_INET as libc::sa_family_t {
        return None;
    }
    Some(Ipv4Addr::from((*(address as *const libc::sockaddr_in)).sin_addr.s_addr.to_ne_bytes()))
}

pub fn adapters() -> Vec<Adapter> {
    let (gateways, mut found, mut first) = (gateways(), vec![], std::ptr::null_mut::<libc::ifaddrs>());
    unsafe {
        if libc::getifaddrs(&mut first) != 0 {
            return found;
        }
        let mut at = first as *const libc::ifaddrs;
        while let Some(item) = at.as_ref() {
            at = item.ifa_next;
            let up = item.ifa_flags & libc::IFF_UP as u32 != 0 && item.ifa_flags & libc::IFF_RUNNING as u32 != 0;
            let Some(address) = address_of(item.ifa_addr).filter(|address| up && !address.is_loopback()) else { continue };
            let hosts = address_of(item.ifa_netmask).map_or(0, |mask| !u32::from(mask));
            let gateway = gateways.get(CStr::from_ptr(item.ifa_name).to_string_lossy().as_ref()).copied();
            found.push(Adapter { address, everybody: Ipv4Addr::from(u32::from(address) | hosts), gateway });
        }
        libc::freeifaddrs(first);
    }
    found
}
