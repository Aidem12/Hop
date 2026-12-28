"""Bluetooth: takes connections and opens them, through rfcomm.py."""
import io
import os
import pty
import re
import shutil
import socket
import subprocess
import threading
import time
from pathlib import Path

from .network import secure
from .wire import Lost, bluetooth_address

SCRIPT = Path(__file__).with_name("rfcomm.py")
PYTHON = "/usr/bin/python3"
MESSAGE = 17                  # an address, or "ready" with spaces
CONNECT_SECONDS = 25          # looking up the service and connecting
AGAIN_SECONDS = 30
GREETING_SECONDS = 1          # closing at once can lose what is on its way
LOOK_SECONDS = 5              # how old the list of devices paired with the system can be
BEACON_SECONDS = 1.5
ANSWER_SECONDS = 4
INTERVAL = "interval 100 150"    # milliseconds; with the usual 1.28 s a phone that listens only now and then misses it
STOP_SECONDS = 6
SHOWN_SECONDS = 170           # the most it stays open to others; the system stops being visible after 180
COMPANY = "0xffff"            # the one for those that have none


def beacon_of(identity):
    """What the phone reads to know that this is Hop: see "Pairing" in docs/protocol.md."""
    address = bytes.fromhex((identity.bluetooth or "00:00:00:00:00:00").replace(":", ""))
    return b"HOP1" + bytes([1]) + bytes.fromhex(identity.id)[:8] + address


def clean_env():
    """Decky's own libraries would break the programs of the system."""
    return {key: value for key, value in os.environ.items() if not key.startswith(("LD_", "PYTHON"))}


def bluetoothctl(*words):
    program = shutil.which("bluetoothctl") or "/usr/bin/bluetoothctl"
    try:
        return subprocess.run([program, *words], capture_output=True, text=True, timeout=5, env=clean_env(),
                              stdin=subprocess.DEVNULL).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def visible():
    return "Discoverable: yes" in bluetoothctl("show")


def own_address():
    match = re.search(r"^Controller ([0-9A-F:]{17})", bluetoothctl("show"), re.MULTILINE)
    return bluetooth_address(match.group(1)) if match else None


def system_paired():
    return [address for address in re.findall(r"^Device ([0-9A-F:]{17})", bluetoothctl("devices", "Paired"), re.MULTILINE)
            if bluetooth_address(address)]


def start(parent_socket, command, *words):
    return subprocess.Popen([PYTHON, "-I", str(SCRIPT), command, str(parent_socket.fileno()), *words],
                            pass_fds=[parent_socket.fileno()], env=clean_env(), stdin=subprocess.DEVNULL,
                            stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)


def take(sock):
    """The next message and the connection that came with it."""
    data, fds, _, _ = socket.recv_fds(sock, MESSAGE, 1)
    return data.decode(errors="replace").strip(), socket.socket(fileno=fds[0]) if fds else None


class Bluetooth:
    """`handle(sock, bluetooth=address)` is given every connection that arrives."""
    def __init__(self, handle, log=lambda text: None, confirm=lambda number: False):
        """`confirm(number)` asks the person whether a phone that wants to pair with the system shows the same number."""
        self.handle, self.log, self.confirm = handle, log, confirm
        self.ready = False
        self.error = "starting"
        self.stopped = threading.Event()
        self.process = None
        self.keeper = None
        self.beacon = None
        self.beacon_on = False
        self.beacon_error = None
        self.opened = False           # made visible by Hop, so Hop hides it again
        self.lock = threading.Lock()
        self.calling = threading.RLock()     # there can only be one connection from here to each device
        self.known, self.looked = (), None
        self.on = True               # whether the system has it turned on, as far as it is known
        self.problem = None           # what went wrong with the last connection

    def paired(self):
        """The addresses paired with the system, for the panel: it never waits, so the first time there are none."""
        now = time.monotonic()
        if self.looked is None or now - self.looked > LOOK_SECONDS:
            self.looked = now
            threading.Thread(target=self._look, daemon=True).start()
        return self.known

    def _look(self):
        self.on = "Powered: yes" in bluetoothctl("show")
        # Turned off, the system can forget for a while who it is paired with.
        self.known = tuple(system_paired()) or (() if self.on else self.known)

    def show(self, data):
        """Tells the devices around that Hop is here with `data`, while the pairing screen is open; None to stop."""
        with self.lock:
            if self.beacon:
                self.expire.cancel()
                self.beacon.kill()
                self.beacon.wait()
                self.beacon = None
            if self.opened:
                self.opened = False
                bluetoothctl("discoverable", "off")
            self.beacon_on, self.beacon_error = False, None
            if data and self.ready:
                try:
                    self._advertise(data)
                except (OSError, ValueError) as error:
                    self.beacon_error = str(error)
                if self.beacon_error:
                    self.log(f"Bluetooth beacon: {self.beacon_error}")

    def _advertise(self, data):
        # A Deck that is not visible turns away every device its system is not paired with, before any number is shown.
        self.opened = not visible()
        # Without a terminal bluetoothctl keeps what it says to itself. It stops when Hop does: its terminal closes.
        ours, theirs = pty.openpty()
        try:
            self.beacon = subprocess.Popen([shutil.which("bluetoothctl") or "/usr/bin/bluetoothctl"], stdin=theirs, stdout=theirs,
                                           stderr=theirs, env={**clean_env(), "TERM": "dumb"}, start_new_session=True)
        except OSError:
            os.close(ours)
            raise
        finally:
            os.close(theirs)
        terminal = io.FileIO(ours, "r+")    # once closed it cannot be written, whatever takes its number
        self.expire = threading.Timer(SHOWN_SECONDS, self.show, (None,))
        self.expire.daemon = True
        self.expire.start()
        said = []
        threading.Thread(target=self._listen_to, args=(terminal, said), daemon=True).start()
        time.sleep(BEACON_SECONDS)          # it drops what it is told before it finds the Bluetooth service
        # The agent is what answers when a phone asks to pair with the system.
        manufacturer = f"manufacturer {COMPANY} " + " ".join(f"0x{byte:02x}" for byte in data)
        for line in ("agent off", "agent DisplayYesNo", "default-agent", "pairable on", "discoverable on",
                     "menu advertise", manufacturer, "name on", INTERVAL, "back", "advertise on"):
            terminal.write((line + "\n").encode())
            time.sleep(.15)
        end = time.monotonic() + ANSWER_SECONDS
        while time.monotonic() < end:
            text = "".join(said)
            if "Advertising object registered" in text:
                self.beacon_on = True
                if not visible():
                    self.log("Bluetooth: the system did not become visible")
                return
            if re.search("Failed to register|not available", text):
                break
            time.sleep(.05)
        lines = [re.sub(r"\x1b\[[0-9;?]*[A-Za-z]|[^\x20-\x7e]", "", line).strip() for line in "".join(said).splitlines()]
        self.beacon_error = " / ".join(line for line in lines if line)[-400:] or "bluetoothctl says nothing"

    def _listen_to(self, terminal, said):
        """Until it ends; reading also keeps it from filling up. Answers what the agent asks."""
        pending = ""
        try:
            while data := terminal.read(4096):
                text = data.decode(errors="replace")
                if len(said) < 200:
                    said.append(text)
                pending = re.sub(r"\x1b\[[0-9;?]*[A-Za-z]|[\x01\x02]", "", (pending + text)[-1000:])
                if number := re.search(r"Confirm passkey (\d{1,6}) \(yes/no\)", pending):
                    pending = ""
                    threading.Thread(target=self._agree, args=(terminal, number[1].zfill(6)), daemon=True).start()
                elif re.search(r"(Accept pairing|Authorize service).{0,60}\(yes/no\)|Enter (PIN|passkey)", pending):
                    pending = ""
                    terminal.write(b"no\n")      # without a number to compare it could be anybody
        except (OSError, ValueError):
            pass
        finally:
            terminal.close()

    def _agree(self, terminal, number):
        accepted = self.confirm(number)
        try:
            terminal.write(b"yes\n" if accepted else b"no\n")
        except (OSError, ValueError):
            pass
        self.log(f"Bluetooth pairing: {'accepted' if accepted else 'turned down'}")

    def start(self):
        self.stopped.clear()
        self.error = "starting"
        self.keeper = threading.Thread(target=self._keep, daemon=True)
        self.keeper.start()

    def stop(self):
        """When it returns, the channel is free for another program."""
        self.show(None)
        self.stopped.set()
        if self.process:
            self.process.terminate()
        if self.keeper:
            self.keeper.join(STOP_SECONDS)

    def _keep(self):
        while not self.stopped.is_set():
            try:
                self._listen()
            except OSError as error:
                self.error = str(error)
            self.ready = False
            if not self.stopped.is_set():
                self.log(f"Bluetooth stopped: {self.error}")
                self.stopped.wait(AGAIN_SECONDS)

    def _listen(self):
        mine, theirs = socket.socketpair()
        with mine:
            with theirs:
                process = self.process = start(theirs, "listen")
            try:
                while not self.stopped.is_set():
                    text, sock = take(mine)
                    if not text:
                        break
                    if sock:
                        threading.Thread(target=self._serve, args=(sock, bluetooth_address(text)), daemon=True).start()
                    else:
                        self.ready, self.error = True, None
                        self.log("Bluetooth ready")
            finally:
                process.terminate()
                _, problem = process.communicate(timeout=5)
                self.error = problem.strip()[-200:] or "closed"

    def _serve(self, sock, address):
        try:
            self.handle(sock, bluetooth=address)
            self.problem = None
        except Exception as error:   # whatever comes in must not stop the ones that come after
            if isinstance(error, Lost):      # it closed without a message, as a phone does to say hello
                self.problem = None
                return
            self.problem = f"{type(error).__name__}: {error}"[:200]
            self.log(f"Bluetooth connection: {self.problem}")
        finally:
            sock.close()

    def open(self, address, fixed=False):
        mine, theirs = socket.socketpair()
        with mine:
            with theirs:
                process = start(theirs, "connect", address, *(["--fixed"] if fixed else []))
            mine.settimeout(CONNECT_SECONDS)
            try:
                _, sock = take(mine)
            except OSError:
                sock = None
            finally:
                process.kill()
                _, problem = process.communicate()
        if not sock:
            raise OSError(problem.strip()[-200:] or "Bluetooth did not answer")
        return sock

    def greet(self, identity, peers, peer):
        """Whether it answers now: connects and says nothing."""
        with self.calling:
            try:
                stream = self.connect(identity, peers, peer, known=True)
            except OSError as error:
                self.problem = f"greeting: {error}"[:200]
                return False
            time.sleep(GREETING_SECONDS)
            stream.close()
            return True

    def connect(self, identity, peers, peer, known=False):
        """A TLS stream to a paired device: where it was the last time, then, unless only `known`, each device paired in the system."""
        with self.calling:
            return self._connect(identity, peers, peer, () if known else system_paired())

    def _connect(self, identity, peers, peer, others):
        item, last = peers.get(peer), OSError("no Bluetooth device")
        if not item:
            raise last
        for address in dict.fromkeys(filter(None, [item["bluetooth"], *others])):
            try:
                stream = secure(self.open(address, fixed=item["kind"] != "android"), identity, peer, item["cert"])
                peers.bluetooth_at(peer, address)
                return stream
            except OSError as error:
                last = error
        raise last
