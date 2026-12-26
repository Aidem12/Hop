//! Bluetooth, for when WiFi does not answer. See "Bluetooth" in docs/protocol.md.
use crate::linking::Near;
use crate::send::IDLE;
use crate::service::{log, Service};
use crate::tls::Link;
use crate::wire::*;
use serde_json::{json, Value};
use std::ffi::c_void;
use std::io;
use std::mem::size_of;
use std::net::TcpStream;
use std::os::windows::io::FromRawSocket;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};
use windows::core::{Ref, BOOL, GUID};
use windows::Devices::Bluetooth::Advertisement::{BluetoothLEAdvertisementReceivedEventArgs, BluetoothLEAdvertisementWatcher, BluetoothLEScanningMode, BluetoothLEAdvertisementPublisher, BluetoothLEAdvertisementPublisherStatus, BluetoothLEManufacturerData};
use windows::Devices::Bluetooth::BluetoothAdapter;
use windows::Devices::Radios::RadioState;
use windows::Foundation::TypedEventHandler;
use windows::Storage::Streams::{DataReader, DataWriter};
use windows::Win32::Devices::Bluetooth::*;
use windows::Win32::Foundation::HANDLE;
use windows::Win32::Networking::WinSock::{accept, bind, closesocket, connect, listen, setsockopt, socket, WSAGetLastError, INVALID_SOCKET, SOCKADDR, SOCKET, SOCK_STREAM};

const CHANNEL: u32 = 27;
const SERVICE: GUID = GUID::from_u128(0x7b0f5b2e_64c1_4d0e_9a3b_0d5e6c1f4a27);      // what a phone publishes
const COMPANY: u16 = 0xffff;                                                        // the one for those that have none
const LOOK: Duration = Duration::from_secs(5);
const GREETING: Duration = Duration::from_secs(1);                                  // closing at once can lose what is on its way
const SHOWN: Duration = Duration::from_secs(180);                                   // the most it stays visible

/// Answers the system when a device wants to pair: the number, and whether the person says that it is the same.
static CONFIRM: Mutex<Option<Arc<dyn Fn(String) -> bool + Send + Sync>>> = Mutex::new(None);

#[derive(Default)]
struct Shown {
    beacon: Option<BluetoothLEAdvertisementPublisher>,
    agent: isize,
    opened: bool,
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

fn failed() -> io::Error {
    io::Error::from_raw_os_error(unsafe { WSAGetLastError() }.0)
}

/// This computer's address and whether its Bluetooth is on; None without Bluetooth.
pub fn radio() -> windows::core::Result<(String, bool)> {
    let adapter = BluetoothAdapter::GetDefaultAsync()?.get()?;
    Ok((text_of(adapter.BluetoothAddress()?), adapter.GetRadioAsync()?.get()?.State()? == RadioState::On))
}

/// The devices paired with the system.
pub fn system_paired() -> Vec<String> {
    let wanted = BLUETOOTH_DEVICE_SEARCH_PARAMS { dwSize: size_of::<BLUETOOTH_DEVICE_SEARCH_PARAMS>() as u32, fReturnAuthenticated: true.into(), ..Default::default() };
    let mut info = BLUETOOTH_DEVICE_INFO { dwSize: size_of::<BLUETOOTH_DEVICE_INFO>() as u32, ..Default::default() };
    let mut all = vec![];
    unsafe {
        let Ok(search) = BluetoothFindFirstDevice(&wanted, &mut info) else { return all };
        loop {
            if info.fAuthenticated.as_bool() {
                all.push(text_of(info.Address.Anonymous.ullLong));
            }
            if BluetoothFindNextDevice(search, &mut info).is_err() {
                break;
            }
        }
        let _ = BluetoothFindDeviceClose(search);
    }
    all
}

fn new_socket() -> io::Result<SOCKET> {
    let sock = unsafe { socket(AF_BTH as i32, SOCK_STREAM, BTHPROTO_RFCOMM as i32) }.map_err(|_| failed())?;
    if sock == INVALID_SOCKET { Err(failed()) } else { Ok(sock) }
}

/// The same calls serve for any kind of socket, so from here on it is one like those of WiFi.
fn stream_of(sock: SOCKET) -> TcpStream {
    unsafe { TcpStream::from_raw_socket(sock.0 as _) }
}

const PLACE: i32 = size_of::<SOCKADDR_BTH>() as i32;

/// The Deck and the PC are always on the same channel; the one of a phone has to be looked up by its service.
fn open(address: &str, android: bool) -> io::Result<TcpStream> {
    let sock = new_socket()?;
    let place = SOCKADDR_BTH {
        addressFamily: AF_BTH, btAddr: number_of(address).ok_or(io::ErrorKind::InvalidInput)?, serviceClassId: if android { SERVICE } else { GUID::zeroed() },
        port: if android { 0 } else { CHANNEL },
    };
    unsafe {
        // Android turns down a connection without Bluetooth's own encryption.
        let _ = setsockopt(sock, SOL_RFCOMM as i32, SO_BTH_ENCRYPT as i32, Some(&1u32.to_ne_bytes()));
        if connect(sock, &place as *const _ as *const SOCKADDR, PLACE) != 0 {
            let error = failed();
            closesocket(sock);
            return Err(error);
        }
    }
    Ok(stream_of(sock))
}

/// Takes connections until something fails.
fn take(service: &Arc<Service>) -> io::Result<()> {
    let door = new_socket()?;
    let place = SOCKADDR_BTH { addressFamily: AF_BTH, port: CHANNEL, ..Default::default() };
    let result = unsafe {
        if bind(door, &place as *const _ as *const SOCKADDR, PLACE) != 0 || listen(door, 4) != 0 {
            Err(failed())
        } else {
            service.bluetooth.ready.store(true, Ordering::SeqCst);
            log("Bluetooth ready");
            loop {
                let (mut from, mut size) = (SOCKADDR_BTH::default(), PLACE);
                match accept(door, Some(&mut from as *mut _ as *mut SOCKADDR), Some(&mut size)) {
                    Ok(sock) if sock != INVALID_SOCKET => service.serve(stream_of(sock), None, Some(text_of({ from.btAddr } & 0xffff_ffff_ffff))),
                    _ => break Err(failed()),
                }
            }
        }
    };
    service.bluetooth.ready.store(false, Ordering::SeqCst);
    unsafe { closesocket(door) };
    result
}

pub fn start(service: &Arc<Service>) {
    let _ = std::net::UdpSocket::bind("127.0.0.1:0");       // makes Rust start Windows' sockets
    let service = service.clone();
    thread::spawn(move || loop {
        match radio() {
            Ok((address, on)) => {
                *service.me.bluetooth.lock().unwrap() = Some(address);
                service.bluetooth.system.on.store(on, Ordering::SeqCst);
                if on {
                    if let Err(error) = take(&service) {
                        service.bluetooth.trouble(&Error::Net(error));
                    }
                }
            }
            Err(error) => *service.bluetooth.problem.lock().unwrap() = Some(error.message()),
        }
        thread::sleep(Duration::from_secs(if service.bluetooth.on() { 10 } else { 3 }));   // off: it can be turned on at any moment
    });
}

unsafe extern "system" fn wants_to_pair(_: *const c_void, asked: *const BLUETOOTH_AUTHENTICATION_CALLBACK_PARAMS) -> BOOL {
    let asked = &*asked;
    let (address, method, number) = (asked.deviceInfo.Address, asked.authenticationMethod, asked.Anonymous.Numeric_Value);
    // The person takes a while, and Windows waits for this function.
    thread::spawn(move || {
        let confirm = CONFIRM.lock().unwrap().clone();
        // Without a number to compare it could be anybody.
        let accepted = method == BLUETOOTH_AUTHENTICATION_METHOD_NUMERIC_COMPARISON && confirm.is_some_and(|confirm| confirm(format!("{number:06}")));
        let answer = BLUETOOTH_AUTHENTICATE_RESPONSE {
            bthAddressRemote: address, authMethod: method, negativeResponse: !accepted as u8,
            Anonymous: BLUETOOTH_AUTHENTICATE_RESPONSE_0 { numericCompInfo: BLUETOOTH_NUMERIC_COMPARISON_INFO { NumericValue: number } },
        };
        let code = unsafe { BluetoothSendAuthenticationResponseEx(None, &answer) };
        log(format_args!("Bluetooth pairing: {} ({code})", if accepted { "accepted" } else { "turned down" }));
    });
    true.into()
}

impl Bluetooth {
    pub fn new(enabled: bool) -> Bluetooth {
        Bluetooth { enabled, ..Default::default() }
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
        // Windows would ask to pair with any other.
        let mut places: Vec<_> = peer.bluetooth.into_iter().filter(|address| paired.contains(address)).collect();
        if !known {
            places.extend(paired.into_iter().filter(|address| !places.contains(address)).collect::<Vec<_>>());
        }
        let mut last = io::Error::other("no Bluetooth device");
        for address in places {
            match open(&address, peer.kind == "android").and_then(|sock| Link::to(sock, &service.me, id, IDLE)) {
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
        let listen = || -> windows::core::Result<BluetoothLEAdvertisementWatcher> {
            let watcher = BluetoothLEAdvertisementWatcher::new()?;
            watcher.SetScanningMode(BluetoothLEScanningMode::Active)?;
            watcher.Received(&TypedEventHandler::new(move |_, args: Ref<BluetoothLEAdvertisementReceivedEventArgs>| {
                if let Some(near) = args.as_ref().and_then(|args| heard_from(args).ok().flatten()) {
                    let _ = says.send(near);
                }
                Ok(())
            }))?;
            watcher.Start()?;
            Ok(watcher)
        };
        let watcher = match listen() {
            Ok(watcher) => watcher,
            Err(error) => return log(format_args!("Bluetooth, looking for devices: {}", error.message())),
        };
        let (end, mut all) = (Instant::now() + time, Vec::<Near>::new());
        while going() && Instant::now() < end {
            let Ok(near) = heard.recv_timeout(Duration::from_millis(200)) else { continue };
            if !all.iter().any(|other| other.id == near.id) {
                log(format_args!("Bluetooth: {} with Hop", near.kind));
                all.push(near);
                change(all.clone());
            }
        }
        let _ = watcher.Stop();
    }

    /// To a device that is not linked yet. Just after pairing the systems, the first connection can fail.
    pub fn open_new(&self, address: &str) -> io::Result<TcpStream> {
        let mut tries = 0;
        loop {
            match open(address, false) {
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
            *CONFIRM.lock().unwrap() = Some(Arc::new(move |number| host.linking.bond(number)));
            unsafe {
                if BluetoothRegisterForAuthenticationEx(None, &mut shown.agent, Some(wants_to_pair), None) != 0 {
                    shown.agent = 0;
                    log("Bluetooth: the system will ask by itself");
                }
                shown.opened = !BluetoothIsDiscoverable(None).as_bool() && BluetoothEnableDiscovery(None, true).as_bool();
            }
            match advertise(service) {
                Ok(beacon) => shown.beacon = Some(beacon),
                Err(error) => *self.beacon_error.lock().unwrap() = Some(error.message()),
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
        if let Some(beacon) = shown.beacon.take() {
            let _ = beacon.Stop();
        }
        unsafe {
            if shown.agent != 0 {
                let _ = BluetoothUnregisterAuthentication(shown.agent);
                shown.agent = 0;
            }
            if std::mem::take(&mut shown.opened) {
                let _ = BluetoothEnableDiscovery(None, false);
            }
        }
        *CONFIRM.lock().unwrap() = None;
        *self.beacon_error.lock().unwrap() = None;
    }

    /// Makes the two systems pair. The other one must have its linking screen open.
    pub fn bond(&self, address: &str) -> Result<()> {
        let mut info = BLUETOOTH_DEVICE_INFO { dwSize: size_of::<BLUETOOTH_DEVICE_INFO>() as u32, ..Default::default() };
        info.Address.Anonymous.ullLong = number_of(address).unwrap_or(0);
        if !system_paired().iter().any(|other| other == address) {
            let code = unsafe { BluetoothAuthenticateDeviceEx(None, None::<HANDLE>, &mut info, None, MITMProtectionRequiredGeneralBonding) };
            if code != 0 {
                return Err(io::Error::from_raw_os_error(code as i32).into());
            }
        }
        *self.system.looked.lock().unwrap() = None;
        Ok(())
    }
}

fn heard_from(args: &BluetoothLEAdvertisementReceivedEventArgs) -> windows::core::Result<Option<Near>> {
    for part in args.Advertisement()?.ManufacturerData()? {
        if part.CompanyId()? == COMPANY {
            let buffer = part.Data()?;
            let mut data = vec![0; buffer.Length()? as usize];
            DataReader::FromBuffer(&buffer)?.ReadBytes(&mut data)?;
            return Ok(near_of(&data, args.BluetoothAddress()?));
        }
    }
    Ok(None)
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

fn advertise(service: &Service) -> windows::core::Result<BluetoothLEAdvertisementPublisher> {
    let writer = DataWriter::new()?;
    writer.WriteBytes(&beacon_of(service))?;
    let publisher = BluetoothLEAdvertisementPublisher::new()?;
    publisher.Advertisement()?.ManufacturerData()?.Append(&BluetoothLEManufacturerData::Create(COMPANY, &writer.DetachBuffer()?)?)?;
    publisher.Start()?;
    for _ in 0..20 {
        match publisher.Status()? {
            BluetoothLEAdvertisementPublisherStatus::Started => return Ok(publisher),
            BluetoothLEAdvertisementPublisherStatus::Aborted => break,
            _ => thread::sleep(Duration::from_millis(100)),
        }
    }
    Err(windows::core::Error::new(windows::Win32::Foundation::E_FAIL, "Windows did not start the advertisement"))
}
