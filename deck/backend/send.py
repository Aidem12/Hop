"""Sending files over the first route that answers, and over the next one if it stops."""
import hashlib
import os
import secrets
import stat
import threading
from pathlib import Path

from .wire import PROTOCOL, HopError, read_message, send_cancel, send_chunk, send_message

CHUNK = 64 * 1024
TRIES = 4                 # rounds over all the routes without any progress
PAUSE = 1.0
APPROVAL_SECONDS = 60


class Sending:
    """`routes` is a list of (name, connect); connect() gives an open TLS stream to the right device."""
    def __init__(self, paths, routes, changed=lambda status: None):
        self.id = secrets.token_hex(16)
        self.routes, self.changed = routes, changed
        self.files = []
        for path in map(Path, paths):
            info = os.lstat(path)
            if not stat.S_ISREG(info.st_mode):
                raise HopError("not_file", path.name)
            self.files.append({"path": path, "name": path.name, "size": info.st_size, "time": info.st_mtime_ns})
        if not self.files:
            raise HopError("nothing")
        self.total = sum(file["size"] for file in self.files)
        self.done = 0
        self.index = 0
        self.route = None
        self.state = "connecting"    # connecting, running, done, cancelled, failed
        self.error = None
        self.cancelled = threading.Event()

    def status(self):
        current = self.files[self.index]["name"] if self.index < len(self.files) else ""
        return {"id": self.id, "state": self.state, "route": self.route, "total": self.total, "done": self.done,
                "items": len(self.files), "finished": self.index, "current": current, "error": self.error}

    def _set(self, state, error=None):
        self.state, self.error = state, error
        self.changed(self.status())

    def cancel(self):
        self.cancelled.set()

    def run(self):
        left, last = TRIES, None
        while left:
            before = self.done
            for name, connect in self.routes:
                if self.cancelled.is_set():
                    self._set("cancelled")
                    return self.state
                self.route = name
                self._set("connecting")
                try:
                    stream = connect()
                    try:
                        self._send(stream)
                    finally:
                        stream.close()
                    self._set("done")
                    return self.state
                except HopError as error:
                    self._set("cancelled" if error.code == "cancelled" else "failed", error.code)
                    return self.state
                except OSError as error:
                    last = error
            left = TRIES if self.done > before else left - 1
            if left:
                self.cancelled.wait(PAUSE)
        self._set("failed", "unreachable" if isinstance(last, OSError) and not self.done else "lost")
        return self.state

    def _send(self, stream):
        send_message(stream, "offer", protocol=PROTOCOL, id=self.id,
                     files=[{"name": file["name"], "size": file["size"]} for file in self.files])
        usual = stream.gettimeout()
        stream.settimeout(APPROVAL_SECONDS)
        answer = read_message(stream, "accept", "reject")
        stream.settimeout(usual)
        if answer["type"] == "reject":
            raise HopError(str(answer.get("reason"))[:32])
        index, offset = answer.get("index"), answer.get("offset")
        if type(index) is not int or type(offset) is not int or not 0 <= index <= len(self.files) or offset < 0 \
                or offset > (self.files[index]["size"] if index < len(self.files) else 0):
            raise HopError("protocol")
        self.index = index
        self.done = sum(file["size"] for file in self.files[:index]) + offset
        self._set("running")
        while self.index < len(self.files):
            self._file(stream, self.files[self.index], offset)
            result = read_message(stream, "saved", "error")
            if result["type"] == "error":
                raise HopError(str(result.get("code"))[:32], self.files[self.index]["name"])
            self.index += 1
            offset = 0

    def _file(self, stream, file, offset):
        digest, position = hashlib.sha256(), 0
        try:
            source = open(os.open(file["path"], os.O_RDONLY | os.O_NOFOLLOW), "rb")
        except OSError as error:
            raise HopError("not_found", file["name"]) from error
        with source:
            info = os.fstat(source.fileno())
            if (info.st_size, info.st_mtime_ns) != (file["size"], file["time"]):
                raise HopError("changed", file["name"])
            while position < file["size"]:
                if self.cancelled.is_set():
                    send_cancel(stream)
                    raise HopError("cancelled")
                # What the other side already has is read again only for the check at the end.
                want = min(CHUNK, (offset if position < offset else file["size"]) - position)
                data = source.read(want)
                if not data:
                    raise HopError("changed", file["name"])
                digest.update(data)
                if position >= offset:
                    send_chunk(stream, data)
                    self.done += len(data)
                position += len(data)
        send_chunk(stream, b"")
        send_message(stream, "end", sha256=digest.hexdigest())
