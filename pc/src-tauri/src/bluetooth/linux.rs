//! Linux's Bluetooth: BlueZ over D-Bus for what the system knows, and the kernel's sockets for the connections.
use super::{number_of, text_of, Confirm, CHANNEL, COMPANY, SERVICE};
use crate::service::log;
use std::collections::HashMap;
use std::io;
use std::mem::{size_of, zeroed};
use std::net::TcpStream;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};
use zbus::blocking::{connection, Connection};
use zbus::zvariant::{ObjectPath, OwnedObjectPath, OwnedValue, Value};

const BLUEZ: &str = "org.bluez";
const ADAPTER: &str = "org.bluez.Adapter1";
const DEVICE: &str = "org.bluez.Device1";
const PLACE: &str = "/io/github/aidem12/hop";       // of the objects that BlueZ asks
const CONNECT: Duration = Duration::from_secs(10);
const PAIR: Duration = Duration::from_secs(35);     // the person has to compare the numbers
const LOOK: Duration = Duration::from_millis(500);

type Result<T> = std::result::Result<T, String>;
type Properties = HashMap<String, OwnedValue>;
type Objects = HashMap<OwnedObjectPath, HashMap<String, Properties>>;

fn said(error: zbus::Error) -> String {
    error.to_string()
}

// What the system knows

fn objects(bus: &Connection) -> zbus::Result<Objects> {
    bus.call_method(Some(BLUEZ), "/", Some("org.freedesktop.DBus.ObjectManager"), "GetManagedObjects", &())?.body().deserialize()
}

fn get<T: TryFrom<OwnedValue>>(from: &Properties, name: &str) -> Option<T> {
    from.get(name)?.try_clone().ok()?.try_into().ok()
}

fn set(bus: &Connection, path: &OwnedObjectPath, name: &str, value: bool) -> zbus::Result<()> {
    bus.call_method(Some(BLUEZ), path, Some("org.freedesktop.DBus.Properties"), "Set", &(ADAPTER, name, Value::from(value))).map(drop)
}

/// The adapter that is used: the first one, or in the tests the one that HOP_TEST_ADAPTER says.
fn adapter(all: &Objects) -> Result<(OwnedObjectPath, &Properties)> {
    let mut found: Vec<_> = all.iter().filter_map(|(path, item)| Some((path.clone(), item.get(ADAPTER)?))).collect();
    found.sort_by_key(|(path, item)| (!get::<bool>(item, "Powered").unwrap_or(false), path.to_string()));
    #[cfg(debug_assertions)]
    if let Ok(name) = std::env::var("HOP_TEST_ADAPTER") {
        found.retain(|(path, _)| path.ends_with(&name));
    }
    found.into_iter().next().ok_or_else(|| "this computer has no Bluetooth".into())
}

/// This computer's address and whether its Bluetooth is on.
pub fn radio() -> Result<(String, bool)> {
    let all = Connection::system().and_then(|bus| objects(&bus)).map_err(said)?;
    let (_, item) = adapter(&all)?;
    Ok((get(item, "Address").ok_or("no address")?, get(item, "Powered").unwrap_or(false)))
}

/// The devices paired with the system.
pub fn system_paired() -> Vec<String> {
    let Ok(all) = Connection::system().and_then(|bus| objects(&bus)) else { return vec![] };
    let Ok((path, _)) = adapter(&all) else { return vec![] };
    all.values().filter_map(|item| item.get(DEVICE)).filter(|item| get(item, "Paired") == Some(true) && get(item, "Adapter") == Some(path.clone()))
        .filter_map(|item| get(item, "Address")).collect()
}

// The connections

/// sockaddr_rc, for RFCOMM. Addresses go backwards.
#[repr(C)]
struct Rfcomm {
    family: libc::sa_family_t,
    address: [u8; 6],
    channel: u8,
}

/// sockaddr_l2, for L2CAP.
#[repr(C)]
struct L2cap {
    family: libc::sa_family_t,
    port: u16,
    address: [u8; 6],
    cid: u16,
    kind: u8,
}

const RFCOMM: i32 = 3;
const L2CAP: i32 = 0;
const SOL_BLUETOOTH: i32 = 274;
const BT_SECURITY: i32 = 4;
const HIGH: [u8; 2] = [3, 0];           // only with a pairing in which the numbers were compared
const SDP: u16 = 1;

fn backwards(address: &str) -> io::Result<[u8; 6]> {
    let bytes = number_of(address).ok_or(io::ErrorKind::InvalidInput)?.to_le_bytes();
    Ok(std::array::from_fn(|at| bytes[at]))
}

fn checked(result: i32) -> io::Result<i32> {
    if result < 0 { Err(io::Error::last_os_error()) } else { Ok(result) }
}

fn new_socket(kind: i32, protocol: i32, patience: Duration) -> io::Result<OwnedFd> {
    let sock = unsafe { OwnedFd::from_raw_fd(checked(libc::socket(libc::AF_BLUETOOTH, kind | libc::SOCK_CLOEXEC, protocol))?) };
    // They also limit how long it takes to connect.
    let time = libc::timeval { tv_sec: patience.as_secs() as _, tv_usec: 0 };
    for option in [libc::SO_SNDTIMEO, libc::SO_RCVTIMEO] {
        put(&sock, libc::SOL_SOCKET, option, &time)?;
    }
    Ok(sock)
}

fn put<T>(sock: &OwnedFd, level: i32, option: i32, value: &T) -> io::Result<()> {
    checked(unsafe { libc::setsockopt(sock.as_raw_fd(), level, option, value as *const T as _, size_of::<T>() as _) }).map(drop)
}

fn connect<T>(sock: &OwnedFd, place: &T) -> io::Result<()> {
    checked(unsafe { libc::connect(sock.as_raw_fd(), place as *const T as _, size_of::<T>() as _) }).map(drop)
}

/// The same calls serve for any kind of socket, so from here on it is one like those of WiFi.
fn stream_of(sock: OwnedFd) -> TcpStream {
    TcpStream::from(sock)
}

/// The Deck and the PC are always on the same channel; the one of a phone has to be looked up by its service.
pub fn open(address: &str, android: bool) -> io::Result<TcpStream> {
    let channel = if android { find_channel(address)? } else { CHANNEL };
    let sock = new_socket(libc::SOCK_STREAM, RFCOMM, CONNECT)?;
    connect(&sock, &Rfcomm { family: libc::AF_BLUETOOTH as _, address: backwards(address)?, channel })?;
    Ok(stream_of(sock))
}

/// The (type, value) pairs of an SDP data element list; None when it is cut.
fn elements(mut data: &[u8]) -> Option<Vec<(u8, &[u8])>> {
    let mut all = vec![];
    while let Some((&first, rest)) = data.split_first() {
        let (kind, size) = (first >> 3, first & 7);
        let (length, rest) = match size {
            0..=4 => (if kind == 0 { 0 } else { 1 << size }, rest),
            _ => {
                let (length, rest) = rest.split_at_checked(1 << (size - 5))?;
                (length.iter().fold(0, |all, &byte| all << 8 | byte as usize), rest)
            }
        };
        let (value, rest) = rest.split_at_checked(length)?;
        all.push((kind, value));
        data = rest;
    }
    Some(all)
}

/// The RFCOMM channel in the answer: a sequence of the RFCOMM UUID and a one-byte number.
pub fn channel_in(data: &[u8]) -> Option<u8> {
    let items = elements(data)?;
    if let [(3, uuid), (1, channel), ..] = items[..] {
        if uuid.ends_with(&[0, 3]) {
            return channel.last().copied();
        }
    }
    items.iter().filter(|(kind, _)| matches!(kind, 6 | 7)).find_map(|(_, value)| channel_in(value))
}

/// Asks the other device on which channel it has Hop.
fn find_channel(address: &str) -> io::Result<u8> {
    let sock = new_socket(libc::SOCK_SEQPACKET, L2CAP, CONNECT)?;
    connect(&sock, &L2cap { family: libc::AF_BLUETOOTH as _, port: SDP.to_le(), address: backwards(address)?, cid: 0, kind: 0 })?;
    let none = || io::Error::new(io::ErrorKind::NotFound, "no service");
    let (mut answer, mut more) = (vec![], vec![0]);
    for number in 1..33u16 {
        // The protocols (attribute 4) of the service, and where the last answer was cut.
        let body = [&[0x35, 0x11, 0x1c][..], &SERVICE.to_be_bytes(), &[2, 0, 0x35, 3, 9, 0, 4], &more].concat();
        let ask = [&[6][..], &number.to_be_bytes(), &(body.len() as u16).to_be_bytes(), &body].concat();
        checked(unsafe { libc::send(sock.as_raw_fd(), ask.as_ptr() as _, ask.len(), libc::MSG_NOSIGNAL) } as i32)?;
        let mut data = [0u8; 4096];
        let size = checked(unsafe { libc::recv(sock.as_raw_fd(), data.as_mut_ptr() as _, data.len(), 0) } as i32)? as usize;
        let data = &data[..size];
        if size < 8 || data[0] != 7 {
            return Err(none());
        }
        let (part, rest) = data[7..].split_at_checked(u16::from_be_bytes([data[5], data[6]]) as usize).ok_or_else(none)?;
        answer.extend_from_slice(part);
        if matches!(rest, [] | [0]) {
            return channel_in(&answer).ok_or_else(none);
        }
        more = rest.to_vec();
    }
    Err(none())
}

/// Takes connections until something fails or it is not `wanted` any more. `ready` is called once it listens.
pub fn take(ready: impl Fn(), each: impl Fn(TcpStream, String), wanted: impl Fn() -> bool) -> io::Result<()> {
    let door = new_socket(libc::SOCK_STREAM, RFCOMM, Duration::ZERO)?;
    #[allow(unused_mut)]
    let mut place = Rfcomm { family: libc::AF_BLUETOOTH as _, address: [0; 6], channel: CHANNEL };      // any adapter
    #[cfg(debug_assertions)]
    if std::env::var_os("HOP_TEST_ADAPTER").is_some() {
        place.address = backwards(&radio().map_err(io::Error::other)?.0)?;
    }
    checked(unsafe { libc::bind(door.as_raw_fd(), &place as *const _ as _, size_of::<Rfcomm>() as _) })?;
    checked(unsafe { libc::listen(door.as_raw_fd(), 4) })?;
    ready();
    let mut looked = Instant::now();
    while wanted() {
        let mut waits = libc::pollfd { fd: door.as_raw_fd(), events: libc::POLLIN, revents: 0 };
        let (mut from, mut size) = (unsafe { zeroed::<Rfcomm>() }, size_of::<Rfcomm>() as libc::socklen_t);
        match checked(unsafe { libc::poll(&mut waits, 1, 500) }) {
            Ok(0) if looked.elapsed() < super::LOOK => continue,
            // When the Bluetooth is turned off it says nothing here, so it looks now and then.
            Ok(0) if radio().is_ok_and(|radio| radio.1) => {
                looked = Instant::now();
                continue;
            }
            Ok(0) => return Err(io::Error::other("turned off")),
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
            Ok(_) => {}
        }
        let sock = checked(unsafe { libc::accept4(door.as_raw_fd(), &mut from as *mut _ as _, &mut size, libc::SOCK_CLOEXEC) })?;
        each(stream_of(unsafe { OwnedFd::from_raw_fd(sock) }), text_of(from.address.iter().rev().fold(0, |all, &byte| all << 8 | byte as u64)));
    }
    Ok(())
}

// Pairing the two systems

/// What BlueZ asks when a device wants to pair with this computer.
struct Agent(Confirm);

fn no<T>() -> zbus::fdo::Result<T> {
    Err(zbus::fdo::Error::AccessDenied("without a number to compare it could be anybody".into()))
}

#[zbus::interface(name = "org.bluez.Agent1")]
impl Agent {
    async fn request_confirmation(&self, _device: OwnedObjectPath, number: u32) -> zbus::fdo::Result<()> {
        let confirm = self.0.clone();
        // The person takes a while.
        let accepted = blocking::unblock(move || confirm(format!("{number:06}"))).await;
        log(format_args!("Bluetooth pairing: {}", if accepted { "accepted" } else { "turned down" }));
        if accepted { Ok(()) } else { no() }
    }
    fn request_pin_code(&self, _device: OwnedObjectPath) -> zbus::fdo::Result<String> {
        no()
    }
    fn request_passkey(&self, _device: OwnedObjectPath) -> zbus::fdo::Result<u32> {
        no()
    }
    fn request_authorization(&self, _device: OwnedObjectPath) -> zbus::fdo::Result<()> {
        no()
    }
    fn authorize_service(&self, _device: OwnedObjectPath, _service: String) -> zbus::fdo::Result<()> {
        no()
    }
    fn display_pin_code(&self, _device: OwnedObjectPath, _code: String) {}
    fn display_passkey(&self, _device: OwnedObjectPath, _number: u32, _typed: u16) {}
    fn cancel(&self) {}
    fn release(&self) {}
}

/// While it exists, this computer is visible and its pairings are asked to the person here. BlueZ forgets the agent when
/// its connection closes.
pub struct Door {
    bus: Option<Connection>,
    adapter: OwnedObjectPath,
    changed: Vec<&'static str>,
}

pub fn open_door(confirm: Confirm) -> Result<Door> {
    let start = || -> zbus::Result<Connection> {
        let bus = connection::Builder::system()?.serve_at(PLACE, Agent(confirm))?.build()?;
        let place = ObjectPath::try_from(PLACE)?;
        bus.call_method(Some(BLUEZ), "/org/bluez", Some("org.bluez.AgentManager1"), "RegisterAgent", &(&place, "DisplayYesNo"))?;
        bus.call_method(Some(BLUEZ), "/org/bluez", Some("org.bluez.AgentManager1"), "RequestDefaultAgent", &(&place,))?;
        Ok(bus)
    };
    let bus = start().map_err(said)?;
    let all = objects(&bus).map_err(said)?;
    let (path, item) = adapter(&all)?;
    let mut door = Door { bus: Some(bus), adapter: path, changed: vec![] };
    for name in ["Pairable", "Discoverable"] {
        if get(item, name) == Some(false) {
            set(door.bus.as_ref().unwrap(), &door.adapter, name, true).map_err(said)?;
            door.changed.push(name);
        }
    }
    Ok(door)
}

impl Drop for Door {
    fn drop(&mut self) {
        let Some(bus) = self.bus.take() else { return };
        for name in &self.changed {
            let _ = set(&bus, &self.adapter, name, false);
        }
        let _ = bus.close();
    }
}

/// Makes the two systems pair. Asking for a connection that needs it is enough: BlueZ's own order can choose the low energy
/// side of the other device, which is of no use here.
pub fn pair(address: &str) -> io::Result<()> {
    let sock = new_socket(libc::SOCK_STREAM, RFCOMM, PAIR)?;
    put(&sock, SOL_BLUETOOTH, BT_SECURITY, &HIGH)?;
    let result = connect(&sock, &Rfcomm { family: libc::AF_BLUETOOTH as _, address: backwards(address)?, channel: CHANNEL });
    drop(sock);
    // What counts is that they are paired, even if nobody took the connection.
    let end = Instant::now() + Duration::from_secs(3);
    while !system_paired().iter().any(|other| other == address) {
        if Instant::now() > end {
            return Err(result.err().unwrap_or_else(|| io::Error::other("the systems did not pair")));
        }
        thread::sleep(Duration::from_millis(200));
    }
    Ok(())
}

// The advertisements

/// Hears advertisements while it exists.
pub struct Watcher(Arc<AtomicBool>);

impl Drop for Watcher {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}

/// `says` gets the data of each advertisement with our company, and the address that sent it.
pub fn listen(says: Sender<(Vec<u8>, u64)>) -> Result<Watcher> {
    let bus = connection::Builder::system().and_then(|builder| builder.build()).map_err(said)?;
    let (path, _) = adapter(&objects(&bus).map_err(said)?).map(|(path, item)| (path, item.len()))?;
    let filter = HashMap::from([("Transport", Value::from("le")), ("DuplicateData", Value::from(true))]);
    let call = |name: &str| bus.call_method(Some(BLUEZ), &path, Some(ADAPTER), name, &()).map(drop);
    bus.call_method(Some(BLUEZ), &path, Some(ADAPTER), "SetDiscoveryFilter", &(filter,)).map(drop).and_then(|_| call("StartDiscovery")).map_err(said)?;
    let on = Arc::new(AtomicBool::new(true));
    let going = on.clone();
    thread::spawn(move || {
        while going.load(Ordering::SeqCst) {
            for item in objects(&bus).unwrap_or_default().values().filter_map(|item| item.get(DEVICE)) {
                // BlueZ remembers what a device said; it only has a strength while it is really heard.
                if get(item, "Adapter") != Some(path.clone()) || get::<i16>(item, "RSSI").is_none() {
                    continue;
                }
                let data = get::<HashMap<u16, OwnedValue>>(item, "ManufacturerData").and_then(|mut all| all.remove(&COMPANY)).and_then(|data| Vec::<u8>::try_from(data).ok());
                let from = get::<String>(item, "Address").as_deref().and_then(number_of);
                if let (Some(data), Some(from)) = (data, from) {
                    let _ = says.send((data, from));
                }
            }
            thread::sleep(LOOK);
        }
        let _ = bus.call_method(Some(BLUEZ), &path, Some(ADAPTER), "StopDiscovery", &());
        let _ = bus.close();
    });
    Ok(Watcher(on))
}

/// What BlueZ reads to advertise.
struct Said(Vec<u8>);

#[zbus::interface(name = "org.bluez.LEAdvertisement1")]
impl Said {
    #[zbus(property, name = "Type")]
    fn kind(&self) -> String {
        "peripheral".into()
    }
    #[zbus(property)]
    fn manufacturer_data(&self) -> HashMap<u16, Value<'static>> {
        HashMap::from([(COMPANY, Value::from(self.0.clone()))])
    }
    /// In milliseconds. With the usual 1.28 s, a phone that listens only now and then misses it.
    #[zbus(property)]
    fn min_interval(&self) -> u32 {
        100
    }
    #[zbus(property)]
    fn max_interval(&self) -> u32 {
        150
    }
    fn release(&self) {}
}

/// Advertises while it exists: BlueZ stops when its connection closes.
pub struct Beacon(Option<Connection>);

impl Drop for Beacon {
    fn drop(&mut self) {
        if let Some(bus) = self.0.take() {
            let _ = bus.close();
        }
    }
}

pub fn advertise(data: &[u8]) -> Result<Beacon> {
    let bus = connection::Builder::system().and_then(|builder| builder.serve_at(PLACE, Said(data.to_vec()))).and_then(|builder| builder.build()).map_err(said)?;
    let (path, _) = adapter(&objects(&bus).map_err(said)?).map(|(path, item)| (path, item.len()))?;
    let place = ObjectPath::try_from(PLACE).map_err(|error| error.to_string())?;
    bus.call_method(Some(BLUEZ), &path, Some("org.bluez.LEAdvertisingManager1"), "RegisterAdvertisement", &(place, HashMap::<&str, Value>::new())).map_err(said)?;
    Ok(Beacon(Some(bus)))
}
