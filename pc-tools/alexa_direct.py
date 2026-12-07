"""Experiment: run the watch's Alexa voice channel straight from this PC (phone Bluetooth off meanwhile).

Logs exact arrival times of every assistant message so we can see whether audio streams live.
"""
import asyncio
import os
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from watch_ble import Watch, load_key, release_watch, return_watch  # noqa: E402
from watch_voice import Session, write_ogg_opus, INBOX  # noqa: E402

CH_WRITE = "00000016-0000-3512-2118-0009af100700"
CH_READ = "00000017-0000-3512-2118-0009af100700"
ENDPOINT = 0x0011


class Chunked:
    def __init__(self, watch, on_message):
        self.watch = watch
        self.on_message = on_message
        self.partial = {}
        self.handle = 0x40
        self.t0 = time.monotonic()

    def stamp(self):
        return f"+{time.monotonic() - self.t0:6.2f}s"

    def on_notify(self, _c, data: bytearray):
        data = bytes(data)
        if data[0] == 0x04:
            print(f"{self.stamp()}  watch ack {data.hex()}")
            return
        if data[0] != 0x03:
            print(f"{self.stamp()}  other {data.hex()}")
            return
        flags, handle, count = data[1], data[2], data[3]
        if flags & 0x01:
            length, ep = struct.unpack_from("<IH", data, 4)
            self.partial[handle] = [ep, length, data[10:]]
        elif handle in self.partial:
            self.partial[handle][2] += data[4:]
        if flags & 0x04:
            # Zepp's classic (10-byte header) transport receipt: 04 <handle> <status 01=ok> <chunk index>
            # (Gadgetbridge sends the Zepp OS 5-byte form 04 00 <handle> 01 00, which this watch misreads)
            ack = bytes([0x04, handle, 0x01, count]) if SHORT_ACK else bytes([0x04, 0x00, handle, 0x01, 0x00])
            targets = {"16": [CH_WRITE], "17": [CH_READ], "both": [CH_WRITE, CH_READ]}[ACK_TO]
            for t in targets:
                asyncio.get_running_loop().create_task(self.watch.client.write_gatt_char(t, ack, response=False))
            print(f"{self.stamp()}  -> receipt {ack.hex()} to {'/'.join(x[6:8] for x in targets)} for handle {handle:02x}", flush=True)
        if flags & 0x02 and handle in self.partial:
            ep, _length, payload = self.partial.pop(handle)
            self.on_message(ep, payload)

    async def send(self, payload: bytes, flags=0x07):
        self.handle = 0x40 if self.handle >= 0x7E else self.handle + 1
        msg = bytes([0x03, flags, self.handle, 0x00]) + struct.pack("<IH", len(payload), ENDPOINT) + payload
        await self.watch.client.write_gatt_char(CH_WRITE, msg, response=False)


_fast_request = None


def conn_params(watch):
    try:
        p = watch.client._backend._requester.get_connection_parameters()
        return f"interval={p.connection_interval * 1.25:.1f}ms latency={p.connection_latency} timeout={p.link_timeout * 10}ms"
    except Exception as e:
        return f"(n/a: {e})"


def request_fast(watch):
    """Ask Windows for a throughput-optimised (short-interval) link to the watch."""
    global _fast_request
    from winrt.windows.devices.bluetooth import BluetoothLEPreferredConnectionParameters as P
    dev = watch.client._backend._requester
    _fast_request = dev.request_preferred_connection_parameters(P.throughput_optimized)
    return _fast_request.status


async def main():
    key = load_key()
    release_watch()
    watch = Watch(key, lambda t, p: None)
    sess = {"s": None}
    state = {"attempt": 0}
    try:
        await watch.connect()
        ch = None

        def on_message(ep, payload):
            cmd = payload[0] if payload else -1
            print(f"{ch.stamp()}  ep=0x{ep:04x} cmd=0x{cmd:02x} len={len(payload)} {payload[:12].hex()}", flush=True)
            if ep != ENDPOINT:
                return
            if cmd == 0x01:
                sess["s"] = Session()
                if FAST:
                    request_fast(watch)
                plan = PLANS[state["attempt"] % len(PLANS)]
                state["attempt"] += 1

                async def ack():
                    await asyncio.sleep(plan.get("delay", 0.7))
                    for pre in plan.get("before", []):
                        await ch.send(bytes.fromhex(pre))
                    await ch.send(bytes.fromhex(plan.get("ack", "0300")), flags=plan.get("flags", 0x07))
                    if plan.get("ack_twice"):
                        await ch.send(bytes.fromhex(plan.get("ack", "0300")), flags=plan.get("flags", 0x07))
                    state["ack_t"] = time.monotonic()
                    state["first_voice"] = None
                    print(f"{ch.stamp()}  -> START_ACK sent  (attempt {state['attempt']}: {plan['name']})", flush=True)
                    for extra in plan.get("after", []):
                        await asyncio.sleep(0.3)
                        await ch.send(bytes.fromhex(extra))
                        print(f"{ch.stamp()}  -> extra {extra} sent", flush=True)
                    state["candidate"] = plan["name"]
                asyncio.get_running_loop().create_task(ack())
            elif cmd == 0x05 and sess["s"]:
                sess["s"].add_voice(payload)
                if state.get("first_voice") is None and state.get("ack_t"):
                    state["first_voice"] = delay = time.monotonic() - state["ack_t"]
                    verdict = "LIVE STREAMING!" if delay < 2.0 else "same old 5 s burst"
                    print(f"{ch.stamp()}  >>> first audio {delay:.2f}s after ACK with candidate "
                          f"'{state.get('candidate')}': {verdict}", flush=True)
            elif cmd == 0x0C:
                asyncio.get_running_loop().create_task(ch.send(b"\x0d"))
                print(f"{ch.stamp()}  -> got 0C, answered 0D", flush=True)
            elif cmd == 0x02 and sess["s"]:
                s = sess["s"]
                sess["s"] = None
                asyncio.get_running_loop().create_task(ch.send(b"\x09" + b"Got it (PC test)" + b"\x00"))
                if s.frames:
                    path = os.path.join(INBOX, time.strftime("direct-%Y%m%d-%H%M%S.ogg"))
                    secs = write_ogg_opus(s.frames, path)
                    with open(path.replace(".ogg", ".opusframes"), "wb") as fh:
                        for f in s.frames:
                            fh.write(struct.pack("<H", len(f)) + f)
                    print(f"saved {secs:.1f}s of audio -> {path}", flush=True)

        ch = Chunked(watch, on_message)
        await watch.client.start_notify(CH_READ, ch.on_notify)
        print(f"\nREADY: open Alexa on the watch and talk; repeat each time it errors ({SECONDS} s).\n", flush=True)
        await asyncio.sleep(SECONDS)
    finally:
        try:
            await watch.close()
        finally:
            return_watch()


FAST = "--no-fast" not in sys.argv
# one plan per Alexa attempt (round 1 already ruled out extra 04/07/0c/0d/0e/0401 messages)
EN = "en-AU".encode().hex() + "00"
PLANS = [
    {"name": "0d 'listening ack' (Bip 6 style) after ACK", "after": ["0d"]},
    {"name": "06 'triggered' right after ACK", "after": ["06"]},
    {"name": "language+caps setup before ACK", "before": ["20", "10", "12" + EN]},
    {"name": "ACK without needs-ack flag", "flags": 0x03},
    {"name": "ACK 03 00 00", "ack": "030000"},
    {"name": "early ACK (0.1 s)", "delay": 0.1},
    {"name": "ACK sent twice", "ack_twice": True},
    {"name": "0b 'voice more' after ACK", "after": ["0b"]},
]
SECONDS = 150
# where to send the chunked-transport receipt (ack) for watch messages that ask for one
ACK_TO = sys.argv[sys.argv.index("--ack-to") + 1] if "--ack-to" in sys.argv else "16"
SHORT_ACK = "--long-ack" not in sys.argv
if "--plain" in sys.argv:   # just the normal START_ACK, nothing extra
    PLANS = [{"name": "plain START_ACK"}]
if "--seconds" in sys.argv:
    SECONDS = float(sys.argv[sys.argv.index("--seconds") + 1])
asyncio.run(main())
