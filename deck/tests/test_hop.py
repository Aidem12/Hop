import hashlib
import os
import socket
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from backend import network, pairing, receive, wire
from backend.identity import Identity, Peers
from backend.receive import Receiver, safe_name
from backend.send import Sending
from backend.wire import HopError

HOST = "127.0.0.1"


class Device:
    def __init__(self, root, name, kind):
        self.folder = Path(root) / name
        self.identity = Identity(self.folder / "id", name, kind)
        self.peers = Peers(self.folder / "id" / "peers.json")
        self.inbox = self.folder / "inbox"
        self.receiver = Receiver(self.inbox)
        self.server = network.Server(self.identity, self.peers, self.receiver, port=0)
        self.server.start(HOST)

    def route(self, other, port=None):
        pem = self.peers.get(other.identity.id)["cert"]
        return lambda: network.secure(socket.create_connection((HOST, port or other.server.port), 3),
                                      self.identity, other.identity.id, pem)


def link(a, b):
    codes = []
    b.server.confirm = lambda code, peer, _: codes.append((code, peer)) or True
    network.pair(a.identity, a.peers, HOST, lambda code, peer, _: codes.append((code, peer)) or True, b.server.port)
    deadline = time.time() + 5
    while not b.peers.get(a.identity.id) and time.time() < deadline:
        time.sleep(.01)
    b.server.confirm = None
    return codes


class Cutter:
    """Between two devices: lets `limit` bytes through, then closes ("cut") or goes silent ("hang")."""
    def __init__(self, port, limit, how):
        self.server = socket.create_server((HOST, 0))
        self.port, self.target, self.limit, self.how = self.server.getsockname()[1], port, limit, how
        self.open = []
        threading.Thread(target=self.run, daemon=True).start()

    def run(self):
        while True:
            try:
                a, _ = self.server.accept()
            except OSError:
                return
            if self.limit <= 0:
                a.close()
                continue
            b = socket.create_connection((HOST, self.target))
            self.open += [a, b]
            for pair in ((a, b), (b, a)):
                threading.Thread(target=self.pipe, args=pair, daemon=True).start()

    def pipe(self, source, target):
        try:
            while data := source.recv(16384):
                self.limit -= len(data)
                if self.limit <= 0:
                    if self.how == "cut":
                        source.close(), target.close()
                    return
                target.sendall(data)
        except OSError:
            pass

    def close(self):
        for sock in [self.server, *self.open]:
            sock.close()


class HopTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        for target, name, value in ((receive, "RESERVE", 0), (sys.modules["backend.send"], "PAUSE", .05)):
            patch = mock.patch.object(target, name, value)
            patch.start()
            self.addCleanup(patch.stop)

    def device(self, name, kind="deck"):
        device = Device(self.temp.name, name, kind)
        self.addCleanup(device.server.stop)
        return device

    def linked(self):
        a, b = self.device("phone", "android"), self.device("deck")
        link(a, b)
        return a, b

    def file(self, name, size):
        path = Path(self.temp.name) / name
        path.write_bytes(os.urandom(size))
        return path

    def wait(self, condition):
        deadline = time.time() + 5
        while not condition():
            self.assertLess(time.time(), deadline, "timed out")
            time.sleep(.01)

    # Pairing

    def test_pairing_shows_the_same_code_and_saves_both(self):
        a, b = self.device("phone", "android"), self.device("pc", "pc")
        codes = link(a, b)
        self.assertEqual(len(codes), 2)
        self.assertEqual(codes[0][0], codes[1][0])
        self.assertRegex(codes[0][0], r"^\d{6}$")
        self.assertEqual({peer["name"] for _, peer in codes}, {"phone", "pc"})
        self.assertEqual(a.peers.get(b.identity.id)["kind"], "pc")
        self.assertEqual(Peers(b.peers.path).get(a.identity.id)["name"], "phone")
        self.assertEqual(os.stat(b.peers.path).st_mode & 0o777, 0o600)
        self.assertEqual(os.stat(b.identity.key_path).st_mode & 0o777, 0o600)

    def test_pairing_needs_the_screen_open_and_both_answers(self):
        a, b = self.device("phone", "android"), self.device("deck")
        with self.assertRaises(HopError) as caught:
            network.pair(a.identity, a.peers, HOST, lambda *_: True, b.server.port)
        self.assertEqual(caught.exception.code, "pair_closed")
        for mine, theirs in ((True, False), (False, True)):
            b.server.confirm = lambda *_: theirs
            with self.assertRaises((HopError, OSError)):
                network.pair(a.identity, a.peers, HOST, lambda *_: mine, b.server.port)
            time.sleep(.1)
            self.assertEqual((a.peers.items, b.peers.items), ({}, {}))

    def test_somebody_in_the_middle_gives_different_codes(self):
        a, b, m = self.device("phone", "android"), self.device("deck"), self.device("middle", "pc")
        seen = {}
        b.server.confirm = lambda code, *_: seen.setdefault("b", code) and False
        m.server.confirm = lambda code, *_: seen.setdefault("a_m", code) and False
        for device, target, key in ((a, m, "a"), (m, b, "m")):
            with self.assertRaises((HopError, OSError)):
                network.pair(device.identity, device.peers, HOST,
                             lambda code, *_, key=key: seen.setdefault(key, code) and False, target.server.port)
        self.wait(lambda: "b" in seen)
        self.assertNotEqual(seen["a"], seen["b"])

    def test_strangers_and_other_devices_are_turned_down(self):
        a, b = self.linked()
        c = self.device("other", "pc")
        c.peers.add("deck", "deck", b.identity.pem)
        with self.assertRaises(OSError):
            with c.route(b)() as stream:
                wire.send_message(stream, "offer", protocol=1, id="0" * 32, files=[{"name": "a", "size": 1}])
                wire.read_message(stream, "accept", "reject")
        with self.assertRaises(OSError):      # c answers where a expected b
            a.route(b, c.server.port)()
        self.assertFalse(b.inbox.exists())

    # Transfers

    def test_files_arrive_whole_and_nothing_is_overwritten(self):
        a, b = self.linked()
        b.inbox.mkdir()
        (b.inbox / "photo.jpg").write_bytes(b"mine")
        files = [self.file("photo.jpg", 3_000_000), self.file("empty.txt", 0), self.file("año ✓.pdf", 70_000)]
        job = Sending(files, [("wifi", a.route(b))])
        self.assertEqual(job.run(), "done", job.status())
        self.assertEqual((b.inbox / "photo.jpg").read_bytes(), b"mine")
        self.assertEqual((b.inbox / "photo (2).jpg").read_bytes(), files[0].read_bytes())
        self.assertEqual((b.inbox / "empty.txt").read_bytes(), b"")
        self.assertEqual((b.inbox / "año ✓.pdf").read_bytes(), files[2].read_bytes())
        self.assertEqual(job.done, job.total)

    def test_both_ways(self):
        a, b = self.linked()
        self.assertEqual(Sending([self.file("x.bin", 1000)], [("wifi", b.route(a))]).run(), "done")
        self.assertTrue((a.inbox / "x.bin").exists())

    def other_route(self, a, b):
        """Not TCP: what Bluetooth will give, a connected socket on each side."""
        def connect():
            mine, theirs = socket.socketpair()
            threading.Thread(target=lambda: self.quiet(b.server.handle, theirs), daemon=True).start()
            return network.secure(mine, a.identity, b.identity.id, a.peers.get(b.identity.id)["cert"])
        return connect

    def quiet(self, work, *args):
        try:
            work(*args)
        except (OSError, HopError):
            pass

    def falls_over(self, how):
        a, b = self.linked()
        files = [self.file("one.bin", 1_000_000), self.file("two.bin", 4_000_000)]
        cutter = Cutter(b.server.port, 2_500_000, how)
        self.addCleanup(cutter.close)
        points, routes = [], []
        job = Sending(files, [("wifi", a.route(b, cutter.port)), ("bluetooth", self.other_route(a, b))],
                      lambda status: status["state"] == "running" and (points.append(status["done"]),
                                                                       routes.append(status["route"])))
        self.assertEqual(job.run(), "done", job.status())
        self.assertEqual(routes, ["wifi", "bluetooth"])
        self.assertGreater(points[1], 1_000_000)     # went on, did not start again
        self.assertEqual(sorted(p.name for p in b.inbox.iterdir()), [".hop-partial", "one.bin", "two.bin"])
        for file in files:
            self.assertEqual((b.inbox / file.name).read_bytes(), file.read_bytes())

    def test_a_cut_goes_on_over_the_other_route(self):
        self.falls_over("cut")

    def test_a_wifi_that_goes_silent_goes_on_over_the_other_route(self):
        with mock.patch.object(network, "IDLE_SECONDS", 1):
            self.falls_over("hang")

    def test_nobody_there(self):
        a, b = self.linked()
        b.server.stop()
        job = Sending([self.file("x.bin", 10)], [("wifi", a.route(b))])
        self.assertEqual((job.run(), job.error), ("failed", "unreachable"))

    def test_cancel_from_each_side_leaves_nothing(self):
        for who in ("sender", "receiver"):
            with self.subTest(who):
                a, b = self.device(f"a-{who}"), self.device(f"b-{who}")
                link(a, b)
                job = Sending([self.file("big.bin", 60_000_000)], [("wifi", a.route(b))])
                thread = threading.Thread(target=job.run)
                thread.start()
                self.wait(lambda: job.done > 1_000_000)
                job.cancel() if who == "sender" else b.receiver.cancel(job.id)
                thread.join(10)
                self.assertEqual(job.state, "cancelled")
                self.wait(lambda: list(b.receiver.transfers.values())[0].state == "cancelled")
                self.assertEqual([p.name for p in b.inbox.rglob("*")], [".hop-partial"])

    def test_refusals(self):
        a, b = self.linked()
        path = self.file("x.bin", 10)
        b.receiver.approve = lambda *_: False
        job = Sending([path], [("wifi", a.route(b))])
        self.assertEqual((job.run(), job.error), ("failed", "refused"))
        b.receiver.approve = lambda *_: True
        with mock.patch.object(receive, "RESERVE", 2 ** 60):
            job = Sending([path], [("wifi", a.route(b))])
            self.assertEqual((job.run(), job.error), ("failed", "no_space"))
        job = Sending([path], [("wifi", a.route(b))])
        path.write_bytes(b"something else")
        self.assertEqual((job.run(), job.error), ("failed", "changed"))
        os.symlink(path, path.with_name("link"))
        with self.assertRaises(HopError):
            Sending([path.with_name("link")], [])

    def test_a_full_drive_is_told_and_not_tried_again(self):
        a, b = self.linked()
        job = Sending([self.file("x.bin", 100_000)], [("wifi", a.route(b))])
        with mock.patch.object(receive.os, "fsync", side_effect=OSError(28, "full")):
            self.assertEqual((job.run(), job.error), ("failed", "no_space"))

    def raw(self, a, b, size, body, digest):
        stream = a.route(b)()
        with stream:
            wire.send_message(stream, "offer", protocol=1, id=os.urandom(16).hex(),
                              files=[{"name": "../../x.bin", "size": size}])
            wire.read_message(stream, "accept")
            wire.send_chunk(stream, body)
            wire.send_chunk(stream, b"")
            wire.send_message(stream, "end", sha256=digest)
            return wire.read_message(stream, "saved", "error")

    def test_a_dishonest_paired_device(self):
        a, b = self.linked()
        good = hashlib.sha256(b"12345").hexdigest()
        self.assertEqual(self.raw(a, b, 5, b"12345", "0" * 64)["code"], "damaged")
        self.assertEqual(self.raw(a, b, 9, b"12345", good)["code"], "damaged")
        with self.assertRaises((AssertionError, OSError)):
            self.assertNotEqual(self.raw(a, b, 2, b"12345", good)["type"], "error")
        self.assertEqual(self.raw(a, b, 5, b"12345", good)["name"], "_.._x.bin")
        self.assertEqual(sorted(p.name for p in b.inbox.iterdir()), [".hop-partial", "_.._x.bin"])
        self.assertEqual(list((b.inbox / ".hop-partial").iterdir()), [])

    def test_names(self):
        for given, expected in (("a.txt", "a.txt"), ("../a", "_a"), ("/etc/passwd", "_etc_passwd"), (".bashrc", "bashrc"),
                                ("..", "file"), ("", "file"), ("a\n\0b", "a__b"), ("10:30?.png", "10_30_.png")):
            self.assertEqual(safe_name(given), expected)
        self.assertLessEqual(len(safe_name("ñ" * 300 + ".jpeg").encode()), 245)
        self.assertTrue(safe_name("ñ" * 300 + ".jpeg").endswith(".jpeg"))

    def test_garbage_does_not_stop_the_server(self):
        a, b = self.linked()
        for data in (b"", b"GET / HTTP/1.1\r\n\r\n", os.urandom(4000)):
            with socket.create_connection((HOST, b.server.port)) as sock:
                sock.sendall(data)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
            for data in (b"", b"[1]", b"\xff", b"{}"):
                udp.sendto(data, (HOST, b.server.port))
        self.assertEqual(Sending([self.file("x.bin", 10)], [("wifi", a.route(b))]).run(), "done")

    def test_discovery_and_the_last_address(self):
        a, b = self.linked()
        found = network.discover(.3, [HOST], b.server.port)
        self.assertEqual(found[b.identity.id]["name"], "deck")
        heard, began = [], time.monotonic()
        b.server.heard = lambda peer, question: heard.append((peer, question["bluetooth"]))
        about = {"id": a.identity.id, "bluetooth": False}
        network.discover(5, [HOST], b.server.port, about=about, wanted=[b.identity.id])
        self.assertLess(time.monotonic() - began, 2)                      # it does not wait once it has them all
        while not heard and time.monotonic() - began < 5:                 # it answers first, and then takes note
            time.sleep(.01)
        self.assertEqual(heard, [(a.identity.id, False)])
        with mock.patch.object(network.socket.socket, "sendto") as sent:  # what goes to everybody does not say who asks
            network.discover(.1, [HOST, "255.255.255.255"], b.server.port, about=about, times=1)
        self.assertEqual([b'"id"' in call.args[0] for call in sent.call_args_list], [True, False])
        network.connect(a.identity, a.peers, b.identity.id, b.server.port).close()
        self.assertEqual(a.peers.get(b.identity.id)["addresses"], [HOST])


if __name__ == "__main__":
    unittest.main()
