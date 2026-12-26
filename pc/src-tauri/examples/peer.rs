//! Another device on this computer (127.0.0.2), to try the window: cargo run --example peer -- FOLDER
//! It says yes to linking. Its orders, one on each line: link, close, send FILE..., use WAY, state.
use hop::service::{Service, Settings};
use std::io::BufRead;
use std::path::PathBuf;
use std::thread;
use std::time::Duration;

fn main() {
    let folder = PathBuf::from(std::env::args().nth(1).expect("the folder"));
    let settings = Settings { name: "Test Deck".into(), kind: "deck", downloads: folder.join("Downloads"), folder, port: 48500, host: Some("127.0.0.2"), bluetooth: false };
    let hop = Service::new(settings, |way, status, name| println!("{way} {name} {}", serde_json::json!(status))).unwrap();
    hop.start();
    let linking = hop.clone();
    thread::spawn(move || loop {
        if linking.state()["linking"]["stage"] == "code" {
            println!("code {}", linking.state()["linking"]["code"]);
            linking.answer_linking(true);
        }
        thread::sleep(Duration::from_millis(500));
    });
    for line in std::io::stdin().lock().lines().map_while(Result::ok) {
        let words: Vec<&str> = line.split_whitespace().collect();
        let peer = hop.peers.all().first().map(|peer| peer.id.clone()).unwrap_or_default();
        match words[..] {
            ["link"] => hop.start_linking(),
            ["close"] => hop.stop_linking(),
            ["send", ..] => println!("{:?}", hop.send(&peer, words[1..].iter().map(PathBuf::from).collect()).err().map(|error| error.code().to_string())),
            ["use", way] => println!("{:?}", hop.choose(&peer, way).is_ok()),
            _ => println!("{}", hop.state()),
        }
    }
}
