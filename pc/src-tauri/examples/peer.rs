//! Another device on this computer (127.0.0.2), to try the window: cargo run --example peer -- FOLDER
//! It says yes to linking. Its orders, one on each line: link, pick (the first one found), close, send FILE..., use WAY, on, off, state.
//! HOP_TEST_BLUETOOTH=1 adds the real Bluetooth.
use hop::service::{Service, Settings};
use std::io::BufRead;
use std::path::PathBuf;
use std::thread;
use std::time::Duration;

fn main() {
    let folder = PathBuf::from(std::env::args().nth(1).expect("the folder"));
    let settings = Settings { name: "Test Deck".into(), kind: "deck", downloads: folder.join("Downloads"), folder, port: 48500, host: Some("127.0.0.2"), bluetooth: std::env::var_os("HOP_TEST_BLUETOOTH").is_some() };
    let hop = Service::new(settings, |way, status, name| println!("{way} {name} {}", serde_json::json!(status))).unwrap();
    hop.start();
    let linking = hop.clone();
    thread::spawn(move || loop {
        let now = linking.state()["linking"].clone();
        if now["stage"] == "code" || now["stage"] == "bluetooth" {
            println!("{} {}", now["stage"], now["code"]);
            linking.answer_linking(true);
        }
        thread::sleep(Duration::from_millis(500));
    });
    for line in std::io::stdin().lock().lines().map_while(Result::ok) {
        let words: Vec<&str> = line.split_whitespace().collect();
        let peer = hop.peers.all().first().map(|peer| peer.id.clone()).unwrap_or_default();
        match words[..] {
            ["link"] => hop.start_linking(),
            ["pick"] => println!("{:?}", hop.pick(hop.state()["linking"]["found"][0]["id"].as_str().unwrap_or_default()).is_ok()),
            ["close"] => hop.stop_linking(),
            ["send", ..] => println!("{:?}", hop.send(&peer, words[1..].iter().map(PathBuf::from).collect()).err().map(|error| error.code().to_string())),
            ["on"] | ["off"] => println!("turned {}: {}", words[0], hop.set_on(words[0] == "on").is_ok()),
            ["use", way] => println!("{:?}", hop.choose(&peer, way).is_ok()),
            _ => println!("{}", hop.state()),
        }
    }
}
