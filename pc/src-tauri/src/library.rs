//! The files of this computer: safe names, free room, the Recycle Bin and pictures.
use crate::wire::{hop, printable, Error, Result};
use std::ffi::OsStr;
use std::fs;
use std::io::{self, Read};
use std::os::windows::ffi::OsStrExt;
use std::path::Path;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use windows::core::PCWSTR;
use windows::Win32::Storage::FileSystem::{GetDiskFreeSpaceExW, SetFileAttributesW, FILE_ATTRIBUTE_HIDDEN};
use windows::Win32::UI::Shell::{SHFileOperationW, FOF_ALLOWUNDO, FOF_NOCONFIRMATION, FOF_NOERRORUI, FOF_SILENT, FO_DELETE, SHFILEOPSTRUCTW};

const LARGEST_PICTURE: u64 = 60 * 1024 * 1024;

fn wide(text: &OsStr) -> Vec<u16> {
    text.encode_wide().chain([0]).collect()
}

/// The name without its extension, and the extension with its dot.
pub fn split(name: &str) -> (&str, &str) {
    match name.rfind('.') {
        Some(at) if at > 0 => name.split_at(at),
        _ => (name, ""),
    }
}

/// Names that Windows keeps for devices, with any extension.
fn reserved(name: &str) -> bool {
    let stem = name.split('.').next().unwrap_or("").trim_end().to_ascii_uppercase();
    matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$")
        || (["COM", "LPT"].iter().any(|port| stem.strip_prefix(port).is_some_and(|rest| rest.chars().count() == 1 && rest.chars().all(|c| "0123456789¹²³".contains(c)))))
}

/// Names come from another device: anything that could leave the folder or hide the file is replaced.
pub fn safe_name(name: &str) -> String {
    let clean: String = name.chars().map(|c| if "/\\:*?\"<>|".contains(c) || !(printable(c)) { '_' } else { c }).collect();
    let clean = clean.trim().trim_start_matches('.').trim_end_matches(['.', ' ']);
    let clean = if clean.is_empty() { "file" } else { clean };
    let (stem, ext) = match split(clean) {
        (stem, ext) if ext.len() <= 32 => (stem, ext),
        _ => (clean, ""),
    };
    // Room for " (2)" within the 255 letters of a name.
    let mut end = stem.len().min(240 - ext.len());
    while !stem.is_char_boundary(end) {
        end -= 1;
    }
    let name = format!("{}{ext}", stem[..end].trim_end_matches(['.', ' ']));
    if reserved(&name) { format!("_{name}") } else { name }
}

/// Nothing is overwritten: a name in use gets " (2)", " (3)"…
pub fn unique_name(folder: &Path, name: &str) -> String {
    let (stem, ext) = split(name);
    let mut candidate = name.to_string();
    let mut number = 2;
    while fs::symlink_metadata(folder.join(&candidate)).is_ok() {
        candidate = format!("{stem} ({number}){ext}");
        number += 1;
    }
    candidate
}

pub fn free_space(folder: &Path) -> io::Result<u64> {
    let mut free = 0;
    unsafe { GetDiskFreeSpaceExW(PCWSTR(wide(folder.as_os_str()).as_ptr()), Some(&mut free), None, None) }?;
    Ok(free)
}

pub fn hide(folder: &Path) {
    let _ = unsafe { SetFileAttributesW(PCWSTR(wide(folder.as_os_str()).as_ptr()), FILE_ATTRIBUTE_HIDDEN) };
}

/// Whether Windows is in Spanish, of any country; every other language gets English.
pub fn in_spanish() -> bool {
    #[cfg(debug_assertions)]
    if let Ok(language) = std::env::var("HOP_TEST_LANGUAGE") {
        return language == "es";
    }
    (unsafe { windows::Win32::Globalization::GetUserDefaultUILanguage() }) & 0x3ff == 0x0a
}

pub fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or(Duration::ZERO).as_secs()
}

/// Whether the file is still the one that was received at that time, and not one that took its name later. None when it is gone.
pub fn still_received(path: &Path, received: u64) -> Option<bool> {
    let info = fs::symlink_metadata(path).ok()?;
    let made = info.created().ok()?.duration_since(UNIX_EPOCH).ok()?.as_secs();
    Some(info.is_file() && made <= received + 60)
}

/// To the Recycle Bin.
pub fn recycle(path: &Path) -> Result<()> {
    let mut from = wide(path.as_os_str());
    from.push(0);                   // a list of names, with another zero at its end
    let mut job = SHFILEOPSTRUCTW {
        wFunc: FO_DELETE, pFrom: PCWSTR(from.as_ptr()),
        fFlags: (FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_NOERRORUI | FOF_SILENT).0 as u16, ..Default::default()
    };
    if unsafe { SHFileOperationW(&mut job) } != 0 || fs::symlink_metadata(path).is_ok() {
        return hop("not_deleted");
    }
    Ok(())
}

/// The picture in a file, by its first bytes; an error when it is not one that the window can show.
pub fn picture(path: &Path) -> Result<Vec<u8>> {
    let mut file = fs::File::open(path).map_err(Error::Drive)?;
    let size = file.metadata().map_err(Error::Drive)?.len();
    let mut data = vec![0; size.min(16) as usize];
    file.read_exact(&mut data).map_err(Error::Drive)?;
    let known = data.starts_with(b"\xff\xd8\xff") || data.starts_with(b"\x89PNG") || data.starts_with(b"GIF8") || data.starts_with(b"BM")
        || (data.starts_with(b"RIFF") && data.get(8..12) == Some(b"WEBP")) || data.get(4..12) == Some(b"ftypavif");
    if !known || size > LARGEST_PICTURE {
        return hop("not_picture");
    }
    file.read_to_end(&mut data).map_err(Error::Drive)?;
    Ok(data)
}
