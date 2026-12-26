"""Bluetooth sockets, run on its own by the system's Python: the one inside Decky may be built without Bluetooth.

    python3 rfcomm.py listen FD         hands over every connection that arrives
    python3 rfcomm.py connect FD MAC    hands over one connection, or prints why not

The open sockets go through the Unix socket FD, so Hop talks over them directly.
"""
import socket
import sys

SERVICE = bytes.fromhex("7b0f5b2e64c14d0e9a3b0d5e6c1f4a27")
CHANNEL = 27
SDP = 1
RFCOMM_UUID = b"\x00\x03"


def elements(data):
    """The (type, value) pairs of an SDP data element list."""
    at = 0
    while at < len(data):
        kind, size = data[at] >> 3, data[at] & 7
        at += 1
        if size < 5:
            length = 0 if kind == 0 else 1 << size
        else:
            width = 1 << (size - 5)
            length = int.from_bytes(data[at:at + width], "big")
            at += width
        if at + length > len(data):
            raise ValueError("cut")
        yield kind, data[at:at + length]
        at += length


def channel_in(data):
    """The RFCOMM channel in the answer: a sequence of the RFCOMM UUID and a one-byte number."""
    items = list(elements(data))
    if len(items) >= 2 and items[0][0] == 3 and items[0][1][-2:] == RFCOMM_UUID and items[1][0] == 1:
        return items[1][1][-1]
    for kind, value in items:
        if kind in (6, 7) and (found := channel_in(value)):
            return found
    return None


def find_channel(mac):
    """Ask the other device on which channel it has Hop; None when it does not."""
    with socket.socket(socket.AF_BLUETOOTH, socket.SOCK_SEQPACKET, socket.BTPROTO_L2CAP) as sock:
        sock.settimeout(8)
        sock.connect((mac, SDP))
        answer, more = b"", b"\x00"
        for number in range(1, 33):
            body = b"\x35\x11\x1c" + SERVICE + b"\x02\x00" + b"\x35\x03\x09\x00\x04" + more
            sock.send(b"\x06" + number.to_bytes(2, "big") + len(body).to_bytes(2, "big") + body)
            data = sock.recv(4096)
            if len(data) < 8 or data[0] != 7:
                return None
            size = int.from_bytes(data[5:7], "big")
            answer += data[7:7 + size]
            more = data[7 + size:]
            if more in (b"", b"\x00"):
                return channel_in(answer)
    return None


def main():
    command = sys.argv[1]
    parent = socket.socket(fileno=int(sys.argv[2]))
    if command == "listen":
        with socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM) as server:
            server.bind(("00:00:00:00:00:00", CHANNEL))
            server.listen(2)
            parent.sendall(b"ready\n" + b" " * 11)
            while True:
                sock, (mac, _) = server.accept()
                with sock:
                    socket.send_fds(parent, [mac.encode()], [sock.fileno()])
    mac = sys.argv[3]
    with socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM) as sock:
        channel = CHANNEL if "--fixed" in sys.argv else find_channel(mac)
        if not channel:
            sys.exit("no service")
        sock.settimeout(10)
        sock.connect((mac, channel))
        sock.setblocking(True)
        socket.send_fds(parent, [mac.encode()], [sock.fileno()])


if __name__ == "__main__":
    try:
        main()
    except (OSError, AttributeError, ValueError) as error:
        sys.exit(f"{type(error).__name__}: {error}")
