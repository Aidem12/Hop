"""Receiving files into one folder.

- Names come from another device: anything that could leave the folder or hide the file is replaced.
- Nothing is overwritten: a name in use gets " (2)", " (3)"…
- Files arrive in a hidden folder and move to their place only when complete and checked.
- A cut connection keeps what arrived, so the same transfer goes on where it was.
"""
import errno
import hashlib
import os
import re
import shutil
import threading
import time
from pathlib import Path

from .wire import PROTOCOL, HopError, finish, read_chunk, read_message, send_message

PARTIALS = ".hop-partial"
RESERVE = 512 * 1024 * 1024
MAX_FILES = 1000
KEEP_SECONDS = 30 * 60        # a transfer that was cut can go on for this long
FORBIDDEN = set('/\\:*?"<>|')
TRANSFER_ID = re.compile(r"[0-9a-f]{32}")


def safe_name(name):
    if not isinstance(name, str):
        raise HopError("protocol")
    name = "".join("_" if c in FORBIDDEN or not c.isprintable() else c for c in name)
    name = name.strip().lstrip(".").rstrip(". ") or "file"
    stem, ext = os.path.splitext(name)
    ext = ext if len(ext.encode()) <= 32 else ""
    stem = stem if ext else name
    # Room for " (2)" within the 255 bytes of a name.
    return stem.encode()[:240 - len(ext.encode())].decode(errors="ignore").rstrip(". ") + ext


def unique_name(folder, name):
    stem, ext = os.path.splitext(name)
    candidate, number = name, 2
    while os.path.lexists(folder / candidate):
        candidate, number = f"{stem} ({number}){ext}", number + 1
    return candidate


class Incoming:
    """One transfer that is arriving; it outlives its connection."""
    def __init__(self, peer, transfer, files, folder):
        self.peer, self.id, self.files, self.folder = peer, transfer, files, folder
        self.partial = folder / PARTIALS / f"{peer[:16]}-{transfer}"
        self.total = sum(file["size"] for file in files)
        self.done = 0
        self.index = 0
        self.names = []
        self.state = "running"      # running, waiting, done, cancelled, failed
        self.error = None
        self.touched = time.monotonic()
        self.stream = None
        self.lock = threading.Lock()

    def status(self):
        current = self.files[self.index]["name"] if self.index < len(self.files) else ""
        return {"id": self.id, "peer": self.peer, "state": self.state, "total": self.total, "done": self.done,
                "items": len(self.files), "finished": self.index, "current": current, "names": list(self.names),
                "error": self.error}

    def stop(self, state, error=None):
        self.state, self.error = state, error
        self.partial.unlink(missing_ok=True)

    def close_stream(self):
        stream = self.stream
        if stream:
            try:
                stream.shutdown_now()
            except OSError:
                pass


class Receiver:
    def __init__(self, folder, approve=lambda peer, files: True, changed=lambda status: None):
        self.folder = Path(folder)
        self.approve, self.changed = approve, changed
        self.agree = lambda peer, use, change: (use, change)     # what holds, when a device says which way to use
        self.transfers = {}
        self.lock = threading.Lock()
        shutil.rmtree(self.folder / PARTIALS, ignore_errors=True)

    def _files(self, offer):
        files = offer.get("files")
        if offer.get("protocol") != PROTOCOL:
            raise HopError("version")
        if not isinstance(files, list) or not 0 < len(files) <= MAX_FILES:
            raise HopError("too_many")
        result = []
        for file in files:
            if not isinstance(file, dict) or type(file.get("size")) is not int or not 0 <= file["size"] < 2 ** 53:
                raise HopError("protocol")
            result.append({"name": safe_name(file.get("name")), "size": file["size"]})
        return result

    def _expire(self):
        now = time.monotonic()
        for key, item in list(self.transfers.items()):
            if item.state != "running" and now - item.touched > KEEP_SECONDS:
                if item.state == "waiting":
                    item.stop("failed", "lost")
                    self.changed(item.status())
                del self.transfers[key]

    def cancel(self, transfer):
        with self.lock:
            items = [item for item in self.transfers.values() if item.id == transfer]
        for item in items:
            if item.state in ("running", "waiting"):
                item.state = "cancelled"
                item.close_stream()
                with item.lock:
                    item.stop("cancelled")
                self.changed(item.status())

    def _find(self, peer, offer):
        transfer = offer.get("id")
        if not isinstance(transfer, str) or not TRANSFER_ID.fullmatch(transfer):
            raise HopError("protocol")
        files = self._files(offer)
        with self.lock:
            self._expire()
            item = self.transfers.get((peer, transfer))
        if item:
            if item.files != files:
                raise HopError("protocol")
            if item.state in ("cancelled", "failed"):
                raise HopError(item.error or item.state)
            return item
        self.folder.mkdir(parents=True, exist_ok=True)
        if shutil.disk_usage(self.folder).free - sum(file["size"] for file in files) < RESERVE:
            raise HopError("no_space")
        if not self.approve(peer, files):
            raise HopError("refused")
        item = Incoming(peer, transfer, files, self.folder)
        with self.lock:
            return self.transfers.setdefault((peer, transfer), item)

    def handle(self, stream, peer):
        offer = read_message(stream, "offer", "use")
        if offer["type"] == "use":
            use, change = self.agree(peer, offer.get("use"), offer.get("change"))
            send_message(stream, "use", use=use, change=change)
            finish(stream)
            return
        try:
            item = self._find(peer, offer)
        except HopError as error:
            send_message(stream, "reject", reason=error.code)
            finish(stream)
            return
        item.close_stream()          # the old connection may still be waiting for a WiFi that is gone
        with item.lock:
            if item.state == "cancelled":
                send_message(stream, "reject", reason="cancelled")
                return
            item.stream = stream
            finished = item.state == "done"
            item.state = "done" if finished else "running"
            try:
                self._receive(stream, item)
                item.state = "done"
                self.changed(item.status())
                finish(stream)
            except HopError as error:
                if item.state != "cancelled":
                    item.stop("cancelled" if error.code == "cancelled" else "failed", error.code)
                    if error.code != "cancelled":
                        send_message(stream, "error", code=error.code)
            except OSError as error:
                if getattr(error, "local", False):
                    item.stop("failed", "no_space" if error.errno in (errno.ENOSPC, errno.EDQUOT) else "io")
                    send_message(stream, "error", code=item.error)
                elif item.state == "running":
                    item.state = "waiting"
            finally:
                item.stream = None
                item.touched = time.monotonic()
                if item.state != "done":
                    self.changed(item.status())

    def _receive(self, stream, item):
        item.partial.parent.mkdir(exist_ok=True)
        offset = item.partial.stat().st_size if item.partial.exists() else 0
        item.done = sum(file["size"] for file in item.files[:item.index]) + offset
        send_message(stream, "accept", index=item.index, offset=offset)
        self.changed(item.status())
        while item.index < len(item.files):
            name = self._file(stream, item, item.files[item.index], offset)
            item.names.append(name)
            item.index += 1
            offset = 0
            send_message(stream, "saved", name=name)

    def _file(self, stream, item, file, offset):
        digest = hashlib.sha256()
        with _local():
            target = open(item.partial, "ab+")
        with target:
            with _local():
                target.seek(0)
                while data := target.read(1024 * 1024):
                    digest.update(data)
            size = offset
            while data := read_chunk(stream):
                size += len(data)
                if size > file["size"]:
                    raise HopError("protocol")
                with _local():
                    target.write(data)
                digest.update(data)
                item.done += len(data)
            with _local():
                target.flush()
                os.fsync(target.fileno())
        if read_message(stream, "end").get("sha256") != digest.hexdigest() or size != file["size"]:
            raise HopError("damaged")
        with _local(), self.lock:
            name = unique_name(self.folder, file["name"])
            os.rename(item.partial, self.folder / name)
        return name


class _local:
    """Marks errors of this device's drive, which a new connection would not fix. Never used around the network."""
    def __enter__(self):
        return self

    def __exit__(self, kind, error, trace):
        if isinstance(error, OSError):
            error.local = True
        return False
