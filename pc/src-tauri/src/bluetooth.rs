//! Bluetooth, for when WiFi does not answer. See "Bluetooth" in docs/protocol.md.
use crate::linking::Near;
use crate::send::IDLE;
use crate::service::{log, Service};
use crate::tls::Link;
use crate::wire::*;
use serde_json::{json, Value};
use std::io;
use std::net::TcpStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

#[cfg_attr(windows, path = "bluetooth/windows.rs")]
#[cfg_attr(target_os = "linux", path = "bluetooth/linux.rs")]
mod system;
#[cfg(target_os = "linux")]
pub use system::channel_in;
pub use system::{radio, system_paired};

const CHANNEL: u8 = 27;
const SERVICE: u128 = 0x7b0f5b2e_64c1_4d0e_9a3b_0d5e6c1f4a27;                      // what a phone publishes
const COMPANY: u16 = 0xffff;                                                        // the one for those that have none
const LOOK: Duration = Duration::from_secs(5);
const GREETING: Duration = Duration::from_secs(1);                                  // closing at once can lose what is on its way
const SHOWN: Duration = Duration::from_secs(180);                                   // the most it stays visible

/// Asks the person whether another device that wants to pair shows the same number.
type Confirm = Arc<dyn Fn(String) -> bool + Send + Sync>;

#[derive(Default)]
struct Shown {
    beacon: Option<system::Beacon>,
    door: Option<system::Door>,
    turn: u64,
}

/// What the system says.
#[derive(Default)]
struct System {
    on: AtomicBool,
    looking: AtomicBool,
    paired: Mutex<Vec<String>>,
    looked: Mutex<Option<Instant>>,
}

impl System {
    fn look(&self) {
        let on = radio().is_ok_and(|radio| radio.1);
        self.on.store(on, Ordering::SeqCst);
        let paired = system_paired();
        if on || !paired.is_empty() {
            *self.paired.lock().unwrap() = paired;      // turned off, the system can forget for a while who it is paired with
        }
        self.looking.store(false, Ordering::SeqCst);
    }
}

#[derive(Default)]
pub struct Bluetooth {
    /// Not in the tests.
    pub enabled: bool,
    ready: AtomicBool,
    system: Arc<System>,
    calling: Mutex<()>,             // there can only be one connection from here to each device
    problem: Mutex<Option<String>>,
    beacon_error: Mutex<Option<String>>,
    shown: Mutex<Shown>,
}

fn number_of(address: &str) -> Option<u64> {
    u64::from_str_radix(&address.replace(':', ""), 16).ok()
}

pub fn text_of(address: u64) -> String {
    address.to_be_bytes()[2..].iter().map(|byte| format!("{byte:02X}")).collect::<Vec<_>>().join(":")
}

pub fn start(service: &Arc<Service>) {
    let service = service.clone();
    thread::spawn(move || loop {
        if !service.on() {
            thread::sleep(Duration::from_millis(500));
            continue;
        }
        match radio() {
            Ok((address, on)) => {
                *service.me.bluetooth.lock().unwrap() = Some(address);
                service.bluetooth.system.on.store(on, Ordering::SeqCst);
                if on {
                    let result = system::take(|| {
                        service.bluetooth.ready.store(true, Ordering::SeqCst);
                        log("Bluetooth ready");
                    }, |sock, address| service.serve(sock, None, Some(address)), || service.on());
                    service.bluetooth.ready.store(false, Ordering::SeqCst);
                    if let Err(error) = result {
                        service.bluetooth.trouble(&Error::Net(error));
                    }
                }
            }
            Err(error) => *service.bluetooth.problem.lock().unwrap() = Some(error),
        }
        let again = Instant::now() + Duration::from_secs(if service.bluetooth.on() { 10 } else { 3 });      // off: it can be turned on at any moment
        while service.on() && Instant::now() < again {
            thread::sleep(Duration::from_millis(500));
        }
    });
}

impl Bluetooth {
    pub fn new(enabled: bool) -> Bluetooth {
        Bluetooth { enabled, ..Default::default() }
    }

    /// Waits until nothing listens over Bluetooth, after turning Hop off.
    pub fn released(&self) {
        let end = Instant::now() + Duration::from_secs(5);
        while self.ready.load(Ordering::SeqCst) && Instant::now() < end {
            thread::sleep(Duration::from_millis(50));
        }
    }

    pub fn usable(&self) -> bool {
        self.paired();              // looks again when what it knows is old
        self.ready.load(Ordering::SeqCst) && self.on()
    }

    pub fn trouble(&self, error: &Error) {
        log(format_args!("Bluetooth: {error}"));
        *self.problem.lock().unwrap() = Some(error.to_string());
    }

    pub fn state(&self) -> Value {
        json!({ "ready": self.usable(), "on": self.on(), "problem": *self.problem.lock().unwrap(), "beacon": self.shown.try_lock().is_ok_and(|shown| shown.beacon.is_some()),
            "beacon_error": *self.beacon_error.lock().unwrap() })
    }

    /// The addresses paired with the system. It never waits: what is old is looked up for the next time.
    pub fn paired(&self) -> Vec<String> {
        let mut looked = self.system.looked.lock().unwrap();
        if self.enabled && looked.is_none_or(|when| when.elapsed() > LOOK) && !self.system.looking.swap(true, Ordering::SeqCst) {
            *looked = Some(Instant::now());
            let system = self.system.clone();
            thread::spawn(move || system.look());
        }
        self.system.paired.lock().unwrap().clone()
    }

    fn on(&self) -> bool {
        self.system.on.load(Ordering::SeqCst)
    }

    /// Whether it answers now: connects and says nothing.
    pub fn greet(&self, service: &Service, id: &str) -> bool {
        let _calling = self.calling.lock().unwrap();
        match self.call(service, id, true) {
            Ok(link) => {
                thread::sleep(GREETING);
                drop(link);
                true
            }
            Err(error) => {
                *self.problem.lock().unwrap() = Some(format!("greeting: {error}"));
                false
            }
        }
    }

    /// To a paired device: where it was the last time, then, unless only `known`, each device paired in the system.
    pub fn connect(&self, service: &Service, id: &str, known: bool) -> Result<Link> {
        let _calling = self.calling.lock().unwrap();
        self.call(service, id, known)
    }

    fn call(&self, service: &Service, id: &str, known: bool) -> Result<Link> {
        let Some(peer) = service.peers.get(id) else { return hop("not_paired") };
        let paired = system_paired();
        // The system would ask to pair with any other.
        let mut places: Vec<_> = peer.bluetooth.into_iter().filter(|address| paired.contains(address)).collect();
        if !known {
            places.extend(paired.into_iter().filter(|address| !places.contains(address)).collect::<Vec<_>>());
        }
        let mut last = io::Error::other("no Bluetooth device");
        for address in places {
            match system::open(&address, peer.kind == "android").and_then(|sock| Link::to(sock, &service.me, id, IDLE)) {
                Ok(link) => {
                    service.peers.bluetooth_at(id, &address);
                    return Ok(link);
                }
                Err(error) => last = error,
            }
        }
        Err(last.into())
    }

    /// Listens for the devices that have their linking screen open; `change` gets the list every time it grows.
    pub fn nearby(&self, time: Duration, going: impl Fn() -> bool, change: impl Fn(Vec<Near>)) {
        self.paired();              // looks again when what it knows is old
        if !self.on() {
            return;
        }
        let (says, heard) = std::sync::mpsc::channel();
        // It listens until it is dropped.
        let _watcher = match system::listen(says) {
            Ok(watcher) => watcher,
            Err(error) => return log(format_args!("Bluetooth, looking for devices: {error}")),
        };
        let (end, mut all) = (Instant::now() + time, Vec::<Near>::new());
        while going() && Instant::now() < end {
            let Some(near) = heard.recv_timeout(Duration::from_millis(200)).ok().and_then(|(data, from)| near_of(&data, from)) else { continue };
            if !all.iter().any(|other| other.id == near.id) {
                log(format_args!("Bluetooth: {} with Hop", near.kind));
                all.push(near);
                change(all.clone());
            }
        }
    }

    /// To a device that is not linked yet. Just after pairing the systems, the first connection can fail.
    pub fn open_new(&self, address: &str) -> io::Result<TcpStream> {
        let mut tries = 0;
        loop {
            match system::open(address, false) {
                Err(error) if tries < 3 => {
                    log(format_args!("Bluetooth, connecting: {error}"));
                    tries += 1;
                    thread::sleep(Duration::from_secs(1));
                }
                result => return result,
            }
        }
    }

    /// While the linking screen is open: tells the devices around that Hop is here, and lets their systems pair with this one.
    pub fn show(&self, service: &Arc<Service>) {
        self.hide();
        if !self.usable() {
            return;
        }
        let turn = {
            let mut shown = self.shown.lock().unwrap();
            let host = service.clone();
            match system::open_door(Arc::new(move |number| host.linking.bond(number))) {
                Ok(door) => shown.door = Some(door),
                Err(error) => log(format_args!("Bluetooth, letting others pair: {error}")),
            }
            match system::advertise(&beacon_of(service)) {
                Ok(beacon) => shown.beacon = Some(beacon),
                Err(error) => {
                    log(format_args!("Bluetooth, being seen: {error}"));
                    *self.beacon_error.lock().unwrap() = Some(error);
                }
            }
            shown.turn += 1;
            shown.turn
        };
        let service = service.clone();
        thread::spawn(move || {
            thread::sleep(SHOWN);
            if service.bluetooth.shown.lock().unwrap().turn == turn {
                service.bluetooth.hide();
            }
        });
    }

    pub fn hide(&self) {
        let mut shown = self.shown.lock().unwrap();
        shown.turn += 1;
        (shown.beacon, shown.door) = (None, None);          // each one stops when it is dropped
        *self.beacon_error.lock().unwrap() = None;
    }

    /// Makes the two systems pair. The other one must have its linking screen open.
    pub fn bond(&self, address: &str) -> Result<()> {
        if !system_paired().iter().any(|other| other == address) {
            system::pair(address)?;
        }
        *self.system.looked.lock().unwrap() = None;
        Ok(())
    }
}

/// The other way of `beacon_of`; `from` is the address that sent it.
pub fn near_of(data: &[u8], from: u64) -> Option<Near> {
    if data.len() != 19 || !data.starts_with(b"HOP1") {
        return None;
    }
    let (kind, name) = match data[4] { 1 => ("deck", "Steam Deck"), 2 => ("pc", "PC"), _ => return None };
    let address = data[13..].iter().fold(0, |rest, &byte| rest << 8 | byte as u64);
    Some(Near { id: hex(&data[5..13]), name: name.into(), kind: kind.into(), address: None, port: 0, bluetooth: Some(text_of(if address == 0 { from } else { address })) })
}

/// What the others read to know that this is Hop: see "Pairing" in docs/protocol.md.
fn beacon_of(service: &Service) -> Vec<u8> {
    let address = service.me.bluetooth.lock().unwrap().as_deref().and_then(number_of).unwrap_or(0);
    [b"HOP1", &[2u8][..], &unhex(&service.me.id).unwrap_or_default()[..8], &address.to_be_bytes()[2..]].concat()
}
