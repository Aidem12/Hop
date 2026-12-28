//! Everything the window does, without the window: sending, receiving and the state it shows.
use crate::bluetooth::Bluetooth;
use crate::identity::{fingerprint, write_whole, Identity, Peer, Peers};
use crate::library;
use crate::linking::Linking;
use crate::network::{self, discover, Search};
use crate::receive::{Host, Receiver, Status};
use crate::send::{Route, Sending, IDLE};
use crate::tls::Link;
use crate::wire::*;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::io;
use std::net::{IpAddr, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const fn seconds(count: u64) -> Duration {
    Duration::from_secs(count)
}
const RECENT: usize = 20;
const NEAR: Duration = seconds(5);              // how often the devices are asked whether WiFi reaches them, while the window is open
const WIFI: Duration = seconds(15);             // without hearing from a device, how long WiFi is still taken as good: it loses a lot now and then
const DOUBT: Duration = seconds(10);            // and how long until Bluetooth is asked too. Not before: with one antenna for both, it makes WiFi worse
const GREET: Duration = seconds(11);            // how often Bluetooth is asked
const GONE: Duration = seconds(14);             // the same, for those that did not answer: calling them keeps the radio busy
const TELL: Duration = seconds(15);             // how often the other device is told what the person chose, until it answers
const MAX_CONNECTIONS: usize = 8;
const USES: [&str; 3] = ["auto", "wifi", "bluetooth"];

/// What is known of the devices around.
#[derive(Default)]
struct Near {
    /// This device's address in the network, None without one.
    address: Option<String>,
    looked: bool,
    heard: HashMap<String, Instant>,            // when each one was last heard over WiFi
    without: HashSet<String>,                   // those that said that their Bluetooth is off
    reached: HashMap<String, (bool, Instant)>,  // whether it answered over Bluetooth, and when
    asked: Option<Instant>,
    asks: u32,
    told: Option<Instant>,
}

impl Near {
    /// Whether it has been silent over WiFi for this long.
    fn silent(&self, id: &str, time: Duration) -> bool {
        (self.looked && self.address.is_none()) || self.heard.get(id).is_none_or(|when| when.elapsed() >= time)
    }

    /// None while it is not known.
    fn over_wifi(&self, id: &str) -> Option<bool> {
        if !self.silent(id, WIFI) { Some(true) } else if self.address.is_some() && self.asks < 2 { None } else { Some(false) }
    }
}

/// Something that was received.
#[derive(Clone, Serialize, Deserialize)]
pub struct Recent {
    pub id: String,
    pub from: String,
    pub names: Vec<String>,
    pub way: Option<String>,
    pub time: u64,
}

pub struct Settings {
    pub name: String,
    pub kind: &'static str,
    /// For the certificate and the lists.
    pub folder: PathBuf,
    pub downloads: PathBuf,
    pub port: u16,
    /// The only address to listen on, for the tests: then without Bluetooth nor looking around. None for all.
    pub host: Option<&'static str>,
    pub bluetooth: bool,
}

pub struct Service {
    pub me: Identity,
    pub peers: Peers,
    pub receiver: Receiver,
    pub bluetooth: Bluetooth,
    pub(crate) linking: Linking,
    pub port: u16,
    pub(crate) everybody: bool,
    host: &'static str,
    finished: Box<dyn Fn(&str, &Status, &str) + Send + Sync>,
    near: Mutex<Near>,
    sending: Mutex<Option<Arc<Sending>>>,
    recent: Mutex<Vec<Recent>>,
    recent_path: PathBuf,
    notices: AtomicBool,
    on: AtomicBool,
    /// The threads that listen over WiFi.
    listening: Mutex<Vec<thread::JoinHandle<()>>>,
    options_path: PathBuf,
    wifi_error: Mutex<Option<String>>,
    asking: AtomicBool,
    telling: AtomicBool,
    connections: AtomicUsize,
}

/// Counts a connection until it ends.
struct Slot<'a>(&'a AtomicUsize);
impl Drop for Slot<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::SeqCst);
    }
}

/// Lets only one thread at a time do something.
struct Busy<'a>(&'a AtomicBool);
impl Busy<'_> {
    fn take(flag: &AtomicBool) -> bool {
        !flag.swap(true, Ordering::SeqCst)
    }
}
impl Drop for Busy<'_> {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}

static LOG: Mutex<Option<std::fs::File>> = Mutex::new(None);

/// A new file each time Hop starts, next to the lists.
pub fn start_log(folder: &std::path::Path) {
    let _ = std::fs::create_dir_all(folder);
    *LOG.lock().unwrap() = std::fs::File::create(folder.join("hop.log")).ok();
}

pub fn log(text: impl std::fmt::Display) {
    use std::io::Write;
    eprintln!("hop: {text}");
    if let Some(file) = &mut *LOG.lock().unwrap() {
        let _ = writeln!(file, "{} {text}", crate::system::clock());
    }
}

impl Service {
    /// `finished(direction, status, name of the other device)` is called when a transfer ends, unless the notices are off.
    pub fn new(settings: Settings, finished: impl Fn(&str, &Status, &str) + Send + Sync + 'static) -> io::Result<Arc<Service>> {
        let recent_path = settings.folder.join("received.json");
        let options_path = settings.folder.join("options.json");
        let options: Value = std::fs::read_to_string(&options_path).ok().and_then(|text| serde_json::from_str(&text).ok()).unwrap_or_default();
        let me = Identity::load(&settings.folder, &settings.name, settings.kind)?;
        let recent = std::fs::read_to_string(&recent_path).ok().and_then(|text| serde_json::from_str(&text).ok()).unwrap_or_default();
        Ok(Arc::new(Service {
            peers: Peers::load(settings.folder.join("peers.json")), me, receiver: Receiver::new(settings.downloads), bluetooth: Bluetooth::new(settings.bluetooth),
            linking: Linking::default(), port: settings.port, everybody: settings.host.is_none(), host: settings.host.unwrap_or("0.0.0.0"), finished: Box::new(finished), near: Mutex::default(), sending: Mutex::default(),
            recent: Mutex::new(recent), recent_path, notices: AtomicBool::new(options["notices"] != json!(false)), on: AtomicBool::new(options["on"] != json!(false)), listening: Mutex::default(), options_path, wifi_error: Mutex::default(), asking: AtomicBool::default(), telling: AtomicBool::default(), connections: AtomicUsize::default(),
        }))
    }

    pub fn notices(&self) -> bool {
        self.notices.load(Ordering::SeqCst)
    }

    /// Whether to announce the end of the transfers. It is only of this device.
    pub fn set_notices(&self, on: bool) -> Result<()> {
        self.save_options(on, self.on())?;
        self.notices.store(on, Ordering::SeqCst);
        Ok(())
    }

    fn save_options(&self, notices: bool, on: bool) -> Result<()> {
        Ok(write_whole(&self.options_path, &json!({ "notices": notices, "on": on }).to_string())?)
    }

    pub fn on(&self) -> bool {
        self.on.load(Ordering::SeqCst)
    }

    /// Turned off, Hop leaves the port and the Bluetooth channel to another Hop of this computer, like the plugin of a Steam Deck.
    /// It stays that way until the person turns it on again.
    pub fn set_on(self: &Arc<Self>, on: bool) -> Result<()> {
        let mut listening = self.listening.lock().unwrap();
        if on == self.on() {
            return Ok(());
        }
        self.save_options(self.notices(), on)?;
        self.on.store(on, Ordering::SeqCst);
        log(if on { "turned on" } else { "turned off" });
        if on {
            *self.near.lock().unwrap() = Near::default();
            self.listen(&mut listening);
            return Ok(());
        }
        self.stop_linking();
        if let Some(job) = &*self.sending.lock().unwrap() {
            job.cancel();
        }
        // It wakes the thread that waits for connections.
        let host = if self.everybody { "127.0.0.1" } else { self.host };
        if listening.is_empty() || network::open(host, self.port).is_ok() {
            listening.drain(..).for_each(|thread| drop(thread.join()));
        }
        self.receiver.live().iter().for_each(|status| self.receiver.cancel(&status.id, &**self));
        self.bluetooth.released();
        Ok(())
    }

    fn ended(&self, way: &str, status: &Status, name: &str) {
        if self.notices() {
            (self.finished)(way, status, name);
        }
    }

    /// Begins to listen, over WiFi and over Bluetooth.
    pub fn start(self: &Arc<Self>) {
        if self.on() {
            self.listen(&mut self.listening.lock().unwrap());
        }
        if self.bluetooth.enabled {
            crate::bluetooth::start(self);
        }
    }

    fn listen(self: &Arc<Self>, listening: &mut Vec<thread::JoinHandle<()>>) {
        *self.wifi_error.lock().unwrap() = None;
        match TcpListener::bind((self.host, self.port)).and_then(|tcp| Ok((tcp, UdpSocket::bind((self.host, self.port))?))) {
            Ok((tcp, udp)) => {
                let (this, that) = (self.clone(), self.clone());
                listening.push(thread::spawn(move || this.accept(tcp)));
                listening.push(thread::spawn(move || that.answer(udp)));
            }
            Err(error) => {
                log(format_args!("WiFi server: {error}"));
                *self.wifi_error.lock().unwrap() = Some(error.to_string());
            }
        }
    }

    fn accept(self: Arc<Self>, tcp: TcpListener) {
        loop {
            let result = tcp.accept();
            if !self.on() {
                return;
            }
            let Ok((sock, from)) = result else {
                thread::sleep(Duration::from_millis(200));
                continue;
            };
            let _ = sock.set_nodelay(true);
            self.serve(sock, Some(from.ip()), None);
        }
    }

    /// Takes a connection, on its own thread.
    pub(crate) fn serve(self: &Arc<Self>, sock: TcpStream, address: Option<IpAddr>, bluetooth: Option<String>) {
        if self.connections.fetch_add(1, Ordering::SeqCst) >= MAX_CONNECTIONS {
            drop(Slot(&self.connections));
            return;
        }
        let this = self.clone();
        thread::spawn(move || {
            let _slot = Slot(&this.connections);
            // The other side sees the connection close.
            if let Err(error) = this.handle(sock, address.map(|ip| ip.to_string()), bluetooth.as_deref()) {
                if bluetooth.is_some() && !matches!(&error, Error::Net(error) if error.kind() == io::ErrorKind::UnexpectedEof) {
                    this.bluetooth.trouble(&error);
                }
            }
        });
    }

    fn handle(self: &Arc<Self>, sock: TcpStream, address: Option<String>, bluetooth: Option<&str>) -> Result<()> {
        let mut link = Link::answer(sock, &self.me, self.peers.ids(), IDLE)?;
        if let Some(der) = link.certificate() {
            let peer = fingerprint(&der);
            if self.peers.get(&peer).is_none() {
                return Ok(());
            }
            if let Some(address) = address {
                self.peers.worked_at(&peer, &address);
            }
            if let Some(address) = bluetooth {
                self.peers.bluetooth_at(&peer, address);
                self.met(&peer, true);
            }
            return self.receiver.handle(link, &peer, &**self);
        }
        if self.linking.open() {
            return self.answer_link(link, address, bluetooth);
        }
        read_message(&mut link, &["pair"])?;
        send_message(&mut link, "reject", json!({ "reason": "pair_closed" }))?;
        link.finish();
        Ok(())
    }

    fn answer(self: Arc<Self>, udp: UdpSocket) {
        let mut data = [0; 512];
        let _ = udp.set_read_timeout(Some(Duration::from_millis(500)));
        while self.on() {
            let Ok((size, from)) = udp.recv_from(&mut data) else { continue };
            let Some(question) = network::question(&data[..size]) else { continue };
            let mut about = json!({ "hop": 1, "name": self.me.name, "kind": self.me.kind, "port": self.port });
            about["id"] = json!(self.me.id);
            about["bluetooth"] = json!(self.bluetooth.usable());
            let _ = udp.send_to(about.to_string().as_bytes(), from);
            if let Some(id) = question["id"].as_str() {
                self.heard(id, question["bluetooth"] != json!(false));
            }
        }
    }

    pub fn name_of(&self, id: &str) -> String {
        self.peers.get(id).map(|peer| peer.name).unwrap_or_default()
    }

    // Which ways are ready

    fn look_near(&self) {
        let peers: Vec<_> = self.peers.all().into_iter().filter(|peer| peer.way != "bluetooth").collect();
        if !peers.is_empty() {
            let wanted = peers.iter().map(|peer| peer.id.clone()).collect();
            let found = discover(Search {
                time: seconds(2), addresses: peers.into_iter().flat_map(|peer| peer.addresses).collect(), everybody: self.everybody, port: self.port,
                about: Some(json!({ "id": self.me.id, "bluetooth": self.bluetooth.usable() })), wanted: &wanted, times: 3,
            });
            found.iter().for_each(|(id, info)| self.heard(id, info.bluetooth));
        }
        self.near.lock().unwrap().asks += 1;
    }

    /// It answered over WiFi, or asked: either way WiFi goes from there to here.
    fn heard(&self, id: &str, bluetooth: bool) {
        if self.peers.get(id).is_some() {
            let mut near = self.near.lock().unwrap();
            near.heard.insert(id.into(), Instant::now());
            if bluetooth { near.without.remove(id); } else { near.without.insert(id.into()); }
        }
    }

    pub(crate) fn met(&self, id: &str, answered: bool) {
        self.near.lock().unwrap().reached.insert(id.into(), (answered, Instant::now()));
    }

    /// When WiFi does not reach a device, or is not to be used, only Bluetooth itself can tell whether it is on there.
    /// It takes a few seconds, more when nobody answers.
    fn ask_bluetooth(self: &Arc<Self>) {
        let bonded = self.bluetooth.paired();
        let mut near = self.near.lock().unwrap();
        if !self.bluetooth.usable() {
            near.reached.clear();
            return;
        }
        let mut due = vec![];
        for peer in self.peers.all() {
            if peer.way == "auto" && !near.silent(&peer.id, DOUBT) {
                near.reached.remove(&peer.id);          // it says over WiFi whether its Bluetooth is on
            } else if peer.way == "bluetooth" || (peer.way == "auto" && near.asks > 0) {
                let asked = near.reached.get(&peer.id).is_some_and(|(answered, when)| when.elapsed() <= if *answered { GREET } else { GONE });
                if !asked && peer.bluetooth.is_some_and(|address| bonded.contains(&address)) {
                    due.push(peer.id);
                }
            }
        }
        drop(near);
        if !due.is_empty() && Busy::take(&self.asking) {
            let this = self.clone();
            thread::spawn(move || {
                let _busy = Busy(&this.asking);
                due.iter().for_each(|id| this.greet(id));
            });
        }
    }

    fn greet(&self, id: &str) {
        let began = Instant::now();
        let mut answered = false;
        for _ in 0..2 {                         // the two can be calling each other at the same time
            if self.transferring() {
                return;
            }
            answered = answered || self.bluetooth.greet(self, id);
        }
        let before = self.near.lock().unwrap().reached.get(id).copied();
        if answered || before.is_none_or(|(_, when)| when < began) {     // unless it connected in the meantime
            self.met(id, answered);
        }
    }

    fn transferring(&self) -> bool {
        self.sending.lock().unwrap().as_ref().is_some_and(|job| !job.over()) || !self.receiver.live().is_empty()
    }

    /// The ways to use with it, the one a transfer would take now (WiFi when it answers, or else Bluetooth), and those
    /// that cannot be used: turned off here or there, or without an answer. While it is not known it is neither.
    fn ways(&self, near: &Near, peer: &Peer, bonded: bool) -> (Vec<&'static str>, Option<&'static str>, Vec<&'static str>) {
        let wifi = near.over_wifi(&peer.id);
        let ways: Vec<&'static str> = match peer.way.as_str() {
            "wifi" => vec!["wifi"],
            "bluetooth" => vec!["bluetooth"],
            _ => [("wifi", !peer.addresses.is_empty()), ("bluetooth", bonded)].into_iter().filter(|way| way.1).map(|way| way.0).collect(),
        };
        let reached = if peer.way == "bluetooth" || wifi != Some(true) { near.reached.get(&peer.id).map(|answer| answer.0) } else { None };
        let no_bluetooth = !bonded || !self.bluetooth.usable() || reached == Some(false) || (wifi == Some(true) && near.without.contains(&peer.id));
        let off: Vec<_> = ways.iter().copied().filter(|way| if *way == "wifi" { wifi == Some(false) } else { no_bluetooth }).collect();
        let way = if ways.contains(&"wifi") && wifi != Some(false) {
            wifi.map(|_| "wifi")
        } else {
            (ways.contains(&"bluetooth") && !off.contains(&"bluetooth") && reached == Some(true)).then_some("bluetooth")
        };
        (ways, way, off)
    }

    /// What the window shows. It asks for it all the time while it is open, and that is what makes Hop look around.
    pub fn state(self: &Arc<Self>) -> Value {
        if !self.on() {
            return json!({ "on": false });
        }
        let peers = self.peers.all();
        let bonded = self.bluetooth.paired();
        let address = if self.everybody { network::own_address() } else { Some(self.host.into()) };
        let look = {
            let mut near = self.near.lock().unwrap();
            near.address = address.clone();
            near.looked = true;
            if near.told.is_none_or(|when| when.elapsed() > TELL) {
                let untold: Vec<_> = peers.iter().filter(|peer| !peer.told).map(|peer| peer.id.clone()).collect();
                if !untold.is_empty() {
                    self.tell(&mut near, untold);
                }
            }
            let due = !peers.is_empty() && near.asked.is_none_or(|when| when.elapsed() > NEAR);
            if due {
                if near.asked.is_none_or(|when| when.elapsed() > 4 * NEAR) {      // the window was closed: what was known is old
                    near.asks = 0;
                    near.reached.clear();
                }
                near.asked = Some(Instant::now());
            }
            due
        };
        if look {
            let this = self.clone();
            thread::spawn(move || this.look_near());
        }
        self.ask_bluetooth();
        let near = self.near.lock().unwrap();
        let shown: Vec<_> = peers.iter().map(|peer| {
            let bonded = peer.bluetooth.as_ref().is_some_and(|address| bonded.contains(address));
            let (ways, way, off) = self.ways(&near, peer, bonded);
            json!({ "id": peer.id, "name": peer.name, "kind": peer.kind, "use": peer.way, "told": peer.told, "bonded": bonded, "ways": ways, "way": way, "off": off })
        }).collect();
        // What arrives comes the way its device connected the last time.
        let receiving: Vec<_> = self.receiver.live().into_iter().map(|status| {
            let peer = peers.iter().find(|peer| peer.id == status.peer);
            let mut shown = json!(status);
            shown["name"] = json!(peer.map(|peer| &peer.name));
            shown["route"] = json!(peer.and_then(|peer| peer.last.as_ref()));
            shown
        }).collect();
        let sending = self.sending.lock().unwrap().as_ref().map(|job| {
            let mut shown = json!(job.status());
            shown["name"] = json!(self.name_of(job.peer()));
            shown
        });
        json!({
            "on": true, "name": self.me.name, "port": self.port, "address": address, "wifi_error": *self.wifi_error.lock().unwrap(), "bluetooth": self.bluetooth.state(), "peers": shown,
            "sending": sending, "receiving": receiving, "recent": *self.recent.lock().unwrap(), "linking": self.linking.state(),
        })
    }

    // Sending

    pub fn send(self: &Arc<Self>, id: &str, paths: Vec<PathBuf>) -> Result<()> {
        let Some(peer) = self.peers.get(id) else { return hop("not_paired") };
        let mut sending = self.sending.lock().unwrap();
        if sending.as_ref().is_some_and(|job| !job.over()) {
            return hop("busy");
        }
        let job = Arc::new(Sending::new(id, &paths)?);
        *sending = Some(job.clone());
        drop(sending);
        let mut routes: Vec<Route> = vec![];
        if peer.way != "bluetooth" {
            let (this, id) = (self.clone(), id.to_string());
            routes.push(("wifi", Box::new(move || network::connect(&this.me, &this.peers, &id, this.port, this.everybody))));
        }
        if peer.way == "bluetooth" || (peer.way == "auto" && self.bluetooth.usable()) {
            let (this, id) = (self.clone(), id.to_string());
            routes.push(("bluetooth", Box::new(move || this.bluetooth.connect(&this, &id, false))));
        }
        let this = self.clone();
        thread::spawn(move || {
            let mut status = job.run(&routes);
            if status.error.as_deref() == Some("unreachable") && peer.way != "auto" {
                status.error = Some(format!("only_{}", peer.way));          // the person can change it
                job.explain(status.error.clone());
            }
            this.ended("sent", &status, &peer.name);
        });
        Ok(())
    }

    /// The person has seen the result of the last transfer.
    pub fn clear(&self) {
        self.sending.lock().unwrap().take_if(|job| job.over());
    }

    pub fn cancel(&self, id: &str) {
        match self.sending.lock().unwrap().as_ref().filter(|job| job.status().id == id) {
            Some(job) => return job.cancel(),
            None => {}
        }
        self.receiver.cancel(id, self);
    }

    // What was received

    /// Where a received file is.
    pub fn received_path(&self, id: &str, name: &str) -> Result<(PathBuf, u64)> {
        let recent = self.recent.lock().unwrap();
        match recent.iter().find(|item| item.id == id && item.names.iter().any(|other| other == name)) {
            Some(item) => Ok((self.receiver.folder.join(name), item.time)),
            None => hop("not_found"),
        }
    }

    /// Sends one received file to the Recycle Bin or the trash and takes it off the list. The window has asked the person.
    pub fn delete(&self, id: &str, name: &str) -> Result<()> {
        let (path, time) = self.received_path(id, name)?;
        match library::still_received(&path, time) {
            Some(true) => crate::system::recycle(&path)?,
            Some(false) => return hop("replaced"),
            None => {}
        }
        let mut recent = self.recent.lock().unwrap();
        for item in recent.iter_mut().filter(|item| item.id == id) {
            item.names.retain(|other| other != name);
        }
        recent.retain(|item| !item.names.is_empty());
        self.save_recent(&recent);
        Ok(())
    }

    fn save_recent(&self, recent: &[Recent]) {
        if let Err(error) = write_whole(&self.recent_path, &json!(recent).to_string()) {
            log(format_args!("received files: {error}"));
        }
    }

    // The way that the two use

    pub fn choose(self: &Arc<Self>, id: &str, way: &str) -> Result<()> {
        if !USES.contains(&way) {
            return hop("not_found");
        }
        self.peers.choose(id, way);
        let mut near = self.near.lock().unwrap();
        near.reached.remove(id);
        self.tell(&mut near, vec![id.into()]);
        Ok(())
    }

    /// Tells what the person chose, over whichever way answers.
    fn tell(self: &Arc<Self>, near: &mut Near, ids: Vec<String>) {
        if self.transferring() || !Busy::take(&self.telling) {
            return;
        }
        near.told = Some(Instant::now());
        let this = self.clone();
        thread::spawn(move || {
            let _busy = Busy(&this.telling);
            for id in ids {
                let told = network::connect(&this.me, &this.peers, &id, this.port, this.everybody).and_then(|link| this.tell_one(link, &id)).or_else(|error| {
                    if this.bluetooth.usable() { this.bluetooth.connect(&this, &id, true).and_then(|link| this.tell_one(link, &id)) } else { Err(error) }
                });
                if let Err(error) = told {
                    log(format_args!("the way to use was not told: {error}"));
                }
            }
        });
    }

    fn tell_one(&self, mut link: Link, id: &str) -> Result<()> {
        let Some(peer) = self.peers.get(id) else { return Ok(()) };
        send_message(&mut link, "use", json!({ "use": peer.way, "change": peer.change }))?;
        let answer = read_message(&mut link, &["use"])?;
        self.agree(id, &answer["use"], &answer["change"]).map(|_| ())
    }

    pub fn forget(&self, id: &str) {
        self.peers.remove(id);
    }
}

impl Host for Service {
    fn received(&self, status: Status) {
        if matches!(status.state, "running" | "waiting") {
            return;                     // the window looks at those by itself
        }
        let peer = self.peers.get(&status.peer);
        let name = peer.as_ref().map(|peer| peer.name.clone()).unwrap_or_default();
        if status.state == "done" {
            let mut recent = self.recent.lock().unwrap();
            if recent.iter().any(|item| item.id == status.id) {
                return;                 // the same transfer, asked about again
            }
            recent.insert(0, Recent { id: status.id.clone(), from: name.clone(), names: status.names.clone(), way: peer.and_then(|peer| peer.last), time: library::now() });
            recent.truncate(RECENT);
            self.save_recent(&recent);
        }
        self.ended("received", &status, &name);
    }

    fn agree(&self, peer: &str, way: &Value, change: &Value) -> Result<(String, u32)> {
        match (way.as_str(), change.as_u64()) {
            (Some(way), Some(change)) if USES.contains(&way) && change < 1 << 31 => self.peers.agree(peer, way, change as u32, self.me.id.as_str() < peer).map_or_else(|| hop("protocol"), Ok),
            _ => hop("protocol"),
        }
    }
}
