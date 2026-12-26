//! Sending files over the first route that answers, and over the next one if it stops.
use crate::receive::Status;
use crate::service::log;
use crate::tls::Link;
use crate::wire::*;
use ring::digest::{Context, SHA256};
use serde_json::json;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::{Duration, SystemTime};

const CHUNK: u64 = 64 * 1024;
const TRIES: u32 = 4;                 // rounds over all the routes without any progress
const PAUSE: Duration = Duration::from_secs(1);
const APPROVAL: Duration = Duration::from_secs(60);
pub const IDLE: Duration = Duration::from_secs(15);

/// A way to the other device: its name and what opens it.
pub type Route = (&'static str, Box<dyn Fn() -> Result<Link> + Send>);

struct Source {
    path: PathBuf,
    name: String,
    size: u64,
    time: Option<SystemTime>,
}

pub struct Sending {
    peer: String,
    files: Vec<Source>,
    status: Mutex<Status>,
    cancelled: AtomicBool,
}

impl Sending {
    pub fn new(peer: &str, paths: &[PathBuf]) -> Result<Sending> {
        let mut files = vec![];
        for path in paths {
            let Ok(info) = fs::metadata(path) else { return hop("not_found") };
            let name = path.file_name().map(|name| name.to_string_lossy().into_owned()).unwrap_or_default();
            if !info.is_file() || name.is_empty() {
                return hop("not_file");
            }
            files.push(Source { path: path.clone(), name, size: info.len(), time: info.modified().ok() });
        }
        if files.is_empty() || files.len() > 1000 {
            return hop(if files.is_empty() { "nothing" } else { "too_many" });
        }
        let status = Status {
            id: hex(&random::<16>()), state: "connecting", total: files.iter().map(|file| file.size).sum(), items: files.len(), current: files[0].name.clone(),
            peer: peer.into(), names: files.iter().map(|file| file.name.clone()).collect(), ..Default::default()
        };
        Ok(Sending { peer: peer.into(), files, status: Mutex::new(status), cancelled: AtomicBool::new(false) })
    }

    pub fn status(&self) -> Status {
        self.status.lock().unwrap().clone()
    }

    pub fn over(&self) -> bool {
        !matches!(self.status.lock().unwrap().state, "connecting" | "running")
    }

    pub fn peer(&self) -> &str {
        &self.peer
    }

    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::SeqCst);
    }

    /// A better reason for the end.
    pub fn explain(&self, error: Option<String>) {
        self.status.lock().unwrap().error = error;
    }

    fn end(&self, state: &'static str, error: Option<&str>) {
        let mut status = self.status.lock().unwrap();
        status.state = state;
        status.error = error.map(String::from);
    }

    fn done(&self) -> u64 {
        self.status.lock().unwrap().done
    }

    pub fn run(&self, routes: &[Route]) -> Status {
        let mut left = TRIES;
        while left > 0 {
            let before = self.done();
            for (name, connect) in routes {
                if self.cancelled.load(Ordering::SeqCst) {
                    self.end("cancelled", Some("cancelled"));
                    return self.status();
                }
                {
                    let mut status = self.status.lock().unwrap();
                    status.state = "connecting";
                    status.route = Some(name);
                }
                match connect().and_then(|link| self.send(link)) {
                    Ok(()) => self.end("done", None),
                    Err(Error::Net(error)) => {
                        log(format_args!("sending over {name}: {error}"));
                        continue;
                    }
                    Err(error) => self.end(if error.code() == "cancelled" { "cancelled" } else { "failed" }, Some(error.code())),
                }
                return self.status();
            }
            left = if self.done() > before { TRIES } else { left - 1 };
            if left > 0 {
                std::thread::sleep(PAUSE);
            }
        }
        self.end("failed", Some(if self.done() == 0 { "unreachable" } else { "lost" }));
        self.status()
    }

    fn send(&self, mut link: Link) -> Result<()> {
        let files: Vec<_> = self.files.iter().map(|file| json!({ "name": file.name, "size": file.size })).collect();
        send_message(&mut link, "offer", json!({ "protocol": PROTOCOL, "id": self.status().id, "files": files }))?;
        link.patience(APPROVAL)?;
        let answer = read_message(&mut link, &["accept", "reject"])?;
        link.patience(IDLE)?;
        if answer["type"] == "reject" {
            return hop(&code(&answer["reason"]));
        }
        let (Some(index), Some(mut offset)) = (answer["index"].as_u64(), answer["offset"].as_u64()) else { return hop("protocol") };
        let index = index as usize;
        if index > self.files.len() || offset > self.files.get(index).map_or(0, |file| file.size) {
            return hop("protocol");
        }
        {
            let mut status = self.status.lock().unwrap();
            status.done = self.files[..index].iter().map(|file| file.size).sum::<u64>() + offset;
            status.state = "running";
        }
        for (at, file) in self.files.iter().enumerate().skip(index) {
            {
                let mut status = self.status.lock().unwrap();
                status.finished = at;
                status.current = file.name.clone();
            }
            self.file(&mut link, file, offset)?;
            offset = 0;
            let result = read_message(&mut link, &["saved", "error"])?;
            if result["type"] == "error" {
                return hop(&code(&result["code"]));
            }
        }
        self.status.lock().unwrap().finished = self.files.len();
        Ok(())
    }

    fn file(&self, link: &mut Link, file: &Source, offset: u64) -> Result<()> {
        let Ok(mut source) = File::open(&file.path) else { return hop("not_found") };
        let info = source.metadata().map_err(Error::Drive)?;
        if info.len() != file.size || info.modified().ok() != file.time {
            return hop("changed");
        }
        let mut digest = Context::new(&SHA256);
        let mut data = vec![0; CHUNK as usize];
        let mut position = 0;
        while position < file.size {
            if self.cancelled.load(Ordering::SeqCst) {
                send_cancel(link)?;
                return hop("cancelled");
            }
            // What the other side already has is read again only for the check at the end.
            let end = if position < offset { offset } else { file.size };
            let want = CHUNK.min(end - position) as usize;
            if source.read_exact(&mut data[..want]).is_err() {
                return hop("changed");
            }
            digest.update(&data[..want]);
            if position >= offset {
                send_chunk(link, &data[..want])?;
                self.status.lock().unwrap().done += want as u64;
            }
            position += want as u64;
        }
        send_chunk(link, &[])?;
        send_message(link, "end", json!({ "sha256": hex(digest.finish().as_ref()) }))?;
        Ok(link.flush()?)
    }
}

/// A code from the other device.
fn code(value: &serde_json::Value) -> String {
    value.as_str().unwrap_or("protocol").chars().take(32).collect()
}

/// Whether a path can be sent: a file, not a folder.
pub fn sendable(path: &Path) -> bool {
    fs::metadata(path).is_ok_and(|info| info.is_file())
}
