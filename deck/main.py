import asyncio
import contextlib
import os
import socket

import decky

from backend.service import Service
from backend.wire import HopError


class Plugin:
    async def _call(self, work, *args):
        """Runs in a thread; errors go to the panel as a code that it translates."""
        try:
            return await asyncio.to_thread(work, *args) or {"ok": True}
        except HopError as error:
            return {"error": error.code}
        except OSError as error:
            decky.logger.warning("%s: %s", getattr(work, "__name__", "call"), error)
            return {"error": "io"}

    def _finished(self, direction, status, name):
        single = (status.get("names") or [status["current"]])[0] if status["items"] == 1 else ""
        future = asyncio.run_coroutine_threadsafe(decky.emit(
            "transfer_finished", direction, status["state"], status["items"], name, single, status["error"] or ""),
            self.loop)
        future.add_done_callback(lambda done: done.exception())

    async def get_state(self):
        def work():
            self.service.refresh()
            return self.service.state()
        return await self._call(work)

    async def list_files(self, place):
        return await self._call(lambda: {"files": self.service.library.newest(place)})

    async def preview(self, place, name, full=False):
        return await self._call(lambda: {"image": self.service.library.preview(place, name, full is True)})

    async def delete(self, transfer, name):
        return await self._call(self.service.delete, transfer, name)

    async def send(self, peer, items):
        return await self._call(self.service.send, peer, items)

    async def cancel(self, transfer):
        return await self._call(self.service.cancel, transfer)

    async def clear(self):
        return await self._call(self.service.clear)

    async def start_pairing(self):
        return await self._call(self.service.start_pairing)

    async def search(self):
        return await self._call(self.service.search)

    async def pair_with(self, address, port):
        return await self._call(self.service.pair_with, address, port)

    async def answer_pairing(self, accepted):
        return await self._call(self.service.answer_pairing, accepted)

    async def stop_pairing(self):
        return await self._call(self.service.stop_pairing)

    async def use(self, peer, way):
        return await self._call(self.service.use, peer, way)

    async def set_notices(self, on):
        return await self._call(self.service.set_notices, on)

    async def set_on(self, on):
        return await self._call(self.service.set_on, on)

    async def forget(self, peer):
        return await self._call(self.service.forget, peer)

    async def _main(self):
        if os.geteuid() == 0:
            raise RuntimeError("Hop does not run as root: the files would not belong to the user.")
        self.loop = asyncio.get_running_loop()
        name = socket.gethostname()
        self.service = await asyncio.to_thread(
            Service, "Steam Deck" if name.lower() in ("steamdeck", "localhost") else name[:64], decky.DECKY_USER_HOME,
            decky.DECKY_PLUGIN_SETTINGS_DIR, self._finished, decky.logger.info)
        await asyncio.to_thread(self.service.start)
        decky.logger.info("Hop ready")

    async def _unload(self):
        with contextlib.suppress(AttributeError):
            await asyncio.to_thread(self.service.stop)
