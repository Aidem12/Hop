"""Pairing: both screens show the same six digits, and both people say yes."""
import hashlib
import secrets
import select
import ssl

from .identity import KINDS
from .wire import PROTOCOL, HopError, bluetooth_address, finish, read_message, send_message, text

NONCE = 32


def code_of(der_a, der_b, nonce_a, nonce_b):
    digest = hashlib.sha256(b"hop-pair-1" + der_a + der_b + nonce_a + nonce_b).digest()
    return f"{int.from_bytes(digest, 'big') % 1_000_000:06d}"


def _nonce(message):
    try:
        nonce = bytes.fromhex(message["nonce"])
    except (KeyError, TypeError, ValueError) as error:
        raise HopError("protocol") from error
    if len(nonce) != NONCE:
        raise HopError("protocol")
    return nonce


def _who(message):
    if message.get("kind") not in KINDS:
        raise HopError("protocol")
    return {"name": text(message, "name") or message["kind"], "kind": message["kind"],
            "bluetooth": bluetooth_address(message.get("bluetooth"))}


def _agree(stream, code, peer, confirm):
    theirs = None

    def gone():
        """Whether the other side said no or left: then there is nothing to answer."""
        nonlocal theirs
        if theirs is None and (stream.pending() or select.select([stream], [], [], 0)[0]):
            try:
                theirs = read_message(stream, "confirm").get("ok") is True
            except (HopError, OSError, ValueError):
                theirs = False
        return theirs is False

    ok = bool(confirm(code, peer, gone))
    if theirs is False:
        raise HopError("pair_refused")
    send_message(stream, "confirm", ok=ok)
    if not ok or not (theirs or read_message(stream, "confirm").get("ok") is True):
        raise HopError("pair_refused")


def ask(stream, identity, peers, confirm, address=None):
    """The device that starts. `confirm(code, peer, gone)` shows the digits and returns the answer."""
    der_b = stream.getpeercert(True)
    mine = secrets.token_bytes(NONCE)
    send_message(stream, "pair", protocol=PROTOCOL, name=identity.name, kind=identity.kind, cert=identity.pem,
                 bluetooth=identity.bluetooth,
                 commit=hashlib.sha256(mine + identity.der).hexdigest())
    answer = read_message(stream, "pair", "reject")
    if answer["type"] == "reject":
        raise HopError("pair_closed")
    peer, theirs = _who(answer), _nonce(answer)
    send_message(stream, "reveal", nonce=mine.hex())
    _agree(stream, code_of(identity.der, der_b, mine, theirs), peer, confirm)
    return peers.add(peer["name"], peer["kind"], ssl.DER_cert_to_PEM_cert(der_b), address, peer["bluetooth"])


def answer(stream, identity, peers, confirm, address=None):
    """The device that shows its pairing screen."""
    request = read_message(stream, "pair")
    if request.get("protocol") != PROTOCOL:
        raise HopError("version")
    peer = _who(request)
    try:
        der_a = ssl.PEM_cert_to_DER_cert(request["cert"])
    except (KeyError, TypeError, ValueError, AttributeError) as error:
        raise HopError("protocol") from error
    mine = secrets.token_bytes(NONCE)
    send_message(stream, "pair", name=identity.name, kind=identity.kind, nonce=mine.hex(),
                 bluetooth=identity.bluetooth)
    theirs = _nonce(read_message(stream, "reveal"))
    if not isinstance(request.get("commit"), str) or not secrets.compare_digest(
            hashlib.sha256(theirs + der_a).hexdigest().encode(), request["commit"].encode()):
        raise HopError("protocol")
    _agree(stream, code_of(der_a, identity.der, theirs, mine), peer, confirm)
    added = peers.add(peer["name"], peer["kind"], ssl.DER_cert_to_PEM_cert(der_a), address, peer["bluetooth"])
    finish(stream)
    return added
