"""Messages and chunks over any stream of bytes (TCP or Bluetooth). See docs/protocol.md."""
import json
import re
import struct

PROTOCOL = 1
MAX_MESSAGE = 1024 * 1024
MAX_CHUNK = 1024 * 1024
CANCEL = 0xFFFFFFFF
LENGTH = struct.Struct(">I")


class HopError(Exception):
    """An error the interface shows in the user's language, identified by `code`."""
    def __init__(self, code, name=""):
        super().__init__(code)
        self.code = code
        self.name = name


class Lost(ConnectionError):
    """The other side went away; the transfer can go on over a new connection."""


def read_exact(stream, size):
    data = bytearray(size)
    view, done = memoryview(data), 0
    while done < size:
        count = stream.recv_into(view[done:])
        if not count:
            raise Lost("closed")
        done += count
    return bytes(data)


def send_message(stream, type_, /, **values):
    data = json.dumps({"type": type_, **values}, ensure_ascii=False).encode()
    if len(data) > MAX_MESSAGE:
        raise HopError("too_many")
    stream.sendall(LENGTH.pack(len(data)) + data)


def read_message(stream, *kinds):
    size, = LENGTH.unpack(read_exact(stream, 4))
    if size > MAX_MESSAGE:
        raise HopError("protocol")
    try:
        message = json.loads(read_exact(stream, size))
    except (ValueError, RecursionError) as error:
        raise HopError("protocol") from error
    if not isinstance(message, dict) or message.get("type") not in kinds:
        raise HopError("protocol")
    return message


def send_chunk(stream, data):
    stream.sendall(LENGTH.pack(len(data)))
    if data:
        stream.sendall(data)


def send_cancel(stream):
    stream.sendall(LENGTH.pack(CANCEL))


def read_chunk(stream):
    """The next piece of a file; b"" at its end."""
    size, = LENGTH.unpack(read_exact(stream, 4))
    if size == CANCEL:
        raise HopError("cancelled")
    if size > MAX_CHUNK:
        raise HopError("protocol")
    return read_exact(stream, size) if size else b""


def text(message, key, limit=64):
    """A short text from the other device, safe to show."""
    value = message.get(key)
    if not isinstance(value, str):
        raise HopError("protocol")
    return "".join(c for c in value if c.isprintable()).strip()[:limit]


def finish(stream, seconds=3):
    """Wait for the other side to close: closing first can lose the last message, above all over Bluetooth."""
    try:
        stream.settimeout(seconds)
        while stream.recv(4096):
            pass
    except (OSError, ValueError):
        pass


ADDRESS = re.compile(r"(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")


def bluetooth_address(value):
    """A Bluetooth address, or None."""
    value = value.upper() if isinstance(value, str) else ""
    return value if ADDRESS.fullmatch(value) else None
