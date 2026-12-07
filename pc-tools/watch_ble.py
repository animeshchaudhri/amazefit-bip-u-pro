"""Direct Bluetooth link from this PC to the Amazfit Bip U Pro: login with the auth key + raw accelerometer stream.

While the PC holds the connection, Gadgetbridge on the phone is told to let go of the watch (over adb),
and it is told to reconnect when we are done.
"""
import asyncio
import glob
import os
import shutil
import struct
import subprocess
import sys
import time

from bleak import BleakClient, BleakScanner
from Crypto.Cipher import AES

def load_mac():
    """The watch's Bluetooth address, from the WATCH_MAC variable or watch_mac.txt next to this file."""
    if os.environ.get("WATCH_MAC"):
        return os.environ["WATCH_MAC"].strip().upper()
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "watch_mac.txt")
    if os.path.exists(path):
        with open(path, encoding="utf-8") as fh:
            return fh.read().strip().upper()
    sys.exit("Put your watch's Bluetooth address (as Gadgetbridge shows it) in watch_mac.txt, "
             "or set WATCH_MAC.")


MAC = load_mac()
GB_PKG = "nodomain.freeyourgadget.gadgetbridge"
AUTH_UUID = "00000009-0000-3512-2118-0009af100700"
SENSOR_CTRL_UUID = "00000001-0000-3512-2118-0009af100700"
SENSOR_DATA_UUID = "00000002-0000-3512-2118-0009af100700"
ACCEL_PER_G = 4100.0
KEY_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "watch_key.txt")


def find_adb():
    found = shutil.which("adb")
    if found:
        return found
    hits = glob.glob(os.path.join(os.environ.get("LOCALAPPDATA", ""), "Microsoft", "WinGet", "Packages",
                                  "Google.PlatformTools_*", "platform-tools", "adb.exe"))
    return hits[0] if hits else None


ADB = find_adb()


def gadgetbridge(connect):
    """Ask Gadgetbridge to release (connect=False) or retake (connect=True) the watch."""
    if not ADB:
        print("(adb not found: disconnect/reconnect the watch in Gadgetbridge by hand)")
        return
    action = "BLUETOOTH_CONNECT" if connect else "BLUETOOTH_DISCONNECT"
    subprocess.run([ADB, "shell", "am", "broadcast", "-a", f"{GB_PKG}.{action}", "-p", GB_PKG,
                    "--es", "EXTRA_DEVICE_ADDRESS", MAC], capture_output=True, text=True)


def phone_bluetooth(on):
    """Turn the phone's Bluetooth on/off over adb (the phone otherwise keeps the watch's link open)."""
    if not ADB:
        print(f"(adb not found: turn phone Bluetooth {'on' if on else 'off'} by hand)")
        return
    subprocess.run([ADB, "shell", "cmd", "bluetooth_manager", "enable" if on else "disable"],
                   capture_output=True, text=True)


def release_watch():
    print("Phone: Gadgetbridge lets go of the watch, Bluetooth off for now...")
    gadgetbridge(connect=False)
    time.sleep(1)
    phone_bluetooth(False)
    time.sleep(3)


def return_watch():
    print("Phone: Bluetooth back on, Gadgetbridge reconnecting to the watch...")
    phone_bluetooth(True)
    time.sleep(3)
    gadgetbridge(connect=True)


def load_key():
    if os.path.exists(KEY_FILE):
        raw = open(KEY_FILE).read().strip()
    else:
        raw = input("Paste your watch auth key (32 hex characters, 0x optional): ").strip()
    raw = raw.lower().removeprefix("0x").strip()
    try:
        key = bytes.fromhex(raw)
    except ValueError:
        sys.exit(f"The key must be hex characters only. Fix {KEY_FILE} and try again.")
    if len(key) != 16:
        sys.exit(f"The key must be 32 hex characters (16 bytes), got {len(raw)}. Fix {KEY_FILE} and try again.")
    if not os.path.exists(KEY_FILE):
        with open(KEY_FILE, "w") as f:
            f.write(raw + "\n")
        print(f"Key saved to {KEY_FILE}")
    return key


def parse_accel(data):
    """Return a list of (x, y, z) in g from a type-0 raw sensor packet, or None for other packets."""
    if len(data) < 8 or data[0] != 0x00 or (len(data) - 2) % 6:
        return None
    return [tuple(v / ACCEL_PER_G for v in struct.unpack_from("<hhh", data, i)) for i in range(2, len(data), 6)]


class Watch:
    def __init__(self, key, on_accel):
        self.key = key
        self.on_accel = on_accel        # called with (arrival_time, [(x, y, z), ...]) from the event loop
        self.client = None
        self.auth_event = asyncio.Event()
        self.auth_ok = False
        self.last_packet = 0.0

    def _on_auth(self, _char, data: bytearray):
        data = bytes(data)
        if len(data) >= 3 and data[0] == 0x10 and (data[1] & 0x0F) == 0x02 and data[2] == 0x01:
            enc = AES.new(self.key, AES.MODE_ECB).encrypt(data[3:19])
            asyncio.get_running_loop().create_task(
                self.client.write_gatt_char(AUTH_UUID, bytes([0x83, 0x00]) + enc, response=False))
        elif len(data) >= 3 and data[0] == 0x10 and (data[1] & 0x0F) == 0x03:
            self.auth_ok = data[2] == 0x01
            self.auth_event.set()
        else:
            print(f"  auth: unexpected reply {data.hex()}")

    def _on_sensor(self, _char, data: bytearray):
        pts = parse_accel(bytes(data))
        if pts:
            self.last_packet = time.monotonic()
            self.on_accel(self.last_packet, pts)

    async def connect(self, timeout=20.0):
        print("Looking for the watch over Bluetooth...")
        device = await BleakScanner.find_device_by_address(MAC, timeout=timeout)
        if device is None:
            raise RuntimeError("Watch not found. Is it near the PC, and did Gadgetbridge let go of it?")
        self.client = BleakClient(device, timeout=timeout)
        await self.client.connect()
        print("Connected. Logging in with the auth key...")
        await self.client.start_notify(AUTH_UUID, self._on_auth)
        await self.client.write_gatt_char(AUTH_UUID, bytes([0x82, 0x00, 0x02, 0x01, 0x00]), response=False)
        try:
            await asyncio.wait_for(self.auth_event.wait(), 10)
        except asyncio.TimeoutError:
            raise RuntimeError("The watch did not answer the login.")
        if not self.auth_ok:
            raise RuntimeError("The watch rejected the auth key. Check watch_key.txt.")
        print("Logged in.")

    async def start_stream(self):
        await self.client.start_notify(SENSOR_DATA_UUID, self._on_sensor)
        for payload in ("010319", "010300000019", "02"):
            await self.client.write_gatt_char(SENSOR_CTRL_UUID, bytes.fromhex(payload), response=False)
            await asyncio.sleep(0.1)

    async def stop_stream(self):
        try:
            await self.client.write_gatt_char(SENSOR_CTRL_UUID, b"\x03", response=False)
        except Exception:
            pass

    async def close(self):
        if self.client and self.client.is_connected:
            await self.stop_stream()
            await self.client.disconnect()


async def _test(seconds=6.0):
    key = load_key()
    arrivals = []

    def on_accel(t, pts):
        arrivals.append((t, len(pts), pts[-1]))

    release_watch()
    watch = Watch(key, on_accel)
    try:
        await watch.connect()
        await watch.start_stream()
        print(f"Streaming for {seconds:.0f} s...")
        await asyncio.sleep(seconds)
    finally:
        try:
            await watch.close()
        finally:
            return_watch()

    prev = None
    for t, n, (x, y, z) in arrivals:
        gap = f"{(t - prev) * 1000:5.0f} ms" if prev else "    -   "
        prev = t
        print(f"+{gap}  {n:2d} samples  x={x:+.2f} y={y:+.2f} z={z:+.2f}")
    if arrivals:
        span = arrivals[-1][0] - arrivals[0][0]
        total = sum(n for _, n, _ in arrivals)
        print(f"{len(arrivals)} packets, {total} samples in {span:.1f} s")
    else:
        print("No accelerometer packets arrived.")


if __name__ == "__main__":
    asyncio.run(_test())
