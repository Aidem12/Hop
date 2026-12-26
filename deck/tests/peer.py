"""The Python side of Hop for the tests of the other apps: python3 tests/peer.py PORT [seconds]

PORT takes devices like the Deck does. PORT+1 takes a line with an order:
  code            the digits it saw last
  files           name, size and SHA-256 of each file received, as JSON
  pair / send     then it speaks as the one that connects, over that same connection
"""
import hashlib
import json
import socket
import sys
import tempfile
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from backend import network, pairing, receive
from backend.identity import Identity, Peers
from backend.send import Sending

receive.RESERVE = 0


def main(port, seconds):
    root = Path(tempfile.mkdtemp(prefix="hop-peer-"))
    identity = Identity(root / "id", "Test Deck", "deck")
    identity.bluetooth = "AA:BB:CC:DD:EE:FF"
    peers = Peers(root / "id/peers.json")
    receiver = receive.Receiver(root / "in")
    receiver.agree = lambda peer, use, change: peers.agree(peer, use, change, False)
    server = network.Server(identity, peers, receiver, port)
    codes = []
    server.confirm = lambda code, peer, _: codes.append(code) or True
    server.start()

    def order(sock):
        line = b""
        while not line.endswith(b"\n"):
            line += sock.recv(1)
        word = line.decode().strip()
        if word == "code":
            sock.sendall(codes[-1].encode())
        elif word == "files":
            files = [{"name": p.name, "size": p.stat().st_size, "sha256": hashlib.sha256(p.read_bytes()).hexdigest()}
                     for p in sorted((root / "in").iterdir()) if p.is_file()]
            sock.sendall(json.dumps(files).encode())
        elif word == "pair":
            sock.settimeout(20)
            stream = network.wrap(network.pairing_context(), sock)
            pairing.ask(stream, identity, peers, server.confirm)
            stream.close()
        elif word == "send":
            peer = list(peers.all())[-1]
            (root / "out").mkdir(exist_ok=True)
            files = []
            for name, size in (("uno.bin", 3_000_000), ("vacío.txt", 0), ("dos.bin", 5)):
                files.append(root / "out" / name)
                files[-1].write_bytes(bytes(i * 7 % 251 for i in range(size)))
            job = Sending(files, [("wifi", lambda: network.secure(sock, identity, peer, peers.get(peer)["cert"]))])
            print("send:", job.run(), job.error, flush=True)
        sock.close()

    def quiet(sock):
        try:
            order(sock)
        except Exception as error:
            print("order:", repr(error), flush=True)
            sock.close()

    control = socket.create_server(("0.0.0.0", port + 1))
    threading.Timer(seconds, control.close).start()
    print("ready", flush=True)
    try:
        while True:
            threading.Thread(target=quiet, args=(control.accept()[0],), daemon=True).start()
    except OSError:
        pass


if __name__ == "__main__":
    main(int(sys.argv[1]), int(sys.argv[2]) if len(sys.argv) > 2 else 120)
