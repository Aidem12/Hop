"""What can be sent from the panel: the newest files of a few folders and the Steam screenshots.

The panel names a file by its folder and its name; paths never come from it, and links are ignored.
"""
import base64
import os
import re
import stat
from pathlib import Path

from .wire import HopError

FOLDERS = {"downloads": ("XDG_DOWNLOAD_DIR", "Downloads"), "pictures": ("XDG_PICTURES_DIR", "Pictures"),
           "documents": ("XDG_DOCUMENTS_DIR", "Documents")}
LINE = re.compile(r'^\s*(XDG_[A-Z]+_DIR)\s*=\s*"\$HOME/([^/"]+)/?"\s*$', re.MULTILINE)
SHOT = re.compile(r"(\d{1,20})/(\d{1,20})/([\w-]+\.(?:jpg|png))", re.ASCII)
MAX_LISTED = 60
MAX_PREVIEW = 8 * 1024 * 1024
MAX_FULL = 20 * 1024 * 1024
MOVED_SECONDS = 60           # between a file being in its place and the note that it was received
IMAGES = ((b"\xff\xd8\xff", "jpeg"), (b"\x89PNG\r\n\x1a\n", "png"), (b"GIF8", "gif"))


def image(path, most=MAX_PREVIEW):
    """An image as a data URL, or None for anything else. Links are not followed."""
    try:
        with open(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as file:
            info = os.fstat(file.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_size > most:
                return None
            start = file.read(12)
            kind = next((kind for mark, kind in IMAGES if start.startswith(mark)), None)
            if start[:4] == b"RIFF" and start[8:] == b"WEBP":
                kind = "webp"
            if not kind:
                return None
            return f"data:image/{kind};base64," + base64.b64encode(start + file.read(most)).decode()
    except OSError:
        return None


class Library:
    def __init__(self, home):
        self.home = Path(home)
        try:
            text = (self.home / ".config/user-dirs.dirs").read_text(encoding="utf8")
        except (OSError, UnicodeError):
            text = ""
        chosen = {key: name for key, name in LINE.findall(text) if not name.startswith(".")}
        self.folders = {key: self.home / chosen.get(variable, name) for key, (variable, name) in FOLDERS.items()}

    def _shots(self):
        base = self.home / ".local/share/Steam/userdata"
        for path in base.glob("*/760/remote/*/screenshots/*"):
            parts = path.relative_to(base).parts
            name = f"{parts[0]}/{parts[3]}/{parts[5]}"
            if SHOT.fullmatch(name):
                yield name, path

    def _files(self, place):
        if place == "shots":
            return self._shots()
        if place not in self.folders:
            raise HopError("not_found")
        try:
            return [(path.name, path) for path in self.folders[place].iterdir() if not path.name.startswith(".")]
        except OSError:
            return []

    def newest(self, place, limit=MAX_LISTED):
        found = []
        for name, path in self._files(place):
            try:
                info = os.lstat(path)
            except OSError:
                continue
            if stat.S_ISREG(info.st_mode):
                found.append({"place": place, "id": name, "name": path.name, "size": info.st_size,
                              "modified": int(info.st_mtime)})
        found.sort(key=lambda item: -item["modified"])
        return found[:limit]

    def preview(self, place, name, full=False):
        path = self.path(place, name)
        if full:
            return image(path, MAX_FULL)
        small = image(path.parent / "thumbnails" / f"{path.stem}.jpg") if place == "shots" else None     # made by Steam
        return small or image(path)

    def delete_received(self, name, received):
        """Deletes a file that was received at that time, never one that took its name later."""
        path = self.path("downloads", name)
        try:
            info = os.lstat(path)
        except FileNotFoundError:
            return
        if not stat.S_ISREG(info.st_mode) or info.st_ctime > received + MOVED_SECONDS:
            raise HopError("replaced")
        path.unlink()

    def path(self, place, name):
        if not isinstance(name, str):
            raise HopError("not_found")
        if place == "shots":
            match = SHOT.fullmatch(name)
            if not match:
                raise HopError("not_found")
            user, app, file = match.groups()
            return self.home / ".local/share/Steam/userdata" / user / "760/remote" / app / "screenshots" / file
        if place not in self.folders or not name or "/" in name or "\0" in name or name.startswith("."):
            raise HopError("not_found")
        return self.folders[place] / name
