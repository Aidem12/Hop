"""WiFi: the server, finding devices and connecting to them."""
import ipaddress
import json
import socket
import ssl
import threading
import time

from . import pairing
from .identity import KINDS, client_context, fingerprint, pairing_context, server_context
from .wire import HopError, finish, read_message, send_message

PORT = 47321
CONNECT_SECONDS = 3
IDLE_SECONDS = 15
PAIR_SECONDS = 120
MAX_CONNECTIONS = 8


class Stream(ssl.SSLSocket):
    """TLS over a connected socket of any family. Closing it from another thread wakes the one that reads."""
    def getpeername(self):
        """ssl asks for it only to know that there is a connection. Decky's Python cannot name a Bluetooth address and
        fails with an error that has no number."""
        try:
            return super().getpeername()
        except OSError as error:
            if error.errno is not None:
                raise
            return None

    def shutdown_now(self):
        socket.socket.shutdown(self, socket.SHUT_RDWR)


def wrap(context, sock, server=False):
    context.sslsocket_class = Stream
    try:
        return context.wrap_socket(sock, server_side=server)
    except BaseException:
        sock.close()
        raise


def secure(sock, identity, peer, pem):
    """TLS as a client to a paired device; anybody else at that address is turned down."""
    sock.settimeout(IDLE_SECONDS)
    stream = wrap(client_context(identity, pem), sock)
    if fingerprint(stream.getpeercert(True)) != peer:
        stream.close()
        raise ssl.SSLError("another device")
    return stream


class Server:
    """Listens on TCP; `handle` also takes the connections that come from Bluetooth."""
    def __init__(self, identity, peers, receiver, port=PORT):
        self.identity, self.peers, self.receiver, self.port = identity, peers, receiver, port
        self.confirm = None          # set while the pairing screen is open
        self.paired = lambda peer, error: None
        self.bluetooth_on = lambda: True
        self.met = lambda peer: None    # a paired device connected over Bluetooth
        self.heard = lambda peer, info: None     # somebody asked over WiFi, saying who it is
        self.slots = threading.BoundedSemaphore(MAX_CONNECTIONS)
        self.sockets = []

    def start(self, address="0.0.0.0"):
        tcp = socket.create_server((address, self.port))
        self.port = tcp.getsockname()[1]
        udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            udp.bind((address, self.port))
        except OSError:
            udp.close()
            tcp.close()
            raise
        self.sockets = [tcp, udp]
        threading.Thread(target=self._accept, args=(tcp,), daemon=True).start()
        threading.Thread(target=self._answer, args=(udp,), daemon=True).start()

    def stop(self):
        for sock in self.sockets:
            try:
                sock.shutdown(socket.SHUT_RDWR)     # wakes the thread that waits in it
            except OSError:
                pass
            sock.close()
        self.sockets = []

    def _accept(self, tcp):
        while True:
            try:
                sock, address = tcp.accept()
            except OSError:
                return
            if not self.slots.acquire(blocking=False):
                sock.close()
                continue
            threading.Thread(target=self._serve, args=(sock, address[0]), daemon=True).start()

    def _serve(self, sock, address):
        try:
            self.handle(sock, address)
        except (HopError, OSError, ValueError):
            pass                     # the other side sees the connection close
        finally:
            self.slots.release()

    def handle(self, sock, address=None, bluetooth=None):
        sock.settimeout(IDLE_SECONDS)
        with wrap(server_context(self.identity, self.peers), sock, server=True) as stream:
            der = stream.getpeercert(True)
            if der:
                peer = fingerprint(der)
                if not self.peers.get(peer):
                    return
                if address:
                    self.peers.worked_at(peer, address)
                if bluetooth:
                    self.peers.bluetooth_at(peer, bluetooth)
                    self.met(peer)
                self.receiver.handle(stream, peer)
            elif self.confirm:
                self._pair(stream, self.confirm, address, bluetooth)
            else:
                read_message(stream, "pair")
                send_message(stream, "reject", reason="pair_closed")
                finish(stream)

    def _pair(self, stream, ask, address, bluetooth):
        shown = False

        def confirm(code, peer, gone):
            nonlocal shown
            accepted = ask(code, peer, gone)      # "busy" when there is another code on the screen
            shown = True
            return accepted

        stream.settimeout(PAIR_SECONDS)
        try:
            peer = pairing.answer(stream, self.identity, self.peers, confirm, address)
        except (HopError, OSError, ValueError) as error:
            code = getattr(error, "code", "lost")
            if shown or code == "version":  # anything else that connects must not end the pairing
                self.paired(None, code)
            return
        if bluetooth:
            self.peers.bluetooth_at(peer, bluetooth)
        self.paired(peer, None)

    def _answer(self, udp):
        about = {"hop": 1, "id": self.identity.id, "name": self.identity.name, "kind": self.identity.kind,
                 "port": self.port}
        while True:
            try:
                data, address = udp.recvfrom(512)
                if not data and not self.sockets:
                    return
                question = json.loads(data)
                if isinstance(question, dict) and question.get("hop") == 1 and question.get("ask") is True:
                    udp.sendto(json.dumps({**about, "bluetooth": self.bluetooth_on()}).encode(), address)
                    if isinstance(question.get("id"), str):
                        self.heard(question["id"], question)
            except (ValueError, RecursionError):
                continue
            except OSError:
                if not self.sockets or udp.fileno() < 0:
                    return


def own_address():
    """This device's address in the network, to type it on the other one."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        try:
            udp.connect((gateway() or "192.0.2.1", 9))      # sends nothing
            return udp.getsockname()[0]
        except OSError:
            return None


def gateway():
    """The router, which is the phone or the PC when it makes the network."""
    try:
        with open("/proc/net/route", encoding="ascii") as routes:
            for line in routes.readlines()[1:]:
                fields = line.split()
                if fields[1] == "00000000" and fields[2] != "00000000":
                    return str(ipaddress.ip_address(int.from_bytes(bytes.fromhex(fields[2]), "little")))
    except (OSError, ValueError, IndexError):
        pass
    return None


def discover(seconds=1.0, targets=("255.255.255.255",), port=PORT, about=None, wanted=(), times=2):
    """Devices that answer now: id -> {name, kind, address, port, bluetooth (whether it is on)}. Only hints; TLS proves who they are.
    It asks `times`, because one packet is easily lost, and ends early when all `wanted` have answered. `about` is what
    the question says of this device, but not to everybody: some routers only let through what goes to everybody, so getting
    that proves nothing."""
    found = {}
    plain, question = [json.dumps({"hop": 1, "ask": True, **more}).encode() for more in ({}, about or {})]
    began, asked = time.monotonic(), 0
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        while not wanted or not found.keys() >= set(wanted):
            past = time.monotonic() - began
            if past >= seconds:
                break
            if asked < times and past >= asked * seconds / (times + 1):
                asked += 1
                for target in targets:
                    try:
                        udp.sendto(plain if target.endswith(".255") else question, (target, port))
                    except OSError:
                        continue
            following = asked * seconds / (times + 1) if asked < times else seconds
            udp.settimeout(max(.01, following - past))
            try:
                data, address = udp.recvfrom(2048)
            except TimeoutError:
                continue
            except OSError:
                break
            try:
                info = json.loads(data)
                if info["hop"] == 1 and info["kind"] in KINDS and type(info["port"]) is int:
                    name = "".join(c for c in str(info["name"]) if c.isprintable())[:64]
                    found[str(info["id"])[:64]] = {"name": name, "kind": info["kind"], "address": address[0],
                                                   "port": info["port"], "bluetooth": info.get("bluetooth") is not False}
            except (ValueError, KeyError, TypeError, RecursionError):
                continue
    return found


def connect(identity, peers, peer, port=PORT):
    """A TLS stream to a paired device over WiFi: where it was the last time first, then wherever it answers."""
    item = peers.get(peer)
    if not item:
        raise HopError("not_paired")
    tried, last = set(), OSError("no answer")

    def attempt(address, at):
        tried.add((address, at))
        stream = secure(socket.create_connection((address, at), CONNECT_SECONDS), identity, peer, item["cert"])
        peers.worked_at(peer, address)
        return stream

    for address in [*item["addresses"], gateway()]:
        if address and (address, port) not in tried:
            try:
                return attempt(address, port)
            except OSError as error:
                last = error
    info = discover(port=port).get(peer)
    if info and (info["address"], info["port"]) not in tried:
        return attempt(info["address"], info["port"])
    raise last


def pair(identity, peers, address, confirm, port=PORT):
    sock = socket.create_connection((address, port), CONNECT_SECONDS)
    sock.settimeout(PAIR_SECONDS)
    with wrap(pairing_context(), sock) as stream:
        return pairing.ask(stream, identity, peers, confirm, address)
