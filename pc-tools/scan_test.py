"""Diagnostics: release the watch from Gadgetbridge, then list nearby Bluetooth LE devices."""
import asyncio
import subprocess
import sys

from bleak import BleakScanner

sys.path.insert(0, __import__("os").path.dirname(__file__))
from watch_ble import ADB, MAC, gadgetbridge  # noqa: E402


async def main():
    gadgetbridge(connect=False)
    await asyncio.sleep(2)
    if ADB:
        out = subprocess.run([ADB, "shell", "dumpsys", "bluetooth_manager"], capture_output=True, text=True).stdout
        hits = [l.strip() for l in out.splitlines() if MAC.lower() in l.lower() or MAC in l]
        print("Phone Bluetooth state lines mentioning the watch:")
        for l in hits[:15]:
            print("   ", l)
    print("Scanning 12 s...")
    found = await BleakScanner.discover(timeout=12.0, return_adv=True)
    for addr, (dev, adv) in sorted(found.items(), key=lambda kv: -kv[1][1].rssi):
        mark = "  <== WATCH" if addr.upper() == MAC else ""
        print(f"{addr}  rssi={adv.rssi:4d}  name={adv.local_name or dev.name}{mark}")
    gadgetbridge(connect=True)


asyncio.run(main())
