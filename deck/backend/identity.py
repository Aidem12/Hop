"""This device's certificate, the paired devices and the TLS settings made from them."""
import hashlib
import json
import os
import secrets
import ssl
import subprocess
import threading
from pathlib import Path

KINDS = ("deck", "android", "pc")
# Exact certificates are compared, so their dates mean nothing: a device without internet may have a wrong clock.
NO_CHECK_TIME = 0x200000


def fingerprint(der):
    return hashlib.sha256(der).hexdigest()


def write_private(path, data):
    """Atomic, and only the user can read it."""
    partial = path.with_name(path.name + ".new")
    partial.unlink(missing_ok=True)
    with open(os.open(partial, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf8") as file:
        file.write(data)
    os.replace(partial, path)


class Identity:
    def __init__(self, folder, name, kind="deck"):
        folder = Path(folder)
        folder.mkdir(parents=True, exist_ok=True)
        self.name, self.kind = name, kind
        self.bluetooth = None        # this device's Bluetooth address, when known
        self.cert_path, self.key_path = folder / "device.crt", folder / "device.key"
        if not (self.cert_path.exists() and self.key_path.exists()):
            self._create()
        self.pem = self.cert_path.read_text()
        self.der = ssl.PEM_cert_to_DER_cert(self.pem)
        self.id = fingerprint(self.der)

    def _create(self):
        # Decky's own libraries would break the system's openssl.
        clean = {key: value for key, value in os.environ.items() if not key.startswith("LD_")}
        old = os.umask(0o077)
        try:
            subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                            "-sha256", "-days", "7300", "-subj", f"/CN=hop-{secrets.token_hex(8)}",
                            "-keyout", str(self.key_path), "-out", str(self.cert_path)],
                           check=True, capture_output=True, timeout=30, env=clean)
        finally:
            os.umask(old)


class Peers:
    """The paired devices, kept in a file: id -> {name, kind, cert, addresses, bluetooth, last, use};
    `last` is how they talked the last time, "wifi" or "bluetooth"; `use` is the only way that the two use, or "auto";
    `change` and `told`: see "The way that the two use" in docs/protocol.md."""
    def __init__(self, path):
        self.path = Path(path)
        self.lock = threading.Lock()
        try:
            self.items = json.loads(self.path.read_text(encoding="utf8"))
        except (OSError, ValueError):
            self.items = {}

    def _save(self):
        write_private(self.path, json.dumps(self.items, ensure_ascii=False, indent=1))

    def add(self, name, kind, pem, address=None, bluetooth=None):
        peer = fingerprint(ssl.PEM_cert_to_DER_cert(pem))
        with self.lock:
            self.items[peer] = {"name": name, "kind": kind, "cert": pem, "bluetooth": bluetooth,
                                "addresses": [address] if address else [], "last": "wifi" if address else None}
            self._save()
        return peer

    def get(self, peer):
        with self.lock:
            return dict(self.items[peer]) if peer in self.items else None

    def remove(self, peer):
        with self.lock:
            if self.items.pop(peer, None):
                self._save()

    def worked_at(self, peer, address):
        """Keep the last addresses that worked, the newest first."""
        with self.lock:
            item = self.items.get(peer)
            if item and (item["addresses"][:1] != [address] or item.get("last") != "wifi"):
                item["last"] = "wifi"
                item["addresses"] = [address, *(old for old in item["addresses"] if old != address)][:4]
                self._save()

    def bluetooth_at(self, peer, address):
        with self.lock:
            item = self.items.get(peer)
            if item and (item["bluetooth"], item.get("last")) != (address, "bluetooth"):
                item["bluetooth"], item["last"] = address, "bluetooth"
                self._save()

    def use(self, peer, way):
        """What the person chose here."""
        with self.lock:
            item = self.items.get(peer)
            if item and item.get("use", "auto") != way:
                item.update(use=way, change=item.get("change", 0) + 1, told=False)
                self._save()

    def agree(self, peer, way, change, first):
        """What the other device says; `first` when this one has the lowest id. Returns what holds."""
        with self.lock:
            item = self.items[peer]
            mine = item.get("use", "auto"), item.get("change", 0)
            if change > mine[1] or change == mine[1] and way != mine[0] and not first:
                mine = way, change
            now = {"use": mine[0], "change": mine[1], "told": mine == (way, change)}
            if any(item.get(key) != value for key, value in now.items()):
                item.update(now)
                self._save()
            return mine

    def all(self):
        with self.lock:
            return {peer: dict(item) for peer, item in self.items.items()}

    def certificates(self):
        with self.lock:
            return "".join(item["cert"] for item in self.items.values())


def _context(side):
    context = ssl.SSLContext(side)
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    # The certificate itself is trusted, whoever signed it.
    context.verify_flags |= NO_CHECK_TIME | ssl.VERIFY_X509_PARTIAL_CHAIN
    return context


def server_context(identity, peers):
    """Paired devices show their certificate; a connection without one can only pair."""
    context = _context(ssl.PROTOCOL_TLS_SERVER)
    context.num_tickets = 0
    context.load_cert_chain(identity.cert_path, identity.key_path)
    known = peers.certificates()
    if known:
        context.load_verify_locations(cadata=known)
    context.verify_mode = ssl.CERT_OPTIONAL
    return context


def client_context(identity, pem):
    context = _context(ssl.PROTOCOL_TLS_CLIENT)
    context.load_cert_chain(identity.cert_path, identity.key_path)
    context.load_verify_locations(cadata=pem)
    context.verify_mode = ssl.CERT_REQUIRED
    return context


def pairing_context():
    """Accepts any certificate: the six digits prove it afterwards."""
    return _context(ssl.PROTOCOL_TLS_CLIENT)
