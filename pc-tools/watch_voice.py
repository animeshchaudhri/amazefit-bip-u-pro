#!/usr/bin/env python3
"""Talk to Hermes through the WATCH's microphone (via its Alexa screen), with the phone keeping the watch.

Runs in two places with the same code:
  * on the phone, in Termux (no PC needed): reads Gadgetbridge's log with `logcat` and writes to the
    watch with `am broadcast`. One-time setup: adb shell pm grant com.termux android.permission.READ_LOGS
  * on a PC with the phone on USB: the same commands go through adb.

Flow (Amazfit Bip U Pro + Gadgetbridge):
  1. you open Alexa on the watch -> watch sends START on its assistant channel (0x0011)
  2. we send the transport receipt (classic 4-byte form: 04 <handle> 01 <index>) and START_ACK (03 00)
     through Gadgetbridge's BLE Intent API  -> the watch shows "listening" and streams Opus audio live
  3. when you stop talking the watch shows "thinking" -> we save the audio (inbox/*.ogg), POST it to
     Hermes (--webhook, see HERMES_SETUP.md) and show Hermes' reply on the watch (09 <text> 00)

Why the receipt matters: Gadgetbridge acks with the Zepp OS 5-byte form (04 00 <handle> 01 00), which
this older watch misreads, so without our 4-byte receipt it stalls 5 s and then shows "network error".

Needs in Gadgetbridge: Developer options > Write log files ON (debug lines in logcat), Intent API >
Allow Debug Commands ON, device Developer settings > BLE Intent API read/write ON.
"""
import argparse
import base64
import datetime as dt
import json
import os
import queue
import re
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
INBOX = os.path.join(HERE, "inbox")
EVENTS_FILE = os.path.join(INBOX, "events.jsonl")
CONFIG_FILE = os.path.join(HERE, "bridge_config.json")
GB_PKG = "nodomain.freeyourgadget.gadgetbridge"
ON_PHONE = os.path.exists("/system/bin/app_process") or "com.termux" in os.environ.get("PREFIX", "")
if ON_PHONE:
    ADB = None
    MAC = (os.environ.get("WATCH_MAC") or open(os.path.join(HERE, "watch_mac.txt")).read()).strip().upper()
else:
    sys.path.insert(0, HERE)
    from watch_ble import ADB, MAC  # noqa: E402
CH_WRITE = "00000016-0000-3512-2118-0009af100700"
CH_READ = "00000017-0000-3512-2118-0009af100700"
ENDPOINT = 0x0011
CMD_START, CMD_END, CMD_VOICE, CMD_TRIGGERED, CMD_ASR_TEXT, CMD_REPLY = 0x01, 0x02, 0x05, 0x06, 0x07, 0x09

RE_RAW = re.compile(r"onCharacteristicChanged: 00000017-0000-3512-2118-0009af100700 <@ ([0-9A-Fa-f]+)")
RE_PAYLOAD = re.compile(r"Plaintext data 0x0011: ([0-9A-Fa-f]+)")


def log(msg):
    print(f"{dt.datetime.now():%H:%M:%S.%f}"[:-3] + "  " + msg, flush=True)


def phone_shell(args):
    """A command that runs on the phone: directly in Termux, or through adb from a PC."""
    return list(args) if ON_PHONE else [ADB, "shell", *args]


# ---------------------------------------------------------------- phone -> watch (ordered writer thread)
_writes = queue.Queue()


def _writer():
    while True:
        uuid, hexdata = _writes.get()
        r = subprocess.run(phone_shell(["am", "broadcast", "-a", f"{GB_PKG}.ble_api.commands.CHARACTERISTIC_WRITE",
                                        "-p", GB_PKG, "--es", "EXTRA_DEVICE_ADDRESS", MAC,
                                        "--es", "EXTRA_CHARACTERISTIC_UUID", uuid, "--es", "EXTRA_PAYLOAD", hexdata]),
                           capture_output=True, text=True)
        if r.returncode != 0 or "Error" in (r.stdout + r.stderr):
            log(f"write to watch failed: {(r.stdout + r.stderr).strip()[:200]}")


threading.Thread(target=_writer, daemon=True).start()
_handle = 0xC0


def send_raw(data: bytes, uuid=CH_WRITE):
    _writes.put((uuid, data.hex()))


def send_msg(payload: bytes, max_chunk=60):
    """Wrap payload in the classic chunked format (endpoint 0x0011) and queue it for the watch."""
    global _handle
    _handle = 0xC0 if _handle >= 0xFE else _handle + 1
    remaining, count = payload, 0
    while True:
        header_len = 10 if count == 0 else 4
        part, remaining = remaining[:max_chunk - header_len], remaining[max_chunk - header_len:]
        flags = (0x01 if count == 0 else 0) | (0x02 if not remaining else 0)
        head = bytes([0x03, flags, _handle, count])
        if count == 0:
            head += struct.pack("<IH", len(payload), ENDPOINT)
        send_raw(head + part)
        count += 1
        if not remaining:
            break


def reply_text(text):
    send_msg(bytes([CMD_REPLY]) + text.encode("utf-8")[:300] + b"\x00")


def show_transcript(text):
    send_msg(bytes([CMD_ASR_TEXT, 0x01]) + text.encode("utf-8")[:50] + b"\x00")


# ---------------------------------------------------------------- Ogg Opus writer + decoder
def _crc_table():
    t = []
    for i in range(256):
        r = i << 24
        for _ in range(8):
            r = ((r << 1) ^ 0x04C11DB7) if r & 0x80000000 else (r << 1)
        t.append(r & 0xFFFFFFFF)
    return t


_CRC = _crc_table()


def _ogg_crc(data):
    crc = 0
    for b in data:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ _CRC[((crc >> 24) & 0xFF) ^ b]
    return crc


def _ogg_page(packet, granule, seq, serial, flags):
    segs, n = [], len(packet)
    while n >= 255:
        segs.append(255)
        n -= 255
    segs.append(n)
    header = struct.pack("<4sBBqIIIB", b"OggS", 0, flags, granule, serial, seq, 0, len(segs)) + bytes(segs)
    page = bytearray(header + packet)
    struct.pack_into("<I", page, 22, _ogg_crc(page))
    return bytes(page)


def opus_frame_samples48k(frame):
    toc = frame[0]
    config = toc >> 3
    if config < 12:
        ms = (10, 20, 40, 60)[config % 4]
    elif config < 16:
        ms = (10, 20)[config % 2]
    else:
        ms = (2.5, 5, 10, 20)[config % 4]
    code = toc & 3
    n = 1 if code == 0 else 2 if code in (1, 2) else (frame[1] & 0x3F if len(frame) > 1 else 1)
    return int(48 * ms * n)


def write_ogg_opus(frames, path, input_rate=16000):
    serial = int(time.time()) & 0x7FFFFFFF
    head = b"OpusHead" + struct.pack("<BBHIhB", 1, 1, 312, input_rate, 0, 0)
    vendor = b"watch_voice"
    tags = b"OpusTags" + struct.pack("<I", len(vendor)) + vendor + struct.pack("<I", 0)
    out = [_ogg_page(head, 0, 0, serial, 0x02), _ogg_page(tags, 0, 1, serial, 0)]
    granule = 0
    for i, f in enumerate(frames):
        granule += opus_frame_samples48k(f)
        out.append(_ogg_page(f, granule, i + 2, serial, 0x04 if i == len(frames) - 1 else 0))
    with open(path, "wb") as fh:
        fh.write(b"".join(out))
    return granule / 48000.0


def write_wav(frames, path):
    if ON_PHONE:
        return False                     # no Opus decoder in Termux; the server gets the .ogg instead
    try:
        from opus_tools import decode_to_pcm, save_wav
        save_wav(decode_to_pcm(frames), path)
        return True
    except Exception as e:
        log(f"(wav decode skipped: {e})")
        return False


# ---------------------------------------------------------------- watch -> phone (logcat)
def read_logcat(q):
    """Follow Gadgetbridge's log lines; if the stream drops (USB hiccup / logcat killed), restart it."""
    first = True
    while True:
        if not first and not ON_PHONE:
            subprocess.run([ADB, "wait-for-device"], capture_output=True)
            log("phone reconnected, listening again")
        first = False
        cmd = ["logcat", "-v", "time", "-T", "1"] if ON_PHONE else [ADB, "logcat", "-v", "time", "-T", "1"]
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace", bufsize=1)
        for line in proc.stdout:
            if "freeyourgadget" not in line:
                continue
            if m := RE_RAW.search(line):
                q.put(("raw", bytes.fromhex(m.group(1))))
            elif m := RE_PAYLOAD.search(line):
                q.put(("msg", bytes.fromhex(m.group(1))))
        log("lost the log stream, restarting it..." if ON_PHONE
            else "lost the phone's log stream (USB/adb dropped), reconnecting...")
        time.sleep(2)


class Session:
    def __init__(self):
        self.started = time.monotonic()
        self.last_voice = None
        self.buf = b""
        self.frames = []
        self.packets = 0
        self.replied = False

    def add_voice(self, payload):
        self.packets += 1
        self.last_voice = time.monotonic()
        self.buf += payload[5:]
        while self.buf and len(self.buf) >= 1 + self.buf[0]:
            n = self.buf[0]
            if n:
                self.frames.append(self.buf[1:1 + n])
            self.buf = self.buf[1 + n:]


def deliver(event, args):
    """Log the event and POST it to Hermes. Returns the text to show on the watch (or None)."""
    os.makedirs(INBOX, exist_ok=True)
    slim = {k: v for k, v in event.items() if not k.endswith("_base64")}
    with open(EVENTS_FILE, "a", encoding="utf-8") as f:
        f.write(json.dumps(slim) + "\n")
    log("EVENT " + json.dumps(slim))
    if not args.webhook:
        return None
    headers = {"Content-Type": "application/json"}
    if args.token:
        headers["Authorization"] = f"Bearer {args.token}"
    try:
        req = urllib.request.Request(args.webhook, data=json.dumps(event).encode(), headers=headers, method="POST")
        body = urllib.request.urlopen(req, timeout=args.timeout).read().decode("utf-8", "replace")
        log(f"Hermes answered: {body[:300]}")
        try:
            return json.loads(body).get("reply")
        except Exception:
            return None
    except urllib.error.HTTPError as e:
        log(f"Hermes said HTTP {e.code}")
        return "Hermes: wrong token" if e.code in (401, 403) else f"Hermes error {e.code}"
    except Exception as e:
        log(f"Hermes unreachable: {e}")
        return "Hermes unreachable - saved on phone" if ON_PHONE else "Hermes unreachable - saved on PC"


def finish(sess, reason, args):
    stamp = dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    secs = len(sess.frames) * 0.02
    log(f"recording done ({reason}): {sess.packets} packets, {secs:.1f} s")
    if not sess.frames:
        reply_text("I didn't hear anything")
        return
    os.makedirs(INBOX, exist_ok=True)
    ogg = os.path.join(INBOX, f"watch-{stamp}.ogg")
    wav = ogg[:-4] + ".wav"
    seconds = write_ogg_opus(sess.frames, ogg)
    event = {"type": "watch_voice", "trigger": "alexa_button",
             "time": dt.datetime.now().astimezone().isoformat(timespec="seconds"),
             "device": "Amazfit Bip U Pro", "bridge": "phone" if ON_PHONE else "pc", "end_reason": reason,
             "audio_file": ogg, "audio_seconds": round(seconds, 2), "audio_format": "ogg/opus 16kHz mono"}
    with open(ogg, "rb") as fh:
        event["audio_ogg_base64"] = base64.b64encode(fh.read()).decode()
    if write_wav(sess.frames, wav):
        event["audio_wav"] = wav
        if args.embed_audio:
            with open(wav, "rb") as fh:
                event["audio_wav_base64"] = base64.b64encode(fh.read()).decode()
    answer = deliver(event, args)
    reply_text(answer or args.reply.format(seconds=seconds))
    sess.replied = True


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--reply", default="Got it ({seconds:.0f}s) - sent to Hermes",
                    help="reply text shown on the watch ({seconds} = recording length)")
    ap.add_argument("--webhook", default=None,
                    help="Hermes URL to POST each voice message to; its JSON {'reply': ...} is shown on the watch "
                         "(default: 'webhook' in bridge_config.json)")
    ap.add_argument("--token", default=None, help="sent as 'Authorization: Bearer <token>' (default: 'token' in bridge_config.json)")
    ap.add_argument("--timeout", type=float, default=22, help="seconds to wait for Hermes' answer (the watch gives up at ~30)")
    ap.add_argument("--embed-audio", action="store_true",
                    help="PC only: also include a decoded WAV (audio_wav_base64); the .ogg is always included")
    ap.add_argument("--silence", type=float, default=1.2, help="seconds without audio that end a recording")
    ap.add_argument("--max-seconds", type=float, default=25, help="stop listening after this long")
    ap.add_argument("--ack-delay", type=float, default=0.7, help="seconds before START_ACK")
    args = ap.parse_args()
    cfg = {}
    if os.path.exists(CONFIG_FILE):
        with open(CONFIG_FILE, encoding="utf-8") as fh:
            cfg = json.load(fh)
    args.webhook = cfg.get("webhook", "") if args.webhook is None else args.webhook
    args.token = cfg.get("token", "") if args.token is None else args.token
    log(f"running on the {'phone (Termux)' if ON_PHONE else 'PC (adb)'}; Hermes: {args.webhook or 'not set (local only)'}")

    q = queue.Queue()
    threading.Thread(target=read_logcat, args=(q,), daemon=True).start()
    log("Ready. Open ALEXA on the watch and talk. Ctrl+C to quit.")
    sess = None
    while True:
        try:
            kind, data = q.get(timeout=0.2)
        except queue.Empty:
            kind, data = "tick", b""
        now = time.monotonic()
        if kind == "raw" and data and data[0] == 0x03 and len(data) >= 4 and data[1] & 0x04:
            receipt = bytes([0x04, data[2], 0x01, data[3]])         # classic transport receipt
            send_raw(receipt, CH_READ)                              # same channel Gadgetbridge acks on
            send_raw(receipt, CH_WRITE)
        elif kind == "msg" and data:
            cmd = data[0]
            if cmd == CMD_START:
                log("watch: START -> receipt + START_ACK")
                sess = Session()
                time.sleep(args.ack_delay)
                send_msg(bytes([0x03, 0x00]))
            elif cmd == CMD_VOICE and sess:
                if sess.packets == 0:
                    log(f"watch: audio streaming ({now - sess.started:.1f}s after START)")
                sess.add_voice(data)
            elif cmd == CMD_END:
                log("watch: END")
                if sess and not sess.replied and sess.frames:
                    finish(sess, "watch_end", args)
                sess = None
            else:
                log(f"watch: 0x{cmd:02x} {data[:16].hex()}")
        if sess and not sess.replied and sess.frames:
            if now - sess.last_voice > args.silence:
                send_msg(bytes([CMD_TRIGGERED]))     # make sure it's in "thinking"
                finish(sess, "silence", args)
            elif now - sess.started > args.max_seconds:
                send_msg(bytes([CMD_TRIGGERED]))
                finish(sess, "max_seconds", args)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\nStopped.")
