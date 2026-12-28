import base64
import os
import socket
import ssl
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from backend import bluetooth, network, receive, rfcomm, service
from backend.library import Library
from backend.service import Service
from backend.wire import HopError

# Stands in for rfcomm.py: Unix sockets with the name of the address, and the same way of handing them over.
FAKE = '''
import socket, sys
parent = socket.socket(fileno=int(sys.argv[2]))
if sys.argv[1] == "listen":
    server = socket.socket(socket.AF_UNIX)
    server.bind("ROOT/listen"); server.listen(2)
    parent.sendall(b"ready\\n" + b" " * 11)
    while True:
        sock, _ = server.accept()
        with sock: socket.send_fds(parent, [b"AA:BB:CC:DD:EE:FF"], [sock.fileno()])
if sys.argv[3] == "00:00:00:00:00:01": sys.exit("no service")
sock = socket.socket(socket.AF_UNIX); sock.connect("PEER/listen")
socket.send_fds(parent, [sys.argv[3].encode()], [sock.fileno()])
'''


class ServiceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        for patch in (mock.patch.object(receive, "RESERVE", 0), mock.patch.object(bluetooth, "bluetoothctl", lambda *_: "Powered: yes"),
                      mock.patch.object(network, "CONNECT_SECONDS", 1), mock.patch.object(network, "gateway", lambda: None)):
            patch.start()
            self.addCleanup(patch.stop)

    def service(self, name):
        home = self.root / name
        (home / "Downloads").mkdir(parents=True)
        ended = []
        service = Service(name, home, home / "settings", lambda *what: ended.append(what), port=0)
        service.ended = ended
        service.start(bluetooth_on=False)
        self.addCleanup(service.stop)
        return service

    def wait(self, condition, seconds=8):
        deadline = time.time() + seconds
        while not condition():
            self.assertLess(time.time(), deadline, "timed out")
            time.sleep(.01)

    def link(self, a, b, answers=(True, True)):
        with mock.patch.object(network, "discover", lambda **_: {}):
            a.start_pairing()
            b.start_pairing()
        a.pair_with("127.0.0.1", b.server.port)
        self.wait(lambda: a.pairing["stage"] == b.pairing["stage"] == "code")
        self.assertEqual(a.pairing["code"], b.pairing["code"])
        a.answer_pairing(answers[0])
        b.answer_pairing(answers[1])
        self.wait(lambda: {a.pairing["stage"], b.pairing["stage"]} <= {"done", "failed"})
        stages = a.pairing["stage"], b.pairing["stage"]
        a.stop_pairing()
        b.stop_pairing()
        return stages

    def over(self, a, b):
        """a finds b on its own port (both cannot have the real one on this computer)."""
        real = network.connect
        patch = mock.patch.object(network, "connect", lambda i, p, peer: real(
            i, p, peer, b.server.port if peer == b.identity.id else a.server.port))
        patch.start()
        self.addCleanup(patch.stop)

    def test_a_stranger_does_not_end_the_pairing(self):
        a, b = self.service("deck"), self.service("phone")
        with mock.patch.object(network, "discover", lambda **_: {}):
            a.start_pairing()
            b.start_pairing()
        with network.wrap(network.pairing_context(), socket.create_connection(("127.0.0.1", b.server.port))):
            pass
        time.sleep(.3)
        self.assertEqual(b.pairing["stage"], "search")
        a.pair_with("127.0.0.1", b.server.port)
        self.wait(lambda: a.pairing["stage"] == b.pairing["stage"] == "code")
        code = b.pairing["code"]
        c = self.service("other")
        with self.assertRaises((HopError, OSError)):
            network.pair(c.identity, c.peers, "127.0.0.1", lambda *_: True, b.server.port)
        self.assertEqual((b.pairing["stage"], b.pairing["code"]), ("code", code))
        a.answer_pairing(True)
        b.answer_pairing(True)
        self.wait(lambda: a.pairing["stage"] == b.pairing["stage"] == "done")

    def test_waits_for_the_other_screen_and_takes_the_code_away(self):
        a, b = self.service("deck"), self.service("phone")
        with mock.patch.object(network, "discover", lambda **_: {}):
            a.start_pairing()
            a.pair_with("127.0.0.1", b.server.port)
            self.wait(lambda: a.pairing == {"stage": "wait", "closed": True})
            b.start_pairing()
        self.wait(lambda: a.pairing["stage"] == b.pairing["stage"] == "code")
        a.stop_pairing()                # the code goes away on the other one too
        self.wait(lambda: b.pairing == {"stage": "failed", "error": "pair_refused"})
        self.assertEqual((a.peers.items, b.peers.items), ({}, {}))
        b.stop_pairing()

    def test_goes_on_looking_and_keeps_what_it_found(self):
        one = lambda name: {"name": name, "kind": "pc", "address": "192.0.2.1", "port": 1, "bluetooth": True}
        answers = iter([{}, {"b" * 64: one("Second")}, {"a" * 64: one("First")}])
        a = self.service("deck")
        with mock.patch.object(network, "discover", lambda **_: next(answers, {})), mock.patch.object(service, "LOOK_SECONDS", .05):
            a.start_pairing()
            self.assertEqual(a.pairing["found"], [])
            self.wait(lambda: [found["name"] for found in a.pairing["found"]] == ["First", "Second"])
            time.sleep(.2)
            self.assertEqual(len(a.pairing["found"]), 2)
            a.stop_pairing()
            time.sleep(.2)

    def test_beacon_only_while_pairing(self):
        said, fake = self.root / "said", self.root / "bluetoothctl"
        a = self.service("deck")
        a.identity.bluetooth = "AA:BB:CC:DD:EE:FF"
        a.bluetooth.ready = True
        for answer in ("Advertising object registered", "Failed to register advertisement: test"):
            said.unlink(missing_ok=True)
            fake.write_text(f"#!/bin/sh\nwhile read -r line; do echo \"$line\" >> {said}; "
                            f"[ \"$line\" = 'advertise on' ] && echo '{answer}'; done\n")
            fake.chmod(0o755)
            with mock.patch.object(bluetooth.shutil, "which", lambda _: str(fake)), \
                    mock.patch.object(bluetooth, "BEACON_SECONDS", .1), mock.patch.object(network, "discover", lambda **_: {}):
                a.start_pairing()
                self.wait(lambda: a.state()["bluetooth"]["beacon"] or a.state()["bluetooth"]["beacon_error"])
            state = a.state()["bluetooth"]
            self.assertEqual(state["beacon"], "registered" in answer)
            self.assertEqual("Failed to register" in (state["beacon_error"] or ""), "Failed" in answer)
            data = "0x48 0x4f 0x50 0x31 0x01 " + " ".join(f"0x{b:02x}" for b in bytes.fromhex(a.identity.id)[:8])
            self.assertIn(f"manufacturer 0xffff {data} 0xaa 0xbb 0xcc 0xdd 0xee 0xff\n", said.read_text())
            process = a.bluetooth.beacon
            a.stop_pairing()
            self.assertIsNotNone(process.poll())
            self.assertFalse(a.state()["bluetooth"]["beacon"])
        # Visible only meanwhile, and left as it was when it already was.
        for before, hidden in (("Discoverable: no", True), ("Discoverable: yes", False)):
            said.unlink(missing_ok=True)
            asked = []
            with mock.patch.object(bluetooth.shutil, "which", lambda _: str(fake)), \
                    mock.patch.object(bluetooth, "bluetoothctl", lambda *words: asked.append(words) or before), \
                    mock.patch.object(bluetooth, "BEACON_SECONDS", .1):
                a.bluetooth.show(b"HOP1")
                self.assertIn("discoverable on\n", said.read_text())
                self.assertNotIn(("discoverable", "off"), asked)
                a.bluetooth.show(None)
                a.bluetooth.show(None)
            self.assertEqual(asked.count(("discoverable", "off")), int(hidden))

    def test_a_phone_pairs_with_the_system(self):
        said, fake = self.root / "said", self.root / "bluetoothctl"
        fake.write_text(f"""#!/bin/sh
while read -r line; do echo "$line" >> {said}
case "$line" in "advertise on") printf 'Advertising object registered\\n\\033[0;91m[agent]\\033[0m Confirm passkey 001234 (yes/no): ';;
yes) printf '[agent] Accept pairing (yes/no): ';; esac; done
""")
        fake.chmod(0o755)
        a = self.service("deck")
        a.bluetooth.ready = True
        for accepted in (True, False):
            said.unlink(missing_ok=True)
            with mock.patch.object(bluetooth.shutil, "which", lambda _: str(fake)), \
                    mock.patch.object(bluetooth, "BEACON_SECONDS", .1), mock.patch.object(network, "discover", lambda **_: {}):
                a.start_pairing()
                self.wait(lambda: a.state()["pairing"] == {"stage": "bluetooth", "code": "001234"})
            a.answer_pairing(accepted)
            self.wait(lambda: said.read_text().endswith("yes\nno\n" if accepted else "advertise on\nno\n"))
            self.assertEqual(a.state()["pairing"]["stage"], "search")
            a.stop_pairing()
        self.assertFalse(a._bond("123456"))      # nobody is looking

    def test_pair_send_and_state(self):
        a, b = self.service("deck"), self.service("phone")
        self.assertEqual(self.link(a, b), ("done", "done"))
        self.over(a, b)
        (a.library.folders["downloads"] / "x.txt").write_bytes(b"hello")
        a.send(b.identity.id, [{"place": "downloads", "id": "x.txt"}])
        self.wait(lambda: a.ended and b.ended)
        self.assertEqual(
            (b.library.folders["downloads"] / "x.txt").read_bytes(), b"hello")
        self.assertEqual((a.ended[0][0], a.ended[0][1]["state"], a.ended[0][2]), ("sent", "done", "phone"))
        self.assertEqual((len(b.ended), b.ended[0][0], b.ended[0][1]["names"]), (1, "received", ["x.txt"]))
        state = b.state()
        self.assertEqual((a.state()["peers"][0]["last"], state["peers"][0]["last"]), ("wifi", "wifi"))
        self.assertEqual((state["recent"][0]["from"], state["receiving"], state["pairing"]), ("deck", [], None))
        self.assertEqual(state["recent"][0]["way"], "wifi")
        self.assertEqual(b._read_recent(), state["recent"])       # still there after a restart
        transfer, path = state["recent"][0]["id"], b.library.folders["downloads"] / "x.txt"
        (path.parent / "mine.txt").write_text("not received")
        for wrong in ((transfer, "mine.txt"), ("other", "x.txt"), (transfer, "../x.txt"), (transfer, None)):
            with self.assertRaises(HopError):
                b.delete(*wrong)
        b.recent[0]["time"] -= 3600                      # as if another file had taken the name later
        with self.assertRaisesRegex(HopError, "replaced"):
            b.delete(transfer, "x.txt")
        self.assertTrue(path.exists())
        b.recent[0]["time"] += 3600
        b.delete(transfer, "x.txt")
        self.assertFalse(path.exists())
        self.assertTrue((path.parent / "mine.txt").exists())
        self.assertEqual((b.state()["recent"], b._read_recent()), ([], []))
        b.recent_path.write_text('[{"id": 1}, 2]')
        self.assertEqual(b._read_recent(), [])
        self.assertEqual(a.state()["sending"]["state"], "done")
        a.clear()
        self.assertIsNone(a.state()["sending"])

    def test_without_notices_it_arrives_the_same(self):
        a, b = self.service("deck"), self.service("phone")
        self.link(a, b)
        self.over(a, b)
        shot = self.root / "deck" / "Downloads" / "x.txt"
        shot.write_text("x")
        self.assertTrue(b.state()["notices"])
        b.set_notices(False)
        a.send(b.identity.id, [{"place": "downloads", "id": "x.txt"}])
        self.wait(lambda: a.ended and b.state()["recent"])
        time.sleep(.2)
        self.assertEqual((a.ended[0][1]["state"], b.ended, b.state()["notices"]), ("done", [], False))
        self.assertFalse(Service("phone", self.root / "phone", self.root / "phone" / "settings", port=0).notices)

    def test_turned_off_it_leaves_its_place_to_another(self):
        a, b = self.service("deck"), self.service("phone")
        self.link(a, b)
        self.over(a, b)
        port, script = b.server.port, self.root / "listen.py"
        script.write_text(FAKE.replace("ROOT", str(self.root)))

        def ports():
            with socket.create_server(("0.0.0.0", port)), socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
                udp.bind(("0.0.0.0", port))

        with mock.patch.object(bluetooth, "SCRIPT", script):
            b.with_bluetooth = True
            b.bluetooth.start()
            self.wait(lambda: b.bluetooth.ready)
            b.set_notices(False)
            self.assertRaises(OSError, ports)
            for _ in range(3):
                b.set_on(False)
                self.assertEqual((b.state(), b.bluetooth.ready), ({"on": False}, False))
                self.assertIsNotNone(b.bluetooth.process.poll())     # what listened over Bluetooth is gone
                ports()                                              # and the port is free
                (self.root / "listen").unlink()
                with mock.patch.object(network, "discover", lambda **_: {}):
                    again = Service("phone", self.root / "phone", self.root / "phone" / "settings", port=port)
                    again.start()
                    self.assertEqual((again.on, again.notices, again.server.sockets), (False, False, []))
                b.set_on(True)
                self.wait(lambda: b.bluetooth.ready)
                self.assertEqual((b.state()["on"], b.wifi_error, b.server.port), (True, None, port))
        (a.library.folders["downloads"] / "x.bin").write_bytes(b"1")
        a.send(b.identity.id, [{"place": "downloads", "id": "x.bin"}])
        self.wait(lambda: a.ended)
        self.assertEqual(a.ended[0][1]["state"], "done")

    def test_turning_it_off_cancels_what_it_sends(self):
        self.turn_off_in_the_middle(lambda a, b: a, ("cancelled", "cancelled"))

    def test_turning_it_off_cancels_what_it_receives(self):
        self.turn_off_in_the_middle(lambda a, b: b, ("failed", "cancelled"))     # nobody is there to say why

    def turn_off_in_the_middle(self, which, states):
        a, b = self.service("deck"), self.service("phone")
        self.link(a, b)
        self.over(a, b)
        with open(a.library.folders["downloads"] / "big.bin", "wb") as big:
            big.truncate(3_000_000_000)
        a.send(b.identity.id, [{"place": "downloads", "id": "big.bin"}])
        self.wait(lambda: a.sending.status()["done"] > 0 and (b.refresh() or b.receiving))
        which(a, b).set_on(False)
        self.wait(lambda: a.ended and b.ended, 30)       # the sender insists for a while
        self.assertEqual((a.ended[0][1]["state"], b.ended[0][1]["state"]), states)
        self.assertEqual([path.name for path in b.library.folders["downloads"].iterdir() if path.is_file()], [])

    def test_pairing_refused_on_either_side(self):
        for number, answers in enumerate(((True, False), (False, True))):
            a, b = self.service(f"a{number}"), self.service(f"b{number}")
            self.assertEqual(self.link(a, b, answers), ("failed", "failed"))
            self.assertEqual((a.peers.items, b.peers.items), ({}, {}))

    def test_bad_requests(self):
        a, b = self.service("deck"), self.service("phone")
        with self.assertRaises(HopError):
            a.send("nobody", [{"place": "downloads", "id": "x"}])
        self.link(a, b)
        for item in ({"place": "downloads", "id": "../settings/device.key"}, {"place": "home", "id": "x"}, "x",
                     {"place": "downloads", "id": ".hidden"}, {"place": "shots", "id": "../../x.jpg"},
                     {"place": "downloads", "id": "missing"}):
            with self.assertRaises(HopError):
                a.send(b.identity.id, [item])
        os.symlink(a.identity.key_path, a.library.folders["downloads"] / "link")
        with self.assertRaises(HopError):
            a.send(b.identity.id, [{"place": "downloads", "id": "link"}])

    def test_the_two_use_the_same_way(self):
        a, b = self.service("deck"), self.service("phone")
        self.link(a, b)
        self.over(a, b)
        first, last = sorted((a, b), key=lambda one: one.identity.id)

        def uses():
            return [(one.peers.get(other.identity.id).get("use", "auto"), one.peers.get(other.identity.id).get("told", True))
                    for one, other in ((first, last), (last, first))]
        first.use(last.identity.id, "bluetooth")
        self.wait(lambda: uses() == [("bluetooth", True)] * 2)
        last.use(first.identity.id, "wifi")
        self.wait(lambda: uses() == [("wifi", True)] * 2)
        with mock.patch.object(network, "connect", side_effect=OSError("no WiFi")), mock.patch.object(network, "discover", lambda **_: {}):
            first.use(last.identity.id, "bluetooth")              # the two change it without seeing each other
            last.use(first.identity.id, "auto")
            self.wait(lambda: not first.telling.locked() and not last.telling.locked())
            self.assertEqual(uses(), [("bluetooth", False), ("auto", False)])
            self.assertFalse(first.state()["peers"][0]["told"])
        with mock.patch.object(network, "discover", lambda **_: {}):
            last.told_at = float("-inf")
            last.state()                                          # opening the panel is enough
            self.wait(lambda: uses()[1] == ("bluetooth", True))
            first.told_at = float("-inf")
            first.state()
            self.wait(lambda: uses() == [("bluetooth", True)] * 2)
        for wrong in (("cable", 9), ("wifi", "9"), ("wifi", -1)):
            with self.assertRaises(HopError):
                a._agree(b.identity.id, *wrong)

    def test_bluetooth_when_wifi_does_not_answer(self):
        a, b = self.service("deck"), self.service("phone")
        self.link(a, b)
        script = {}
        for me, other in ((a, b), (b, a)):
            text = FAKE.replace("ROOT", str(self.root / me.identity.name)).replace("PEER", str(self.root / other.identity.name))
            script[me.identity.name] = self.root / f"{me.identity.name}.py"
            script[me.identity.name].write_text(text)
        with mock.patch.object(bluetooth, "SCRIPT", script["phone"]):
            b.bluetooth.start()
            self.wait(lambda: b.bluetooth.ready)
        self.over(a, b)
        b.server.stop()
        a.bluetooth.ready = True
        (a.library.folders["downloads"] / "x.bin").write_bytes(os.urandom(700_000))
        with mock.patch.object(bluetooth, "SCRIPT", script["deck"]), \
                mock.patch.object(bluetooth, "system_paired", lambda: ["00:00:00:00:00:01", "00:00:00:00:00:02"]):
            a.send(b.identity.id, [{"place": "downloads", "id": "x.bin"}])
            self.wait(lambda: a.ended and b.ended)
            a.bluetooth.looked = None
            self.wait(lambda: a.state()["peers"][0]["ways"] == ["wifi", "bluetooth"])
            peer, look = b.identity.id, lambda: [a.state()["peers"][0][key] for key in ("ways", "way", "off")]
            both, quiet = ["wifi", "bluetooth"], mock.patch.object(a, "_ask_bluetooth")

            def now(heard=None, asks=2, reached=None, use="auto", without=()):
                a.asked, a.asks, a.without = time.monotonic(), asks, set(without)
                a.heard = {} if heard is None else {peer: time.monotonic() - heard}
                a.reached = {} if reached is None else {peer: (reached, time.monotonic())}
                a.peers.use(peer, use)
                return look()

            with quiet:
                self.assertEqual(now(asks=0), [both, None, []])                                   # not known yet
                self.assertEqual(now(heard=1), [both, "wifi", []])
                self.assertEqual(now(heard=12, reached=True), [both, "wifi", []])                  # a few lost answers change nothing
                self.assertEqual(now(heard=20), [both, None, ["wifi"]])                            # Bluetooth has not answered yet
                self.assertEqual(now(heard=20, reached=True), [both, "bluetooth", ["wifi"]])
                self.assertEqual(now(heard=20, reached=False), [both, None, both])
                self.assertEqual(now(heard=1, without=[peer]), [both, "wifi", ["bluetooth"]])      # off there
                self.assertEqual(now(heard=1, use="wifi"), [["wifi"], "wifi", []])
                self.assertEqual(now(heard=20, reached=True, use="wifi"), [["wifi"], None, ["wifi"]])
                self.assertEqual(now(heard=1, reached=True, use="bluetooth"), [["bluetooth"], "bluetooth", []])
                self.assertEqual(now(heard=1, reached=False, use="bluetooth"), [["bluetooth"], None, ["bluetooth"]])
                with mock.patch.object(network, "own_address", lambda: None):                     # WiFi off here
                    self.assertEqual(now(heard=1, asks=0, reached=True), [both, "bluetooth", ["wifi"]])
                with mock.patch.object(a.bluetooth, "on", False):                                 # Bluetooth off here
                    self.assertEqual(now(heard=20, reached=True), [both, None, both])
            greet = mock.patch.object(bluetooth, "GREETING_SECONDS", 0)
            for heard, use, asked in ((1, "auto", False), (20, "auto", True), (20, "wifi", False), (1, "bluetooth", True)):
                with quiet:
                    now(heard=heard, use=use)
                b.reached.clear()
                with greet:
                    a._ask_bluetooth()
                    self.assertEqual(a.asking.locked(), asked)
                    self.wait(lambda: not a.asking.locked())
                self.assertEqual(bool(a.reached), asked)
                if asked:
                    self.assertTrue(a.reached[peer][0])
                    self.wait(lambda: b.reached.get(a.identity.id, [None])[0])                    # and the other one knows too
            with mock.patch.object(bluetooth, "SCRIPT", self.root / "missing.py"):                # nobody there
                a._ask_bluetooth()
                self.assertFalse(a.asking.locked())                                               # it answered a moment ago
                a.reached = {}
                a._ask_bluetooth()
                self.wait(lambda: a.reached)
                self.assertFalse(a.reached[peer][0])
            first = a.ended.copy()
            a.ended.clear()
            for use, error in (("wifi", "only_wifi"), ("bluetooth", None)):
                a.use(peer, use)
                a.clear()
                with mock.patch.object(network, "discover", lambda **_: {}):
                    a.send(peer, [{"place": "downloads", "id": "x.bin"}])
                    self.wait(lambda: a.ended, 60)
                status = a.ended.pop()[1]
                self.assertEqual((status["error"], status["route"]), (error, use))
            with self.assertRaises(HopError):
                a.use(peer, "cable")
            a.use(peer, "auto")
            a.ended = first
            with mock.patch.object(bluetooth, "bluetoothctl", lambda *_: "Powered: no"), mock.patch.object(bluetooth, "system_paired", lambda: []):
                a.bluetooth._look()
            self.assertEqual((a.bluetooth.on, len(a.bluetooth.known)), (False, 2))                # not forgotten
            a.bluetooth._look()
            self.assertTrue(a.bluetooth.on)
        a.bluetooth.known = ("00:00:00:00:00:01",)       # taken out of the system
        a.heard, a.asks = {}, 2
        with mock.patch.object(network, "discover", lambda **_: {}):
            self.assertIsNone(a.state()["peers"][0]["way"])
        with mock.patch.object(network, "discover", lambda **_: {b.identity.id: {"bluetooth": False}, "stranger": {}}):
            a._look_near()
        self.assertEqual((a.without, list(a.heard)), ({b.identity.id}, [b.identity.id]))
        self.assertEqual(a.state()["peers"][0]["ways"], ["wifi"])
        self.assertEqual((a.ended[0][1]["state"], a.ended[0][1]["route"]), ("done", "bluetooth"))
        self.assertEqual((a.state()["peers"][0]["last"], b.state()["peers"][0]["last"]), ("bluetooth", "bluetooth"))
        self.assertEqual(a.peers.get(b.identity.id)["bluetooth"], "00:00:00:00:00:02")
        self.assertEqual(b.peers.get(a.identity.id)["bluetooth"], "AA:BB:CC:DD:EE:FF")

    def test_python_that_does_not_know_bluetooth(self):
        """Decky's: it carries the bytes but cannot name the other side."""
        a, b = self.service("deck"), self.service("phone")
        a.peers.add("phone", "android", b.identity.pem)
        b.peers.add("deck", "deck", a.identity.pem)
        for error, passes in ((OSError(9, "closed"), False), (OSError("getsockaddrlen: bad family"), True)):
            with mock.patch.object(ssl.SSLSocket, "getpeername", side_effect=error, create=True):
                ours, theirs = socket.socketpair()
                thread = threading.Thread(target=a.bluetooth._serve, args=(theirs, "AA:BB:CC:DD:EE:FF"))
                thread.start()
                try:
                    network.secure(ours, b.identity, a.identity.id, a.identity.pem).close()
                    self.assertTrue(passes)
                except OSError:
                    self.assertFalse(passes)
                thread.join(5)
            self.assertEqual(a.peers.get(b.identity.id)["bluetooth"], "AA:BB:CC:DD:EE:FF" if passes else None)

    def test_a_computer_without_bluetooth(self):
        service = self.service("deck")
        with mock.patch.object(bluetooth, "SCRIPT", self.root / "missing.py"):
            service.bluetooth.start()
            self.wait(lambda: service.bluetooth.error != "starting")
        self.assertFalse(service.bluetooth.ready)

    def test_service_channel(self):
        # What Android answers: L2CAP, then RFCOMM with its channel, inside the attribute list.
        protocols = b"\x35\x0c\x35\x03\x19\x01\x00\x35\x05\x19\x00\x03\x08\x07"
        answer = b"\x35\x13" + b"\x35\x11" + b"\x09\x00\x04" + protocols
        self.assertEqual(rfcomm.channel_in(answer), 7)
        self.assertIsNone(rfcomm.channel_in(b"\x35\x00"))
        with self.assertRaises(ValueError):
            rfcomm.channel_in(b"\x35\x20\x00")

    def test_preview(self):
        library = Library(self.root)
        shots = self.root / ".local/share/Steam/userdata/12/760/remote/400/screenshots"
        (shots / "thumbnails").mkdir(parents=True)
        (self.root / "Downloads").mkdir()
        jpeg, png = b"\xff\xd8\xff" + b"a" * 20, b"\x89PNG\r\n\x1a\n" + b"b" * 20
        url = lambda kind, data: f"data:image/{kind};base64," + base64.b64encode(data).decode()
        (shots / "1.png").write_bytes(png)
        self.assertEqual(library.preview("shots", "12/400/1.png"), url("png", png))
        (shots / "thumbnails/1.jpg").write_bytes(jpeg)
        self.assertEqual(library.preview("shots", "12/400/1.png"), url("jpeg", jpeg))
        (self.root / "secret.png").write_bytes(png)
        (self.root / "Downloads/link.png").symlink_to(self.root / "secret.png")
        (self.root / "Downloads/text.png").write_text("not an image")
        os.mkfifo(self.root / "Downloads/pipe.png")
        for name in ("link.png", "text.png", "pipe.png", "missing.png"):
            self.assertIsNone(library.preview("downloads", name))
        self.assertEqual(library.preview("shots", "12/400/1.png", True), url("png", png))      # not Steam's small one
        with self.assertRaises(HopError):
            library.preview("downloads", "../secret.png")

    def test_library(self):
        home = self.root / "home"
        shots = home / ".local/share/Steam/userdata/12/760/remote/400/screenshots"
        (shots / "thumbnails").mkdir(parents=True)
        (shots / "20261225_1.jpg").write_bytes(b"1")
        (shots / "thumbnails/20261225_1.jpg").write_bytes(b"1")
        (home / ".config").mkdir()
        (home / ".config/user-dirs.dirs").write_text('XDG_DOWNLOAD_DIR="$HOME/Descargas"\nXDG_PICTURES_DIR="$HOME/"\n')
        (home / "Descargas").mkdir()
        for name, when in (("old", 1), ("new", 2)):
            (home / "Descargas" / name).write_bytes(b"x")
            os.utime(home / "Descargas" / name, (when, when))
        library = Library(home)
        self.assertEqual([item["name"] for item in library.newest("downloads")], ["new", "old"])
        self.assertEqual([item["id"] for item in library.newest("shots")], ["12/400/20261225_1.jpg"])
        self.assertTrue(library.path("shots", "12/400/20261225_1.jpg").is_file())
        self.assertEqual(library.newest("pictures"), [])


if __name__ == "__main__":
    unittest.main()
