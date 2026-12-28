//! Hop with itself, on 127.0.0.x, and with the Python side of the Deck when HOP_PEER says its port.
use hop::identity::fingerprint;
use hop::receive::Status;
use hop::send::{Route, Sending, IDLE};
use hop::service::{Service, Settings};
use hop::tls::Link;
use hop::wire::{hex, sha256, Error};
use hop::{library, network, pairing};
use serde_json::{json, Value};
use std::io::{Read, Write};
use std::net::{Shutdown, TcpListener, TcpStream, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const PATIENCE: Duration = Duration::from_secs(3);
static PORT: AtomicU16 = AtomicU16::new(48600);

struct Device {
    service: Arc<Service>,
    host: &'static str,
    folder: PathBuf,
    ends: Arc<Mutex<Vec<(String, Status)>>>,
}

fn device(name: &str, host: &'static str, port: u16) -> Device {
    let folder = std::env::temp_dir().join(format!("hop-test-{port}-{name}"));
    let _ = std::fs::remove_dir_all(&folder);
    let ends = Arc::new(Mutex::new(vec![]));
    let said = ends.clone();
    let settings = Settings { name: name.into(), kind: "pc", folder: folder.join("id"), downloads: folder.join("in"), port, host: Some(host), bluetooth: false };
    let service = Service::new(settings, move |way, status, _| said.lock().unwrap().push((way.into(), status.clone()))).unwrap();
    service.start();
    Device { service, host, folder, ends }
}

fn two() -> (Device, Device) {
    let port = PORT.fetch_add(3, Ordering::SeqCst);
    (device("one", "127.0.0.1", port), device("two", "127.0.0.2", port))
}

fn until(what: &str, done: impl Fn() -> bool) {
    let end = Instant::now() + Duration::from_secs(12);
    while !done() {
        assert!(Instant::now() < end, "timed out: {what}");
        thread::sleep(Duration::from_millis(10));
    }
}

impl Device {
    fn linking(&self) -> Value {
        self.service.state()["linking"].clone()
    }
    fn port(&self) -> u16 {
        self.service.state()["port"].as_u64().unwrap() as u16
    }
    fn file(&self, name: &str, data: &[u8]) -> PathBuf {
        let folder = self.folder.join("out");
        std::fs::create_dir_all(&folder).unwrap();
        std::fs::write(folder.join(name), data).unwrap();
        folder.join(name)
    }
    fn received(&self) -> Vec<String> {
        let mut names: Vec<_> = std::fs::read_dir(self.folder.join("in")).map(|all| all.flatten().filter(|one| one.path().is_file()).map(|one| one.file_name().to_string_lossy().into_owned()).collect()).unwrap_or_default();
        names.sort();
        names
    }
    fn end(&self, way: &str) -> Option<Status> {
        self.ends.lock().unwrap().iter().rev().find(|end| end.0 == way).map(|end| end.1.clone())
    }
    fn sent(&self) -> Status {
        until("the end of the sending", || self.end("sent").is_some());
        self.end("sent").unwrap()
    }
}

/// Links them and puts where each one is, because on one computer both seem to be 127.0.0.1.
fn link(a: &Device, b: &Device, answers: (bool, bool)) -> (Value, Value) {
    a.service.start_linking();
    b.service.start_linking();
    until("searching", || a.linking()["looking"] == json!(false));
    a.service.pair_with(b.host.into(), a.port()).unwrap();
    until("the codes", || a.linking()["stage"] == "code" && b.linking()["stage"] == "code");
    assert_eq!(a.linking()["code"], b.linking()["code"]);
    assert_eq!((a.linking()["name"].as_str(), b.linking()["name"].as_str()), (Some("two"), Some("one")));
    a.service.answer_linking(answers.0);
    b.service.answer_linking(answers.1);
    let over = |one: &Device| one.linking()["stage"] == "done" || one.linking()["stage"] == "failed";
    until("the end of the linking", || over(a) && over(b));
    let result = (a.linking(), b.linking());
    a.service.stop_linking();
    b.service.stop_linking();
    if answers == (true, true) {
        a.service.peers.worked_at(&b.service.me.id, b.host);
        b.service.peers.worked_at(&a.service.me.id, a.host);
    }
    result
}

fn bytes(count: usize) -> Vec<u8> {
    (0..count).map(|at| (at * 7 % 251) as u8).collect()
}

#[test]
fn links_and_sends() {
    let (a, b) = two();
    assert_eq!(link(&a, &b, (true, true)).0["stage"], "done");
    let big = bytes(5_000_000);
    let files = vec![a.file("foto ñ.jpg", &big), a.file("nada", b""), a.file("dos.bin", b"dos")];
    a.service.send(&b.service.me.id, files.clone()).unwrap();
    let end = a.sent();
    assert_eq!((end.state, end.done, end.finished, end.route), ("done", 5_000_003, 3, Some("wifi")));
    until("the end there", || b.end("received").is_some());
    assert_eq!(b.received(), ["dos.bin", "foto ñ.jpg", "nada"]);
    assert_eq!(std::fs::read(b.folder.join("in/foto ñ.jpg")).unwrap(), big);
    assert_eq!(b.service.state()["recent"][0]["names"], json!(["foto ñ.jpg", "nada", "dos.bin"]));

    // Again: nothing is overwritten. The other way too.
    a.ends.lock().unwrap().clear();
    a.service.send(&b.service.me.id, vec![files[2].clone()]).unwrap();
    assert_eq!(a.sent().state, "done");
    assert_eq!(b.received(), ["dos (2).bin", "dos.bin", "foto ñ.jpg", "nada"]);
    b.service.send(&a.service.me.id, vec![b.file("vuelta.txt", b"hola")]).unwrap();
    assert_eq!(b.sent().state, "done");
    assert_eq!(a.received(), ["vuelta.txt"]);

    assert_eq!(a.service.send(&b.service.me.id, vec![a.folder.clone()]).unwrap_err().code(), "not_file");
    assert_eq!(a.service.send(&b.service.me.id, vec![a.folder.join("no")]).unwrap_err().code(), "not_found");
    assert_eq!(a.service.send("x", files).unwrap_err().code(), "not_paired");

    // Without notices it arrives the same, and nobody is told.
    a.service.set_notices(false).unwrap();
    let told = a.ends.lock().unwrap().len();
    b.ends.lock().unwrap().clear();
    b.service.send(&a.service.me.id, vec![b.file("callado.txt", b"hola")]).unwrap();
    assert_eq!(b.sent().state, "done");
    until("it in the list", || a.service.state()["recent"][0]["names"] == json!(["callado.txt"]));
    thread::sleep(Duration::from_millis(200));
    assert_eq!(a.ends.lock().unwrap().len(), told);

    // It is all there after closing.
    let again = Service::new(Settings { name: "one".into(), kind: "pc", folder: a.folder.join("id"), downloads: a.folder.join("in"), port: 1, host: Some("127.0.0.1"), bluetooth: false }, |_, _, _| {}).unwrap();
    assert_eq!(again.me.id, a.service.me.id);
    assert_eq!(again.name_of(&b.service.me.id), "two");
    assert_eq!(again.state()["recent"][0]["names"], json!(["callado.txt"]));
    assert!(!again.notices() && b.service.notices());
}

#[test]
fn both_have_to_say_yes() {
    let (a, b) = two();
    let (left, right) = link(&a, &b, (true, false));
    assert_eq!((left["error"].as_str(), right["error"].as_str()), (Some("pair_refused"), Some("pair_refused")));
    assert!(a.service.peers.all().is_empty() && b.service.peers.all().is_empty());
}

#[test]
fn waits_for_the_other_screen() {
    let (a, b) = two();
    let pick = || {
        a.service.start_linking();
        until("searching", || a.linking()["looking"] == json!(false));
        a.service.pair_with(b.host.into(), a.port()).unwrap();
        until("the notice", || a.linking() == json!({ "stage": "wait", "closed": true }));
    };
    pick();
    a.service.stop_linking();                           // the person does not want it any more
    thread::sleep(Duration::from_millis(1700));
    b.service.start_linking();
    thread::sleep(Duration::from_millis(1700));
    assert_eq!(b.linking()["stage"], "search");
    b.service.stop_linking();

    pick();
    b.service.start_linking();
    until("the codes", || a.linking()["stage"] == "code" && b.linking()["stage"] == "code");
    a.service.stop_linking();                           // the code goes away on the other one too
    until("the end there", || b.linking() == json!({ "stage": "failed", "error": "pair_refused" }));
    assert!(a.service.peers.all().is_empty() && b.service.peers.all().is_empty());
}

#[test]
fn strangers_are_turned_down() {
    let (a, b) = two();
    let port = a.port();
    let p256 = [0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07];       // the only kind of key in the protocol
    assert!(a.service.me.der.windows(10).any(|part| part == p256));
    let pair = || pairing::ask(&mut Link::to_pair(network::open(b.host, port).unwrap(), PATIENCE).unwrap(), &a.service.me, &|_, _, _| Ok(true));
    assert_eq!(pair().unwrap_err().code(), "pair_closed");               // its linking screen is closed

    // Somebody that connects and goes does not end the linking.
    b.service.start_linking();
    drop(Link::to_pair(network::open(b.host, port).unwrap(), PATIENCE).unwrap());
    drop(network::open(b.host, port).unwrap());
    thread::sleep(Duration::from_millis(200));
    assert_eq!(b.linking()["stage"], "search");
    b.service.stop_linking();

    // A certificate that it does not know, and a device that is not the one that was looked for.
    let mut link = match Link::to(network::open(b.host, port).unwrap(), &a.service.me, &b.service.me.id, PATIENCE) { Ok(link) => link, Err(_) => return };
    assert!(hop::wire::read_message(&mut link, &["offer"]).is_err());
    assert!(Link::to(network::open(b.host, port).unwrap(), &a.service.me, &fingerprint(b"other"), PATIENCE).is_err());
}

/// Lets `limit` bytes through and then goes silent, like a WiFi that is gone, or closes.
fn worse(to: (&'static str, u16), limit: usize, closes: bool) -> TcpStream {
    let door = TcpListener::bind("127.0.0.1:0").unwrap();
    let ours = TcpStream::connect(door.local_addr().unwrap()).unwrap();
    let (mut near, mut far) = (door.accept().unwrap().0, TcpStream::connect(to).unwrap());
    let (mut back, mut there) = (near.try_clone().unwrap(), far.try_clone().unwrap());
    thread::spawn(move || {
        let (mut data, mut left) = ([0; 8192], limit);
        while let Ok(count) = near.read(&mut data) {
            if count == 0 || (count > left && closes) {
                let _ = far.shutdown(Shutdown::Both);
                let _ = near.shutdown(Shutdown::Both);
                return;
            }
            if count <= left {
                left -= count;
                if far.write_all(&data[..count]).is_err() { return }
            } else {
                left = 0;
            }
        }
    });
    thread::spawn(move || { let _ = std::io::copy(&mut there, &mut back); });
    ours
}

fn route(a: &Device, b: &Device, name: &'static str, limit: Option<usize>, closes: bool) -> Route {
    let (service, id, host, port) = (a.service.clone(), b.service.me.id.clone(), b.host, a.port());
    (name, Box::new(move || {
        let sock = match limit { Some(limit) => worse((host, port), limit, closes), None => network::open(host, port)? };
        Link::to(sock, &service.me, &id, Duration::from_secs(1)).map_err(Error::Net)
    }))
}

#[test]
fn a_cut_transfer_goes_on_where_it_was() {
    let (a, b) = two();
    link(&a, &b, (true, true));
    let big = bytes(9_000_000);
    for closes in [true, false] {
        let job = Sending::new(&b.service.me.id, &[a.file("uno.bin", b"1"), a.file("big.bin", &big)]).unwrap();
        let end = job.run(&[route(&a, &b, "wifi", Some(4_000_000), closes), route(&a, &b, "bluetooth", None, false)]);
        assert_eq!((end.state, end.route, end.done), ("done", Some("bluetooth"), 9_000_001));
        let name = if closes { "in/big.bin" } else { "in/big (2).bin" };
        assert_eq!(sha256(&[&std::fs::read(b.folder.join(name)).unwrap()[..]]), sha256(&[&big[..]]));
    }
    assert_eq!(std::fs::read_dir(b.folder.join("in/.hop-partial")).unwrap().count(), 0);
}

/// Without WiFi what is sent stays in this computer until there is no more room for it.
#[test]
fn notices_soon_that_nothing_gets_out() {
    let (a, b) = two();
    link(&a, &b, (true, true));
    let (service, id, host, port) = (a.service.clone(), b.service.me.id.clone(), b.host, a.port());
    let (stuck, next) = (Arc::new(Mutex::new(None)), Arc::new(Mutex::new(None)));
    let (since, until) = (stuck.clone(), next.clone());
    let wifi: Route = ("wifi", Box::new(move || {
        let door = TcpListener::bind("127.0.0.1:0")?;
        let ours = TcpStream::connect(door.local_addr()?)?;
        let (mut near, mut far, since) = (door.accept()?.0, TcpStream::connect((host, port))?, since.clone());
        let mut back = (far.try_clone()?, near.try_clone()?);
        thread::spawn(move || {
            let (mut data, mut left) = ([0; 8192], 2_000_000);
            while left > 0 {
                let count = near.read(&mut data).unwrap();
                far.write_all(&data[..count]).unwrap();
                left -= count.min(left);
            }
            *since.lock().unwrap() = Some(Instant::now());
            thread::sleep(IDLE * 3);           // open, but nobody reads
        });
        thread::spawn(move || { let _ = std::io::copy(&mut back.0, &mut back.1); });
        Link::to(ours, &service.me, &id, PATIENCE).map_err(Error::Net)
    }));
    let other = route(&a, &b, "bluetooth", None, false);
    let bluetooth: Route = ("bluetooth", Box::new(move || {
        until.lock().unwrap().get_or_insert_with(Instant::now);
        (other.1)()
    }));
    let end = Sending::new(&b.service.me.id, &[a.file("big.bin", &vec![7; 60_000_000])]).unwrap().run(&[wifi, bluetooth]);
    assert_eq!((end.state, end.route), ("done", Some("bluetooth")));
    let took = next.lock().unwrap().unwrap() - stuck.lock().unwrap().unwrap();
    assert!(took < IDLE + PATIENCE, "{took:?}");          // it waits once, not twice
}

#[test]
fn turned_off_it_leaves_its_place_to_another() {
    let (a, b) = two();
    link(&a, &b, (true, true));
    let (service, port) = (&b.service, a.port());
    let ports = || TcpListener::bind((b.host, port)).and_then(|tcp| Ok((tcp, UdpSocket::bind((b.host, port))?)));
    service.set_notices(false).unwrap();
    assert!(ports().is_err());
    for _ in 0..3 {
        service.set_on(false).unwrap();
        assert_eq!(service.state(), json!({ "on": false }));
        drop(ports().unwrap());                                  // free as soon as it returns
        let settings = Settings { name: "two".into(), kind: "pc", folder: b.folder.join("id"), downloads: b.folder.join("in"), port, host: Some(b.host), bluetooth: false };
        let again = Service::new(settings, |_, _, _| {}).unwrap();
        again.start();
        assert!(!again.on() && !again.notices() && ports().is_ok());
        service.set_on(true).unwrap();
        assert_eq!((&service.state()["on"], &service.state()["wifi_error"]), (&json!(true), &json!(null)));
        assert!(ports().is_err());
    }
    let taken = { service.set_on(false).unwrap(); ports().unwrap() };
    service.set_on(true).unwrap();
    assert!(service.state()["wifi_error"].is_string());         // the other one is still there
    drop(taken);
    service.set_on(false).unwrap();
    service.set_on(true).unwrap();
    a.service.send(&service.me.id, vec![a.file("x.bin", b"1")]).unwrap();
    assert_eq!((a.sent().state, b.received()), ("done", vec!["x.bin".to_string()]));
}

#[test]
fn turning_it_off_cancels_what_is_going_on() {
    for sender in [true, false] {
        let (a, b) = two();
        link(&a, &b, (true, true));
        a.service.send(&b.service.me.id, vec![a.file("big.bin", &vec![7; 300_000_000])]).unwrap();
        until("the transfer", || b.service.state()["receiving"][0]["done"].as_u64().is_some_and(|done| done > 0));
        if sender { &a } else { &b }.service.set_on(false).unwrap();
        until("the end of the receiving", || b.end("received").is_some());
        // When it is the other one that is turned off, nobody is there to say why, and this one insists for a while.
        let began = Instant::now();
        while a.end("sent").is_none() && began.elapsed() < Duration::from_secs(60) {
            thread::sleep(Duration::from_millis(50));
        }
        assert_eq!((a.sent().state, b.end("received").unwrap().state), (if sender { "cancelled" } else { "failed" }, "cancelled"));
        assert!(b.received().is_empty());
    }
}

#[test]
fn cancels_from_each_side() {
    let (a, b) = two();
    link(&a, &b, (true, true));
    let file = a.file("big.bin", &vec![7; 300_000_000]);
    for from_here in [true, false] {
        a.ends.lock().unwrap().clear();
        b.ends.lock().unwrap().clear();
        a.service.send(&b.service.me.id, vec![file.clone()]).unwrap();
        until("some of it", || b.service.state()["receiving"][0]["done"].as_u64().unwrap_or(0) > 1_000_000);
        let id = a.service.state()["sending"]["id"].as_str().unwrap().to_string();
        if from_here { a.service.cancel(&id) } else { b.service.cancel(&id) }
        assert_eq!(a.sent().state, "cancelled", "{from_here}");
        until("the end there", || b.end("received").is_some());
        assert_eq!(b.end("received").unwrap().state, "cancelled");
        assert!(b.received().is_empty());
        a.service.clear();
        assert_eq!(a.service.state()["sending"], Value::Null);
    }
}

#[test]
fn a_file_that_changed_is_not_sent() {
    let (a, b) = two();
    link(&a, &b, (true, true));
    let path = a.file("x.txt", b"before");
    let job = Sending::new(&b.service.me.id, &[path.clone()]).unwrap();
    std::fs::write(&path, b"other").unwrap();
    let end = job.run(&[route(&a, &b, "wifi", None, false)]);
    assert_eq!((end.state, end.error.as_deref()), ("failed", Some("changed")));
    assert!(b.received().is_empty());
}

#[test]
fn the_two_use_the_same_way() {
    let (a, b) = two();
    link(&a, &b, (true, true));
    let uses = || (a.service.peers.all()[0].clone(), b.service.peers.all()[0].clone());
    a.service.choose(&b.service.me.id, "bluetooth").unwrap();
    until("the other one", || { let (x, y) = uses(); x.told && x.way == "bluetooth" && y.way == "bluetooth" && y.told });
    b.service.choose(&a.service.me.id, "wifi").unwrap();
    until("the first one", || { let (x, y) = uses(); y.told && x.way == "wifi" && y.way == "wifi" });
    assert_eq!(a.service.choose(&b.service.me.id, "cable").unwrap_err().code(), "not_found");

    // It says that WiFi is what a transfer would take.
    until("WiFi", || a.service.state()["peers"][0]["way"] == "wifi");
    assert_eq!(a.service.state()["peers"][0]["ways"], json!(["wifi"]));
}

#[test]
fn deletes_only_what_was_received() {
    let (a, b) = two();
    link(&a, &b, (true, true));
    a.service.send(&b.service.me.id, vec![a.file("hop-test-1.txt", b"1"), a.file("hop-test-2.txt", b"2")]).unwrap();
    until("the end there", || b.end("received").is_some());
    let id = b.end("received").unwrap().id;
    assert_eq!(b.service.delete(&id, "other.txt").unwrap_err().code(), "not_found");
    b.service.delete(&id, "hop-test-1.txt").unwrap();
    assert_eq!(b.received(), ["hop-test-2.txt"]);
    assert_eq!(b.service.state()["recent"][0]["names"], json!(["hop-test-2.txt"]));
    assert_eq!(library::still_received(&b.folder.join("in/hop-test-2.txt"), library::now() - 500), Some(false));
    std::fs::remove_file(b.folder.join("in/hop-test-2.txt")).unwrap();
    b.service.delete(&id, "hop-test-2.txt").unwrap();                    // it was already gone
    assert_eq!(b.service.state()["recent"], json!([]));
}

#[test]
fn reads_what_a_deck_sends() {
    // As bluetooth.beacon_of makes it on the Deck.
    let beacon = [&b"HOP1\x01"[..], &[0xab; 8], &[0x14, 0xd4, 0x24, 0x00, 0x0a, 0xff]].concat();
    let near = hop::bluetooth::near_of(&beacon, 1).unwrap();
    assert_eq!((near.id.as_str(), near.kind.as_str(), near.bluetooth.as_deref()), ("abababababababab", "deck", Some("14:D4:24:00:0A:FF")));
    let unknown = [&beacon[..13], &[0; 6]].concat();
    assert_eq!(hop::bluetooth::near_of(&unknown, 0x0102_0304_0506).unwrap().bluetooth.as_deref(), Some("01:02:03:04:05:06"));
    assert!(hop::bluetooth::near_of(&beacon[..18], 1).is_none() && hop::bluetooth::near_of(&[0; 19], 1).is_none());
}

/// On Linux, Hop reads by itself on which channel a phone has it.
#[cfg(target_os = "linux")]
#[test]
fn finds_the_channel_of_a_phone() {
    // A list with one service: L2CAP, then RFCOMM on channel 7.
    let answer = [0x35, 0x11, 0x35, 0x0f, 0x09, 0x00, 0x04, 0x35, 0x0a, 0x35, 0x03, 0x19, 0x01, 0x00, 0x35, 0x03, 0x19, 0x00, 0x03];
    assert_eq!(hop::bluetooth::channel_in(&answer), None);
    let answer = [0x35, 0x13, 0x35, 0x11, 0x09, 0x00, 0x04, 0x35, 0x0c, 0x35, 0x03, 0x19, 0x01, 0x00, 0x35, 0x05, 0x19, 0x00, 0x03, 0x08, 0x07];
    assert_eq!(hop::bluetooth::channel_in(&answer), Some(7));
    assert_eq!(hop::bluetooth::channel_in(&answer[..20]), None);
    assert_eq!(hop::bluetooth::channel_in(&[0x35]), None);
}

#[test]
fn names() {
    for (name, safe) in [("../../x.txt", "_.._x.txt"), ("C:\\a", "C__a"), ("con", "_con"), ("NUL.txt", "_NUL.txt"), ("com1.log", "_com1.log"), ("común.txt", "común.txt"),
        ("a. . ", "a"), ("...", "file"), ("", "file"), ("a\u{202e}gpj.exe", "a_gpj.exe"), (".bashrc", "bashrc"), ("x:y", "x_y")] {
        assert_eq!(library::safe_name(name), safe, "{name:?}");
    }
    let long = library::safe_name(&format!("{}.jpg", "ñ".repeat(300)));
    assert!(long.len() <= 240 && long.ends_with("ñ.jpg"));
    assert_eq!(library::split("a.tar.gz"), ("a.tar", ".gz"));
}

fn order(port: u16, word: &str) -> TcpStream {
    let mut sock = TcpStream::connect(("127.0.0.1", port + 1)).unwrap();
    sock.set_read_timeout(Some(Duration::from_secs(20))).unwrap();
    sock.write_all(format!("{word}\n").as_bytes()).unwrap();
    sock
}

fn told(port: u16, word: &str) -> String {
    let mut text = String::new();
    order(port, word).read_to_string(&mut text).unwrap();
    text
}

/// deck/tests/peer.py: what the Deck runs.
#[test]
fn speaks_with_the_deck() {
    let Some(port) = std::env::var("HOP_PEER").ok().and_then(|port| port.parse::<u16>().ok()) else {
        return eprintln!("skipped: the Python side is not running (HOP_PEER)");
    };
    let (a, b) = two();
    let codes = Mutex::new(vec![]);
    let confirm = |code: &str, _: &hop::identity::Peer, _: &mut dyn FnMut() -> bool| { codes.lock().unwrap().push(code.to_string()); Ok(true) };
    let deck = pairing::ask(&mut Link::to_pair(network::open("127.0.0.1", port).unwrap(), PATIENCE).unwrap(), &a.service.me, &confirm).unwrap();
    assert_eq!((deck.name.as_str(), deck.kind.as_str(), deck.bluetooth.as_deref()), ("Test Deck", "deck", Some("AA:BB:CC:DD:EE:FF")));
    assert_eq!(codes.lock().unwrap()[0], told(port, "code"));
    a.service.peers.add(deck.clone());
    thread::sleep(Duration::from_millis(300));

    let to = || -> Route {
        let (service, id) = (a.service.clone(), deck.id.clone());
        ("wifi", Box::new(move || Link::to(network::open("127.0.0.1", port)?, &service.me, &id, PATIENCE).map_err(Error::Net)))
    };
    let cut: Route = { let (service, id) = (a.service.clone(), deck.id.clone()); ("wifi", Box::new(move || Link::to(worse(("127.0.0.1", port), 2_000_000, false), &service.me, &id, PATIENCE).map_err(Error::Net))) };
    let big = bytes(5_000_000);
    let end = Sending::new(&deck.id, &[a.file("foto ñ.jpg", &big), a.file("nada", b"")]).unwrap().run(&[cut, to()]);
    assert_eq!((end.state, end.error), ("done", None));
    let files: Value = serde_json::from_str(&told(port, "files")).unwrap();
    assert_eq!(files.as_array().unwrap().len(), 2);
    assert_eq!(files[0]["sha256"], json!(hex(&sha256(&[&big[..]]))));

    let link = |way: &str, change: u32| {
        let mut link = to().1().unwrap();
        hop::wire::send_message(&mut link, "use", json!({ "use": way, "change": change })).unwrap();
        let answer = hop::wire::read_message(&mut link, &["use"]).unwrap();
        (answer["use"].as_str().unwrap().to_string(), answer["change"].as_u64().unwrap())
    };
    assert_eq!(link("wifi", 3), ("wifi".to_string(), 3));
    assert_eq!(link("bluetooth", 2), ("wifi".to_string(), 3));           // an older choice

    // The other way: the Deck speaks first, over a connection opened from here.
    let sock = order(port, "send");
    let answer = Link::answer(sock, &a.service.me, a.service.peers.ids(), PATIENCE).unwrap();
    assert_eq!(answer.certificate().map(|der| fingerprint(&der)), Some(deck.id.clone()));
    a.service.receiver.handle(answer, &deck.id, &*a.service).unwrap();
    assert_eq!(a.end("received").unwrap().state, "done");
    assert_eq!(a.received(), ["dos.bin", "uno.bin", "vacío.txt"]);
    assert_eq!(std::fs::read(a.folder.join("in/uno.bin")).unwrap(), bytes(3_000_000));

    let mut link = Link::answer(order(port, "pair"), &b.service.me, b.service.peers.ids(), PATIENCE).unwrap();
    let peer = pairing::answer(&mut link, &b.service.me, &confirm).unwrap();
    link.finish();
    assert_eq!(peer.id, deck.id);
    assert_eq!(codes.lock().unwrap().last().unwrap(), &told(port, "code"));
}

#[test]
fn a_picture_by_its_bytes() {
    let folder = std::env::temp_dir().join("hop-test-pictures");
    std::fs::create_dir_all(&folder).unwrap();
    let write = |name: &str, data: &[u8]| -> PathBuf { let path = Path::new(&folder).join(name); std::fs::write(&path, data).unwrap(); path };
    assert_eq!(library::picture(&write("a.png", b"\x89PNG\r\n\x1a\nrest of the picture")).unwrap().len(), 27);
    assert!(library::picture(&write("b.png", b"<svg onload=x>")).is_err());
    assert!(library::picture(&write("c.png", b"")).is_err());
}
