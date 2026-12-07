#!/usr/bin/env python3
"""Watch -> PC trigger for a voice message (local test of the future Hermes integration).

Triggers (either one):
  * open ALEXA on the watch (Gadgetbridge can't do Alexa, so the watch's request becomes our trigger)
  * open the MUSIC screen and tap play/pause 6 times quickly
    (6 is even, so your music ends up playing/paused exactly as before)
Needs Gadgetbridge > Settings > Developer options > Write log files = ON (for the Alexa trigger)
and > Intent API > Allow Debug Commands = ON (for the watch buzzes).

On trigger:
  1. the watch buzzes "Hermes: listening..."
  2. this PC records the microphone for --record seconds (default 8)
  3. the recording + a JSON event are saved in watch-tools\\inbox\\ (events.jsonl)
     and, if given, POSTed to --webhook (that's where Hermes will plug in later)
  4. the watch buzzes "Hermes: sent"

How it hears the watch: Gadgetbridge on the phone logs every music-screen tap; this script reads
the phone's log live over adb (USB). Leave it running; Ctrl+C to quit.

Run:  .venv\\Scripts\\python.exe watch_trigger.py
"""
import argparse
import datetime as dt
import json
import os
import queue
import re
import subprocess
import sys
import threading
import time
import urllib.request
import wave

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from watch_ble import ADB, GB_PKG  # noqa: E402

INBOX = os.path.join(os.path.dirname(os.path.abspath(__file__)), "inbox")
EVENTS_FILE = os.path.join(INBOX, "events.jsonl")

# Gadgetbridge log lines we care about (seen on this phone/watch):
#   I HuamiSupport: got music control           <- every music-screen action
#   I HuamiSupport: Music app started / terminated
#   D ...: Evaluating event: GBDeviceEventMusicControl: event: PLAY   (only with debug logging)
#   D Huami2021ChunkedDecoder: Plaintext data 0x0011: 0102060100   <- Alexa screen opened (repeats every ~10 s)
#   D Huami2021ChunkedDecoder: Plaintext data 0x0011: 02           <- Alexa request timed out / closed
#   (the D lines need Gadgetbridge > Settings > Developer options > Write log files = ON)
RE_ALEXA = re.compile(r"Plaintext data 0x0011: (\w+)")
RE_GOT = re.compile(r"HuamiSupport.*got music control")
RE_APP = re.compile(r"HuamiSupport.*Music app (started|terminated)")
RE_KIND = re.compile(r"GBDeviceEventMusicControl: event: (\w+)")


def now_iso():
    return dt.datetime.now().astimezone().isoformat(timespec="seconds")


def watch_notify(subject, body):
    """Buzz the watch with a notification via Gadgetbridge's debug Intent API."""
    subprocess.run([ADB, "shell", "am", "broadcast", "-a", f"{GB_PKG}.command.DEBUG_SEND_NOTIFICATION",
                    "-p", GB_PKG, "--es", "sender", "Hermes", "--es", "subject", f"'{subject}'",
                    "--es", "body", f"'{body}'"], capture_output=True, text=True)


def record_wav(seconds, path, rate=16000):
    import sounddevice as sd
    frames = sd.rec(int(seconds * rate), samplerate=rate, channels=1, dtype="int16")
    sd.wait()
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(frames.tobytes())


def deliver(event, webhook):
    os.makedirs(INBOX, exist_ok=True)
    with open(EVENTS_FILE, "a", encoding="utf-8") as f:
        f.write(json.dumps(event) + "\n")
    print("EVENT " + json.dumps(event), flush=True)
    if webhook:
        try:
            req = urllib.request.Request(webhook, data=json.dumps(event).encode(),
                                         headers={"Content-Type": "application/json"}, method="POST")
            urllib.request.urlopen(req, timeout=10).read()
            print(f"  posted to {webhook}")
        except Exception as e:
            print(f"  webhook failed: {e}")


def read_logcat(q):
    """Reader thread: put (arrival_time, kind, detail) on q for each watch music-screen message."""
    proc = subprocess.Popen([ADB, "logcat", "-v", "time", "-T", "1"], stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace", bufsize=1)
    for line in proc.stdout:
        if "freeyourgadget" not in line:
            continue
        t = time.monotonic()
        if m := RE_ALEXA.search(line):
            q.put((t, "alexa_open" if m.group(1).startswith("01") else "alexa_close", m.group(1)))
        elif RE_GOT.search(line):
            q.put((t, "control", ""))
        elif m := RE_APP.search(line):
            q.put((t, f"music_app_{m.group(1)}", ""))
        elif (m := RE_KIND.search(line)) and m.group(1) != "UNKNOWN":
            q.put((t, "detail", m.group(1)))
    q.put((time.monotonic(), "eof", ""))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--taps", type=int, default=6, help="music-screen taps needed (default 6)")
    ap.add_argument("--window", type=float, default=6.0, help="...within this many seconds (default 6)")
    ap.add_argument("--record", type=float, default=8.0, help="seconds of PC microphone to record (0 = no recording)")
    ap.add_argument("--webhook", default="", help="URL to POST each event to as JSON (for Hermes later)")
    args = ap.parse_args()

    if not ADB:
        sys.exit("adb not found")
    devices = subprocess.run([ADB, "devices"], capture_output=True, text=True).stdout
    if "\tdevice" not in devices:
        sys.exit("Phone not connected over adb (plug in USB and allow debugging).")

    os.makedirs(INBOX, exist_ok=True)
    print(f"Listening. On the watch: open ALEXA, or open MUSIC and tap play/pause {args.taps}x within {args.window:.0f}s.")
    print(f"Events go to {EVENTS_FILE}. Ctrl+C to quit.\n")

    q = queue.Queue()
    threading.Thread(target=read_logcat, args=(q,), daemon=True).start()
    taps = []
    busy_until = 0.0
    last_alexa = -100.0
    fire_at = None   # set when enough taps arrived; fires unless it turns out to be a music-app open/close
    while True:
        timeout = None if fire_at is None else max(0.0, fire_at - time.monotonic())
        try:
            t, kind, detail = q.get(timeout=timeout)
        except queue.Empty:
            fire_at = None
            taps = []
            trigger(args, f"music_tap_x{args.taps}")
            busy_until = time.monotonic() + 3.0
            continue
        stamp = f"{dt.datetime.now():%H:%M:%S}"
        if kind == "eof":
            sys.exit("Lost the connection to the phone (adb).")
        if kind == "alexa_open":
            print(f"{stamp}  watch: Alexa screen opened", flush=True)
            if t >= busy_until and t - last_alexa > 12.0:   # the watch repeats this every ~10 s
                trigger(args, "alexa_button")
                busy_until = time.monotonic() + 3.0
            last_alexa = t
        elif kind == "alexa_close":
            print(f"{stamp}  watch: Alexa request ended", flush=True)
        elif kind == "control":
            if t < busy_until:
                continue
            taps = [x for x in taps if t - x <= args.window] + [t]
            print(f"{stamp}  watch: music button  ({len(taps)}/{args.taps})", flush=True)
            if len(taps) >= args.taps:
                fire_at = time.monotonic() + 0.4
        elif kind.startswith("music_app"):
            print(f"{stamp}  watch: {kind.replace('_', ' ')}", flush=True)
            if taps and t - taps[-1] < 0.5:
                taps.pop()          # that 'control' was the screen opening/closing, not a tap
            if len(taps) < args.taps:
                fire_at = None
        elif kind == "detail":
            print(f"{stamp}           ({detail.lower()})", flush=True)


def trigger(args, gesture):
    print(f"\n*** TRIGGER: {gesture} ***")
    stamp = dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    event = {"type": "watch_trigger", "gesture": gesture, "time": now_iso(), "device": "Amazfit Bip U Pro"}
    if args.record > 0:
        watch_notify("Hermes", "Listening... speak now")
        wav = os.path.join(INBOX, f"{stamp}.wav")
        print(f"Recording {args.record:.0f}s from the PC microphone...")
        record_wav(args.record, wav)
        event.update({"audio_file": wav, "audio_seconds": args.record, "audio_format": "wav 16kHz mono"})
        print("Recording saved.")
    deliver(event, args.webhook)
    watch_notify("Hermes", "Sent")
    print()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\nStopped.")
