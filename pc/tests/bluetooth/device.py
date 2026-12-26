"""A Deck or a phone on a simulated Bluetooth, for run.py. Takes one of the controllers that btvirt makes for itself.

What arrives over RFCOMM goes to the Python side of the Deck (deck/tests/peer.py) and back, so this is only the radio.
Its orders, one on each line: beacon ID, pair ADDRESS, send ADDRESS, forget.
"""
import asyncio
import sys

from bumble import rfcomm
from bumble.core import UUID, AdvertisingData, PhysicalTransport
from bumble.device import Device
from bumble.hci import Address, OwnAddressType
from bumble.pairing import PairingConfig, PairingDelegate
from bumble.transport import open_transport

SERVICE = UUID("7b0f5b2e-64c1-4d0e-9a3b-0d5e6c1f4a27")
CHANNEL = {"deck": 27, "android": 9}          # a phone has it anywhere, and says where


def say(*words):
    print(*words, flush=True)


class Person(PairingDelegate):
    async def compare_numbers(self, number, digits):
        say("number", f"{number:06}")
        return True


async def bridge(dlc, port, first=b""):
    early, there, back = bytearray(first), 0, 0
    dlc.sink = early.extend             # the other side does not wait for the connection to the Deck
    reader, writer = await asyncio.open_connection("127.0.0.1", port)

    def arrives(data):
        nonlocal there
        there += len(data)
        writer.write(data)
    arrives(bytes(early))
    dlc.sink = arrives
    dlc.on("close", writer.close)
    try:
        while data := await reader.read(4096):
            back += len(data)
            dlc.write(data)
            await dlc.drain()
        if dlc.state == rfcomm.DLC.State.CONNECTED:
            await dlc.disconnect()
    except (OSError, asyncio.CancelledError):
        pass
    say("closed", there, back)


async def main(kind, controller, port):
    async with await open_transport(controller) as (source, sink):
        device = Device.with_hci(kind, Address("F0:F1:F2:F3:F4:F5"), source, sink)
        device.classic_enabled = True
        device.pairing_config_factory = lambda _: PairingConfig(
            sc=True, mitm=True, bonding=True, delegate=Person(PairingDelegate.IoCapability.DISPLAY_OUTPUT_AND_YES_NO_INPUT))
        server, tasks = rfcomm.Server(device), set()

        def go(work):
            task = asyncio.create_task(work)
            tasks.add(task)
            task.add_done_callback(lambda done: (tasks.discard(done), not done.cancelled() and done.exception() and say("error", repr(done.exception()))))

        def arrived(dlc):
            say("connected")
            go(bridge(dlc, port))

        server.listen(arrived, CHANNEL[kind])
        if kind == "android":
            device.sdp_service_records = {0x10001: rfcomm.make_service_sdp_records(0x10001, CHANNEL[kind], SERVICE)}
        await device.power_on()
        await device.set_discoverable(True)
        await device.set_connectable(True)
        address = str(device.public_address).split("/")[0]
        say("ready", address)
        lines = asyncio.StreamReader()
        await asyncio.get_running_loop().connect_read_pipe(lambda: asyncio.StreamReaderProtocol(lines), sys.stdin)

        async def reach(place):
            # Hop greets now and then, and its connection stays a while: there can only be one.
            while device.find_connection_by_bd_addr(Address(place, Address.PUBLIC_DEVICE_ADDRESS), PhysicalTransport.BR_EDR):
                await asyncio.sleep(.2)
            link = await device.connect(place, transport=PhysicalTransport.BR_EDR)
            await device.authenticate(link)
            await device.encrypt(link)
            return link

        async def order(words):
            if words[0] == "beacon":
                data = b"HOP1\x01" + bytes.fromhex(words[1])[:8] + bytes.fromhex(address.replace(":", ""))
                await device.start_advertising(own_address_type=OwnAddressType.PUBLIC, auto_restart=True, advertising_interval_min=100, advertising_interval_max=150,
                                               advertising_data=bytes(AdvertisingData([(AdvertisingData.FLAGS, b"\x02"), (AdvertisingData.MANUFACTURER_SPECIFIC_DATA, b"\xff\xff" + data)])))
            elif words[0] == "pair":
                link = await reach(words[1])
                say("paired")
                await asyncio.sleep(1)
                await link.disconnect()
            elif words[0] == "send":
                link = await reach(words[1])
                client = await rfcomm.Client(link).start()
                await bridge(await client.open_dlc(27), port + 1, b"send\n")
                await link.disconnect()
            elif words[0] == "forget":
                await device.keystore.delete_all()
            say("done", words[0])

        async def insist(words):
            for left in (3, 2, 1, 0):
                try:
                    return await order(words)
                except Exception as error:
                    say("again" if left else "gave up", words[0], repr(error))
                    await asyncio.sleep(1)

        while line := await lines.readline():
            go(insist(line.decode().split()))


asyncio.run(main(sys.argv[1], sys.argv[2], int(sys.argv[3])))
