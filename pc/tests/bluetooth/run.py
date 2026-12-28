"""Hop for Linux against a Deck and a phone, over a Bluetooth that only exists in this computer.

    sudo python3 pc/tests/bluetooth/run.py    (as in .github/workflows/linux.yml, never on a computer in use: it restarts BlueZ)

btvirt makes two controllers. The system has the first one, with BlueZ and Hop (examples/peer.rs); device.py has the second.
"""
import hashlib
import json
import os
import queue
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
WORK = Path("/tmp/hop-bluetooth")
DECK = 48910


class Program:
    def __init__(self, name, *words, **env):
        self.name, self.said, self.new = name, [], queue.Queue()
        self.process = subprocess.Popen([str(word) for word in words], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env={**os.environ, **env})
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.process.stdout:
            print(f"  {self.name}: {line.rstrip()[:400]}", flush=True)
            self.said.append(line)
            self.new.put(line)

    def order(self, text):
        print(f"> {self.name}: {text}", flush=True)
        self.process.stdin.write(text + "\n")
        self.process.stdin.flush()

    def wait(self, pattern, seconds=30):
        end = time.time() + seconds
        while (left := end - time.time()) > 0:
            try:
                if match := re.search(pattern, self.new.get(timeout=left)):
                    return match
            except queue.Empty:
                break
        raise SystemExit(f"{self.name} did not say {pattern!r}")

    def stop(self):
        self.process.terminate()
        self.process.wait(10)


def until(what, look, seconds=30):
    end = time.time() + seconds
    while not (found := look()):
        if time.time() > end:
            raise SystemExit(f"timed out: {what}")
        time.sleep(.5)
    return found


def ask_deck(word):
    with socket.create_connection(("127.0.0.1", DECK + 1)) as sock:
        sock.sendall(word.encode() + b"\n")
        return b"".join(iter(lambda: sock.recv(4096), b"")).decode()


def output(*words):
    return subprocess.run(words, capture_output=True, text=True).stdout


def state(hop):
    hop.order("state")
    return json.loads(hop.wait(r"^(\{.*\})$")[1])


def start_hop():
    hop = Program("hop", ROOT / "pc/src-tauri/target/debug/examples/peer", WORK / "hop", HOP_TEST_BLUETOOTH="1", HOP_TEST_ADAPTER="hci0")
    hop.wait("Bluetooth ready")
    return hop


def other_device(kind):
    """The simulated Deck or phone, and its address. BlueZ would take its controller too, so it only starts afterwards."""
    subprocess.run(["systemctl", "mask", "--runtime", "--now", "bluetooth"], check=True)
    until("the controllers", lambda: Path("/sys/class/bluetooth/hci1").exists())
    time.sleep(5)               # the kernel sets them up and turns them off
    subprocess.run(["hciconfig", "hci1", "down"], check=True)
    radio = Program(kind, sys.executable, HERE / "device.py", kind, "hci-socket:1", DECK)
    there = radio.wait(r"ready (\S+)")[1]
    subprocess.run(["systemctl", "unmask", "--runtime", "bluetooth"], check=True)
    subprocess.run(["systemctl", "start", "bluetooth"], check=True)
    until("BlueZ", lambda: "Controller" in output("bluetoothctl", "list"))
    subprocess.run(["bluetoothctl", "power", "on"], check=True)
    return radio, there


def main():
    shutil.rmtree(WORK, ignore_errors=True)
    WORK.mkdir()
    virtual = Program("btvirt", "btvirt", "-l2")
    deck = Program("deck", sys.executable, ROOT / "deck/tests/peer.py", DECK, 600)
    deck.wait("ready")
    radio, there = other_device("deck")
    here = until("the address", lambda: re.search(r"Controller (\S+)", output("bluetoothctl", "show")))[1]
    print("here", here, "there", there)

    print("== finds the Deck, pairs the systems and links")
    hop = start_hop()
    radio.order("beacon " + "ab" * 32)
    hop.order("link")
    until("the Deck in the list", lambda: any(one["bluetooth"] == there for one in (state(hop)["linking"] or {}).get("found", [])))
    assert "Discoverable: yes" in output("bluetoothctl", "show")
    hop.order("pick")
    number = hop.wait(r'"bluetooth" "(\d{6})"')[1]
    assert f"number {number}\n" in radio.said, "the numbers are not the same"
    code = hop.wait(r'"code" "(\d{6})"')[1]
    assert ask_deck("code") == code
    until("the end of the linking", lambda: (state(hop)["linking"] or {}).get("stage") == "done")
    hop.order("close")
    until("not visible any more", lambda: "Discoverable: no" in output("bluetoothctl", "show"))

    print("== sends to the Deck")
    data = os.urandom(700_000)
    (WORK / "one.bin").write_bytes(data)
    peer = state(hop)["peers"][0]
    hop.order(f"send {WORK / 'one.bin'}")
    hop.wait(r"^sent .*\"state\":\"done\"", 90)
    assert [file["sha256"] for file in json.loads(ask_deck("files"))] == [hashlib.sha256(data).hexdigest()]
    assert state(hop)["sending"]["route"] == "bluetooth"

    print("== receives from the Deck")
    radio.order(f"send {here}")
    hop.wait(r"^received .*\"state\":\"done\"", 120)
    assert (WORK / "hop/Downloads/uno.bin").read_bytes() == bytes(i * 7 % 251 for i in range(3_000_000))

    print("== a phone, which says on which channel it is")
    radio.stop()
    hop.stop()
    output("bluetoothctl", "remove", there)
    peers = WORK / "hop/peers.json"
    peers.write_text(peers.read_text().replace('"kind": "deck"', '"kind": "android"'))
    radio, there = other_device("android")
    hop = start_hop()
    hop.order("link")
    until("visible", lambda: "Discoverable: yes" in output("bluetoothctl", "show"))
    time.sleep(1)
    radio.order(f"pair {here}")
    hop.wait(r'"bluetooth" "(\d{6})"')         # the simulated phone does not get to show its own when it starts
    radio.wait("paired")
    until("paired", lambda: there in output("bluetoothctl", "devices", "Paired"))
    hop.order("close")
    time.sleep(3)
    (WORK / "two.bin").write_bytes(data[::-1])
    hop.order(f"send {WORK / 'two.bin'}")
    hop.wait(r"^sent .*\"state\":\"done\"", 90)
    assert hashlib.sha256(data[::-1]).hexdigest() in ask_deck("files")

    print("== notices that the Bluetooth was turned off")
    subprocess.run(["bluetoothctl", "power", "off"], check=True)
    until("off", lambda: not state(hop)["bluetooth"]["ready"], 25)
    subprocess.run(["bluetoothctl", "power", "on"], check=True)
    until("on again", lambda: state(hop)["bluetooth"]["ready"], 40)

    print("== turned off, it leaves the Bluetooth to the plugin of a Steam Deck")

    def free():
        with socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM) as door:
            try:
                door.bind((here, 27))
                door.listen(1)
                return True
            except OSError:
                return False

    for _ in range(3):
        assert not free()
        hop.order("off")
        hop.wait("turned off: true")
        assert free() and state(hop) == {"on": False}
        hop.order("on")
        hop.wait("turned on: true")
        until("ready again", lambda: state(hop)["bluetooth"]["ready"], 20)
    for program in (hop, radio, deck, virtual):
        program.stop()
    print("All good")


main()
