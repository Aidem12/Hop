"""Everything the panel does, without Decky: pairing, sending, receiving and the state it shows."""
import json
import threading
import time
from pathlib import Path

from . import bluetooth, network
from .identity import Identity, Peers, write_private
from .library import Library
from .receive import Receiver
from .send import Sending
from .wire import HopError, read_message, send_message

ANSWER_SECONDS = 110
OPENING_SECONDS = 180         # to open the pairing screen of the other device
LOOK_SECONDS = 3              # how often devices are looked for while the pairing screen is open
AGAIN_SECONDS = 1.5           # how often it is tried meanwhile
BOND_SECONDS = 40             # Android gives up a little earlier
RECENT = 20
NEAR_SECONDS = 5              # how often the devices are asked whether WiFi reaches them, while the panel is open
WIFI_SECONDS = 15             # without hearing from a device, how long WiFi is still taken as good: it loses a lot now and then
DOUBT_SECONDS = 10            # and how long until Bluetooth is asked too. Not before: with one antenna for both, it makes WiFi worse
GREET_SECONDS = 11            # how often Bluetooth is asked
GONE_SECONDS = 14             # the same, for those that did not answer: calling them keeps the radio busy
TELL_SECONDS = 15             # how often the other device is told what the person chose, until it answers
USES = ("auto", "wifi", "bluetooth")


class Service:
    """`finished(direction, status, peer name)` is called when a transfer ends, unless the notices are off."""
    def __init__(self, name, home, folder, finished=lambda *_: None, log=lambda text: None, port=network.PORT):
        folder = Path(folder)
        self.finished, self.log = finished, log
        self.identity = Identity(folder, name, "deck")
        self.peers = Peers(folder / "peers.json")
        self.library = Library(home)
        self.receiver = Receiver(self.library.folders["downloads"], changed=self._received)
        self.server = network.Server(self.identity, self.peers, self.receiver, port)
        self.server.paired = self._paired
        self.bluetooth = bluetooth.Bluetooth(self.server.handle, log, self._bond)
        self.wifi_error = None
        self.sending = None
        self.sending_to = None
        self.receiving = {}
        self.recent_path = folder / "received.json"
        self.recent = self._read_recent()
        self.options_path = folder / "options.json"
        options = self._read_options()
        self.notices, self.on = (options.get(name) is not False for name in ("notices", "on"))
        self.switching = threading.Lock()
        self.with_bluetooth = True
        self.told = set()
        self.address = "?"                    # this device's in the network, None without one
        self.heard, self.asked, self.asks = {}, 0, 0      # peer -> when it was last heard over WiFi
        self.without = set()                  # those that said that their Bluetooth is off
        self.server.bluetooth_on = self._bluetooth_on
        self.reached = {}                     # peer -> whether it answered over Bluetooth, and when
        self.asking = threading.Lock()
        self.receiver.agree = self._agree
        self.telling, self.told_at = threading.Lock(), 0
        self.server.met = self._met
        self.server.heard = self._heard
        self.pairing = None
        self.answer = threading.Event()
        self.bonding = None          # the number of a phone that is pairing with the system
        self.bonded = threading.Event()
        self.bond_accepted = False
        self.accepted = False
        self.lock = threading.Lock()

    def start(self, bluetooth_on=True):
        self.with_bluetooth = bluetooth_on
        if self.on:
            self._open()

    def _open(self):
        self.wifi_error = None
        self.heard, self.reached, self.asked, self.asks = {}, {}, 0, 0
        try:
            self.server.start()
        except OSError as error:
            self.wifi_error = str(error)
            self.log(f"WiFi server: {error}")
        if self.with_bluetooth:
            self.identity.bluetooth = bluetooth.own_address()
            self.bluetooth.start()

    def stop(self):
        self.stop_pairing()
        if self.sending:
            self.sending.cancel()
        self.server.stop()
        self.bluetooth.stop()

    def set_on(self, on):
        """Turned off, Hop leaves the port and the Bluetooth channel to the other Hop of this Deck, the one of Desktop Mode.
        It stays that way until the person turns it on again."""
        with self.switching:
            on = on is True
            if on == self.on:
                return
            self._write_options(on=on)
            self.on = on
            self.log(f"Turned {'on' if on else 'off'}")
            if on:
                self._open()
                return
            self.stop()
            self.refresh()
            for transfer in list(self.receiving):
                self.receiver.cancel(transfer)

    def _read_recent(self):
        try:
            items = json.loads(self.recent_path.read_text(encoding="utf8"))
            return [item for item in items if {"id", "from", "names", "way", "time"} <= item.keys()][:RECENT]
        except (OSError, ValueError, TypeError, AttributeError):
            return []

    def _read_options(self):
        try:
            options = json.loads(self.options_path.read_text(encoding="utf8"))
            return options if isinstance(options, dict) else {}
        except (OSError, ValueError):
            return {}

    def _write_options(self, **changed):
        write_private(self.options_path, json.dumps({"notices": self.notices, "on": self.on, **changed}))

    def set_notices(self, on):
        """Whether to announce the end of the transfers. It is only of this device."""
        self._write_options(notices=on is True)
        self.notices = on is True

    def _ended(self, direction, status, name):
        if self.notices:
            self.finished(direction, status, name)

    def name_of(self, peer):
        item = self.peers.get(peer)
        return item["name"] if item else ""

    def _look_near(self):
        peers = {peer: item for peer, item in self.peers.all().items() if item.get("use") != "bluetooth"}
        if peers:
            addresses = [address for item in peers.values() for address in item["addresses"]]
            found = network.discover(seconds=2, targets=[*addresses, "255.255.255.255"], port=self.server.port, times=3, wanted=peers,
                                     about={"id": self.identity.id, "bluetooth": self._bluetooth_on()})
            for peer, info in found.items():
                self._heard(peer, info)
        self.asks += 1

    def _heard(self, peer, info):
        """It answered over WiFi, or asked: either way WiFi goes from there to here."""
        if self.peers.get(peer):
            self.heard[peer] = time.monotonic()
            (self.without.add if info.get("bluetooth") is False else self.without.discard)(peer)

    def _silent(self, peer):
        """Seconds without hearing from it over WiFi."""
        return time.monotonic() - self.heard.get(peer, float("-inf")) if self.address else float("inf")

    def _over_wifi(self, peer):
        return True if self._silent(peer) < WIFI_SECONDS else None if self.address and self.asks < 2 else False

    def _met(self, peer, answered=True):
        self.reached[peer] = (answered, time.monotonic())

    def _ask_bluetooth(self):
        """When WiFi does not reach a device, or is not to be used, only Bluetooth itself can tell whether it is on there.
        It takes a few seconds, more when nobody answers."""
        if not self._bluetooth_on():
            self.reached.clear()
            return
        bonded, due = self.bluetooth.paired(), []
        for peer, item in self.peers.all().items():
            use = item.get("use", "auto")
            if use == "auto" and self._silent(peer) < DOUBT_SECONDS:
                self.reached.pop(peer, None)       # it says over WiFi whether its Bluetooth is on
            elif use == "bluetooth" or use == "auto" and self.asks:
                answered, when = self.reached.get(peer, (True, float("-inf")))
                if item["bluetooth"] in bonded and time.monotonic() - when > (GREET_SECONDS if answered else GONE_SECONDS):
                    due.append(peer)
        if due and self.asking.acquire(blocking=False):
            threading.Thread(target=self._greet, args=(due,), daemon=True).start()

    def _greet(self, peers):
        try:
            for peer in peers:
                began, answered = time.monotonic(), False
                for _ in range(2):            # the two can be calling each other at the same time
                    if self.receiving or self.sending and self.sending.state in ("connecting", "running"):
                        return
                    answered = answered or self.bluetooth.greet(self.identity, self.peers, peer)
                before, when = self.reached.get(peer, (None, 0))
                if answered or when < began:      # unless it connected in the meantime
                    if before != answered:
                        self.log(f"Bluetooth: {self.name_of(peer)} {'answers' if answered else 'does not answer: ' + str(self.bluetooth.problem)}")
                    self._met(peer, answered)
        finally:
            self.asking.release()

    def _ways(self, peer, item, bonded):
        """The ways to use with it, the one a transfer would take now (WiFi when it answers, or else Bluetooth), and
        those that cannot be used: turned off here or there, or without an answer. While it is not known it is neither."""
        use, wifi = item.get("use", "auto"), self._over_wifi(peer)
        ways = [way for way, there in (("wifi", item["addresses"]), ("bluetooth", bonded)) if there] if use == "auto" else [use]
        reached = self.reached.get(peer, (None, 0))[0] if use == "bluetooth" or not wifi else None
        lost = {"wifi": wifi is False,
                "bluetooth": not bonded or not self._bluetooth_on() or reached is False or bool(wifi) and peer in self.without}
        off = [way for way in ways if lost[way]]
        if "wifi" in ways and wifi is not False:
            return ways, "wifi" if wifi else None, off
        return ways, "bluetooth" if "bluetooth" in ways and "bluetooth" not in off and reached else None, off

    def _bluetooth_on(self):
        self.bluetooth.paired()               # looks again when what it knows is old
        return self.bluetooth.ready and self.bluetooth.on

    # What the panel shows

    def state(self):
        if not self.on:                       # and it does not look around either
            return {"on": False}
        with self.lock:
            peers = self.peers.all()
            # What arrives comes the way its device connected the last time.
            receiving = [{**status, "name": self.name_of(status["peer"]), "route": peers.get(status["peer"], {}).get("last")}
                         for status in self.receiving.values()]
            recent = list(self.recent)
        job = self.sending
        bonded = self.bluetooth.paired()
        self.address = network.own_address()
        if untold := [peer for peer, item in peers.items() if not item.get("told", True)]:
            if time.monotonic() - self.told_at > TELL_SECONDS:
                self._tell(untold)
        now = time.monotonic()
        if peers and now - self.asked > NEAR_SECONDS:
            if now - self.asked > 4 * NEAR_SECONDS:      # the panel was closed: what was known is old
                self.asks, self.reached = 0, {}
            self.asked = now
            threading.Thread(target=self._look_near, daemon=True).start()
        self._ask_bluetooth()
        return {
            "on": True, "name": self.identity.name, "address": self.address, "wifi_error": self.wifi_error,
            "bluetooth": {"ready": self.bluetooth.ready, "error": self.bluetooth.error, "problem": self.bluetooth.problem,
                          "beacon": self.bluetooth.beacon_on, "beacon_error": self.bluetooth.beacon_error},
            "peers": [{"id": peer, "name": item["name"], "kind": item["kind"], "last": item.get("last"),
                       "use": item.get("use", "auto"), "told": item.get("told", True), "bonded": item["bluetooth"] in bonded,
                       **dict(zip(("ways", "way", "off"), self._ways(peer, item, item["bluetooth"] in bonded)))}
                      for peer, item in peers.items()],
            "sending": {**job.status(), "peer": self.sending_to, "name": self.name_of(self.sending_to)} if job else None,
            "receiving": receiving, "recent": recent, "notices": self.notices,
            "pairing": {"stage": "bluetooth", "code": self.bonding} if self.bonding and self.pairing else self.pairing,
        }

    # Sending

    def send(self, peer, items):
        if self.sending and self.sending.state in ("connecting", "running"):
            raise HopError("busy")
        if not self.peers.get(peer):
            raise HopError("not_paired")
        if not isinstance(items, list) or not 0 < len(items) <= 200:
            raise HopError("nothing")
        paths = [self.library.path(item.get("place"), item.get("id")) if isinstance(item, dict) else Path()
                 for item in items]
        use = self.peers.get(peer).get("use", "auto")
        routes = []
        if use != "bluetooth":
            routes.append(("wifi", lambda: network.connect(self.identity, self.peers, peer)))
        if use == "bluetooth" or use == "auto" and self.bluetooth.ready:
            routes.append(("bluetooth", lambda: self.bluetooth.connect(self.identity, self.peers, peer)))
        try:
            job = Sending(paths, routes)
        except OSError as error:
            raise HopError("not_found") from error
        self.sending, self.sending_to = job, peer
        threading.Thread(target=self._send, args=(job, peer), daemon=True).start()

    def _send(self, job, peer):
        try:
            job.run()
        except Exception as error:   # the panel must never wait for a transfer that is dead
            self.log(f"Sending: {type(error).__name__}: {error}")
            job.state, job.error = "failed", "io"
        use = (self.peers.get(peer) or {}).get("use", "auto")
        if job.error == "unreachable" and use != "auto":
            job.error = f"only_{use}"         # the person can change it
        self._ended("sent", job.status(), self.name_of(peer))

    def clear(self):
        """The person has seen the result of the last transfer."""
        if self.sending and self.sending.state not in ("connecting", "running"):
            self.sending = None

    def cancel(self, transfer):
        if self.sending and self.sending.id == transfer:
            self.sending.cancel()
        else:
            self.receiver.cancel(transfer)

    # Receiving

    def _received(self, status):
        with self.lock:
            if status["state"] in ("running", "waiting"):
                self.receiving[status["id"]] = status
                return
            self.receiving.pop(status["id"], None)
            if status["id"] in self.told:
                return
            self.told.add(status["id"])
            name = self.name_of(status["peer"])
            if status["state"] == "done":
                way = (self.peers.get(status["peer"]) or {}).get("last")
                self.recent = [{"id": status["id"], "from": name, "names": status["names"], "way": way,
                                "time": int(time.time())}, *self.recent][:RECENT]
                self._write_recent()
        self._ended("received", status, name)

    def _write_recent(self):
        try:
            write_private(self.recent_path, json.dumps(self.recent, ensure_ascii=False))
        except OSError as error:
            self.log(f"Received files: {error}")

    def delete(self, transfer, name):
        """Deletes one received file and takes it off the list. The panel has asked the person."""
        with self.lock:
            item = next((item for item in self.recent if item["id"] == transfer and name in item["names"]), None)
            if not item:
                raise HopError("not_found")
            self.library.delete_received(name, item["time"])
            left = {**item, "names": [other for other in item["names"] if other != name]}
            self.recent = [left if old is item else old for old in self.recent if old is not item or left["names"]]
            self._write_recent()

    def refresh(self):
        """Progress of what is arriving; the receiver only tells when something begins or ends."""
        with self.receiver.lock:
            live = {item.id: item.status() for item in self.receiver.transfers.values()
                    if item.state in ("running", "waiting")}
        with self.lock:
            self.receiving = live

    # Pairing

    def start_pairing(self):
        self.pairing = {"stage": "search", "found": []}
        self.identity.bluetooth = self.identity.bluetooth or bluetooth.own_address()
        self.server.confirm = self._confirm
        self.search()
        threading.Thread(target=self._keep_searching, daemon=True).start()

    def _keep_searching(self):
        """At times WiFi only lets something through now and then."""
        for _ in range(int(OPENING_SECONDS / LOOK_SECONDS)):
            time.sleep(LOOK_SECONDS)
            if not self.pairing or self.pairing["stage"] != "search":
                return
            self._look()

    def _show(self):
        self.bluetooth.show(bluetooth.beacon_of(self.identity))
        if not self.pairing:             # closed in the meantime
            self.bluetooth.show(None)

    def search(self):
        if self.pairing and not self.bluetooth.beacon_on and not self.bluetooth.lock.locked():   # it stops by itself after a while
            threading.Thread(target=self._show, daemon=True).start()
        self._look()

    def _look(self):
        known = self.peers.all()
        found = [{"id": peer, "name": info["name"], "kind": info["kind"], "address": info["address"],
                  "port": info["port"]}
                 for peer, info in network.discover(port=self.server.port).items()
                 if peer != self.identity.id and peer not in known]
        with self.lock:
            if self.pairing and self.pairing["stage"] == "search":
                again = {one["id"] for one in found}
                before = [one for one in self.pairing["found"] if one["id"] not in again and one["id"] not in known]
                self.pairing = {"stage": "search", "found": sorted(before + found, key=lambda one: (one["name"], one["id"]))}

    def pair_with(self, address, port):
        if not self.pairing or self.pairing["stage"] != "search" or not isinstance(address, str) \
                or type(port) is not int or not 0 < port < 65536:
            raise HopError("not_found")
        self.pairing = waiting = {"stage": "wait", "closed": False}
        threading.Thread(target=self._ask, args=(address, port, waiting), daemon=True).start()

    def _ask(self, address, port, waiting):
        end = time.monotonic() + OPENING_SECONDS
        while True:
            try:
                return self._paired(network.pair(self.identity, self.peers, address, self._confirm, port), None)
            except HopError as error:
                if error.code == "busy":     # the other device was first and its code is on the screen
                    return None
                if error.code != "pair_closed" or time.monotonic() > end:
                    return self._paired(None, error.code)
            except (OSError, ValueError):
                return self._paired(None, "unreachable")
            if self.pairing is not waiting:  # the person left, or the other device started by itself
                return None
            waiting["closed"] = True
            time.sleep(AGAIN_SECONDS)
            if self.pairing is not waiting:
                return None

    def _confirm(self, code, peer, gone):
        with self.lock:
            if not self.pairing or self.pairing["stage"] not in ("search", "wait"):
                raise HopError("busy")
            self.answer.clear()
            self.accepted = False
            self.pairing = {"stage": "code", "code": code, "name": peer["name"], "kind": peer["kind"]}
        end = time.monotonic() + ANSWER_SECONDS
        while not self.answer.wait(.2) and time.monotonic() < end:
            if gone():
                return False
        if self.accepted and self.pairing:
            self.pairing = {"stage": "wait", "closed": False}
        return self.accepted

    def _bond(self, number):
        """Pairing with the system, which Android needs for Bluetooth. Only with the pairing screen open."""
        with self.lock:
            if not self.pairing or self.bonding:
                return False
            self.bonded.clear()
            self.bond_accepted, self.bonding = False, number
        self.bonded.wait(BOND_SECONDS)
        self.bonding = None
        return self.bond_accepted

    def answer_pairing(self, accepted):
        if self.bonding:
            self.bond_accepted = accepted is True
            self.bonded.set()
            return
        self.accepted = accepted is True
        self.answer.set()

    def _paired(self, peer, error):
        if self.pairing:
            self.pairing = {"stage": "done", "name": self.name_of(peer)} if peer else {"stage": "failed", "error": error}
        self.server.confirm = None
        if not peer:                     # when it goes well the phone can still pair with the system
            self.bluetooth.show(None)

    def stop_pairing(self):
        self.pairing = None
        if self.bonding:
            self.answer_pairing(False)
        self.server.confirm = None
        self.answer_pairing(False)
        self.bluetooth.show(None)

    def use(self, peer, way):
        """The way that this device and that one use: "wifi", "bluetooth", or "auto" for the first one that answers."""
        if way not in USES:
            raise HopError("not_found")
        self.peers.use(peer, way)
        self.reached.pop(peer, None)
        self._tell([peer])

    def _agree(self, peer, way, change):
        if way not in USES or type(change) is not int or not 0 <= change < 2 ** 31 or not self.peers.get(peer):
            raise HopError("protocol")
        return self.peers.agree(peer, way, change, self.identity.id < peer)

    def _tell(self, peers):
        if not (self.receiving or self.sending and self.sending.state in ("connecting", "running")) and self.telling.acquire(blocking=False):
            self.told_at = time.monotonic()
            threading.Thread(target=self._tell_now, args=(peers,), daemon=True).start()

    def _tell_now(self, peers):
        ways = [lambda peer: network.connect(self.identity, self.peers, peer)]
        if self._bluetooth_on():
            ways.append(lambda peer: self.bluetooth.connect(self.identity, self.peers, peer, known=True))
        try:
            for peer in peers:
                for connect in ways:
                    try:
                        with connect(peer) as stream:
                            item = self.peers.get(peer)
                            send_message(stream, "use", use=item.get("use", "auto"), change=item.get("change", 0))
                            answer = read_message(stream, "use")
                            self._agree(peer, answer.get("use"), answer.get("change"))
                        break
                    except (HopError, OSError, TypeError, AttributeError) as error:   # not there, or unlinked meanwhile
                        self.log(f"The way to use was not told: {error}")
        finally:
            self.telling.release()

    def forget(self, peer):
        self.peers.remove(peer)
