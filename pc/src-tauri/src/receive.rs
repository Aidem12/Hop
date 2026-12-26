//! Receiving files into one folder.
//!
//! - Nothing leaves the folder and nothing is overwritten: see library.rs.
//! - Files arrive in a hidden folder and move to their place only when complete and checked.
//! - A cut connection keeps what arrived, so the same transfer goes on where it was.
use crate::library::{free_space, hide, safe_name, unique_name};
use crate::tls::Link;
use crate::wire::*;
use ring::digest::{Context, SHA256};
use serde::Serialize;
use serde_json::{json, Value};
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, Write};
use std::net::{Shutdown, TcpStream};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const PARTIALS: &str = ".hop-partial";
const RESERVE: u64 = 512 * 1024 * 1024;
const MAX_FILES: usize = 1000;
const KEEP: Duration = Duration::from_secs(30 * 60);        // a transfer that was cut can go on for this long

/// What the interface shows of a transfer, sent or received.
#[derive(Clone, Debug, Default, Serialize)]
pub struct Status {
    pub id: String,
    /// connecting, running, waiting, done, cancelled, failed
    pub state: &'static str,
    pub total: u64,
    pub done: u64,
    pub items: usize,
    pub finished: usize,
    pub current: String,
    pub route: Option<&'static str>,
    pub error: Option<String>,
    pub peer: String,
    pub names: Vec<String>,
}

/// What the receiver needs from the rest.
pub trait Host: Send + Sync {
    /// A transfer began or ended.
    fn received(&self, status: Status);
    /// Which way holds when a device says which one to use.
    fn agree(&self, peer: &str, way: &Value, change: &Value) -> Result<(String, u32)>;
}

struct Live {
    state: &'static str,
    done: u64,
    index: usize,
    names: Vec<String>,
    error: Option<String>,
    touched: Instant,
}

/// One transfer that is arriving; it outlives its connection.
struct Incoming {
    peer: String,
    id: String,
    files: Vec<(String, u64)>,
    partial: PathBuf,
    live: Mutex<Live>,
    work: Mutex<()>,
    socket: Mutex<Option<Arc<TcpStream>>>,
}

impl Incoming {
    fn status(&self) -> Status {
        let live = self.live.lock().unwrap();
        Status {
            id: self.id.clone(), state: live.state, total: self.files.iter().map(|file| file.1).sum(), done: live.done, items: self.files.len(), finished: live.index,
            current: self.files.get(live.index).map(|file| file.0.clone()).unwrap_or_default(), route: None, error: live.error.clone(),
            peer: self.peer.clone(), names: live.names.clone(),
        }
    }

    fn state(&self) -> &'static str {
        self.live.lock().unwrap().state
    }

    fn set(&self, state: &'static str) {
        self.live.lock().unwrap().state = state;
    }

    fn stop(&self, state: &'static str, error: Option<&str>) {
        let mut live = self.live.lock().unwrap();
        live.state = state;
        live.error = error.map(String::from);
        let _ = fs::remove_file(&self.partial);
    }

    fn cut(&self) {
        if let Some(socket) = &*self.socket.lock().unwrap() {
            let _ = socket.shutdown(Shutdown::Both);
        }
    }
}

pub struct Receiver {
    pub folder: PathBuf,
    transfers: Mutex<Vec<Arc<Incoming>>>,
    naming: Mutex<()>,
}

impl Receiver {
    pub fn new(folder: PathBuf) -> Receiver {
        let _ = fs::remove_dir_all(folder.join(PARTIALS));
        Receiver { folder, transfers: Mutex::default(), naming: Mutex::default() }
    }

    /// Those that are arriving now.
    pub fn live(&self) -> Vec<Status> {
        self.transfers.lock().unwrap().iter().map(|item| item.status()).filter(|status| matches!(status.state, "running" | "waiting")).collect()
    }

    pub fn cancel(&self, id: &str, host: &dyn Host) {
        let items: Vec<_> = self.transfers.lock().unwrap().iter().filter(|item| item.id == id).cloned().collect();
        for item in items {
            if matches!(item.state(), "running" | "waiting") {
                item.set("cancelled");
                item.cut();
                let _work = item.work.lock();
                item.stop("cancelled", Some("cancelled"));
                host.received(item.status());
            }
        }
    }

    fn files(offer: &Value) -> Result<Vec<(String, u64)>> {
        if offer["protocol"] != json!(PROTOCOL) {
            return hop("version");
        }
        match offer["files"].as_array() {
            Some(files) if (1..=MAX_FILES).contains(&files.len()) => files.iter().map(|file| match (file["name"].as_str(), file["size"].as_u64()) {
                (Some(name), Some(size)) if size < 1 << 53 => Ok((safe_name(name), size)),
                _ => hop("protocol"),
            }).collect(),
            _ => hop("too_many"),
        }
    }

    fn expire(&self, host: &dyn Host) {
        let mut lost = vec![];
        self.transfers.lock().unwrap().retain(|item| {
            let (state, old) = { let live = item.live.lock().unwrap(); (live.state, live.touched.elapsed() > KEEP) };
            if state == "waiting" && old {
                item.stop("failed", Some("lost"));
                lost.push(item.status());
            }
            state == "running" || !old
        });
        lost.into_iter().for_each(|status| host.received(status));
    }

    fn find(&self, peer: &str, offer: &Value, host: &dyn Host) -> Result<Arc<Incoming>> {
        let id = match offer["id"].as_str() {
            Some(id) if id.len() == 32 && id.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) => id,
            _ => return hop("protocol"),
        };
        let files = Self::files(offer)?;
        self.expire(host);
        let mut transfers = self.transfers.lock().unwrap();
        if let Some(item) = transfers.iter().find(|item| item.peer == peer && item.id == id) {
            if item.files != files {
                return hop("protocol");
            }
            let live = item.live.lock().unwrap();
            if matches!(live.state, "cancelled" | "failed") {
                return hop(live.error.as_deref().unwrap_or(live.state));
            }
            return Ok(item.clone());
        }
        fs::create_dir_all(&self.folder).map_err(Error::Drive)?;
        let need = files.iter().map(|file| file.1).fold(RESERVE, u64::saturating_add);
        if free_space(&self.folder).map_err(Error::Drive)? < need {
            return hop("no_space");
        }
        let item = Arc::new(Incoming {
            peer: peer.into(), id: id.into(), files, partial: self.folder.join(PARTIALS).join(format!("{}-{id}", &peer[..16])),
            live: Mutex::new(Live { state: "running", done: 0, index: 0, names: vec![], error: None, touched: Instant::now() }), work: Mutex::default(), socket: Mutex::default(),
        });
        transfers.push(item.clone());
        Ok(item)
    }

    /// What a paired device has to say.
    pub fn handle(&self, mut link: Link, peer: &str, host: &dyn Host) -> Result<()> {
        let offer = read_message(&mut link, &["offer", "use"])?;
        if offer["type"] == "use" {
            let (way, change) = host.agree(peer, &offer["use"], &offer["change"])?;
            send_message(&mut link, "use", json!({ "use": way, "change": change }))?;
            link.finish();
            return Ok(());
        }
        let item = match self.find(peer, &offer, host) {
            Ok(item) => item,
            Err(error) => {
                send_message(&mut link, "reject", json!({ "reason": error.code() }))?;
                link.finish();
                return Ok(());
            }
        };
        item.cut();                  // the old connection may still be waiting for a WiFi that is gone
        let _work = item.work.lock().unwrap_or_else(|broken| broken.into_inner());
        if item.state() == "cancelled" {
            send_message(&mut link, "reject", json!({ "reason": "cancelled" }))?;
            link.finish();
            return Ok(());
        }
        *item.socket.lock().unwrap() = Some(link.socket());
        if item.state() != "done" {
            item.set("running");
        }
        let result = self.receive(&mut link, &item, host);
        *item.socket.lock().unwrap() = None;
        item.live.lock().unwrap().touched = Instant::now();
        match result {
            Ok(()) => {
                item.set("done");
                host.received(item.status());
                link.finish();
                return Ok(());
            }
            _ if item.state() == "cancelled" => return Ok(()),       // the one that cancelled tells
            Err(Error::Net(_)) => {
                if item.state() == "running" {
                    item.set("waiting");
                }
            }
            Err(Error::Hop(code)) if code == "cancelled" => item.stop("cancelled", Some("cancelled")),
            Err(error) => {
                item.stop("failed", Some(error.code()));
                if send_message(&mut link, "error", json!({ "code": error.code() })).is_ok() {
                    link.finish();
                }
            }
        }
        host.received(item.status());
        Ok(())
    }

    fn receive(&self, link: &mut Link, item: &Incoming, host: &dyn Host) -> Result<()> {
        let folder = self.folder.join(PARTIALS);
        if !folder.exists() {
            fs::create_dir(&folder).map_err(Error::Drive)?;
            hide(&folder);
        }
        let mut offset = fs::metadata(&item.partial).map(|info| info.len()).unwrap_or(0);
        let mut index = {
            let mut live = item.live.lock().unwrap();
            live.done = item.files[..live.index].iter().map(|file| file.1).sum::<u64>() + offset;
            live.index
        };
        send_message(link, "accept", json!({ "index": index, "offset": offset }))?;
        if item.state() == "running" {
            host.received(item.status());
        }
        while index < item.files.len() {
            let name = self.file(link, item, &item.files[index], offset)?;
            index += 1;
            offset = 0;
            {
                let mut live = item.live.lock().unwrap();
                live.names.push(name.clone());
                live.index = index;
            }
            send_message(link, "saved", json!({ "name": name }))?;
        }
        Ok(())
    }

    fn file(&self, link: &mut Link, item: &Incoming, (name, expected): &(String, u64), offset: u64) -> Result<String> {
        let mut digest = Context::new(&SHA256);
        let mut size = offset;
        {
            let mut target = OpenOptions::new().read(true).append(true).create(true).open(&item.partial).map_err(Error::Drive)?;
            read_all(&mut target, &mut digest).map_err(Error::Drive)?;
            while let Some(data) = read_chunk(link)? {
                size += data.len() as u64;
                if size > *expected {
                    return hop("protocol");
                }
                target.write_all(&data).map_err(Error::Drive)?;
                digest.update(&data);
                item.live.lock().unwrap().done += data.len() as u64;
            }
            target.sync_all().map_err(Error::Drive)?;
        }
        if read_message(link, &["end"])?["sha256"].as_str() != Some(&hex(digest.finish().as_ref())) || size != *expected {
            return hop("damaged");
        }
        let _naming = self.naming.lock();
        let name = unique_name(&self.folder, name);
        fs::rename(&item.partial, self.folder.join(&name)).map_err(Error::Drive)?;
        Ok(name)
    }
}

fn read_all(file: &mut File, digest: &mut Context) -> std::io::Result<()> {
    file.rewind()?;
    let mut data = vec![0; 1024 * 1024];
    loop {
        match file.read(&mut data)? {
            0 => return Ok(()),
            count => digest.update(&data[..count]),
        }
    }
}
