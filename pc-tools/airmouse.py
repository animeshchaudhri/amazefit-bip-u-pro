#!/usr/bin/env python3
"""Tilt air mouse for an Amazfit Bip U Pro, connected straight to this PC over Bluetooth.

While it runs, the phone's Bluetooth is switched off (over adb) so the PC can take the watch;
on exit it is switched back on and Gadgetbridge reconnects to the watch.

Controls:
  tilt wrist          move the cursor, joystick style (more tilt = faster)
  quick wrist flick   left click (turn off with --no-click)
  F8                  pause / resume
  F10 or Ctrl+C       quit

Run:  .venv\\Scripts\\python.exe airmouse.py
      add --recal to redo calibration, --monitor to only print sensor values
"""
import argparse
import asyncio
import ctypes
import json
import math
import os
import sys
import time
import winsound

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from watch_ble import Watch, load_key, release_watch, return_watch  # noqa: E402

CALIB_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "airmouse_calibration.json")

_restored = False


def restore_phone_once():
    """Give the watch back to the phone exactly once (normal exit, Ctrl+C, or closing the window)."""
    global _restored
    if not _restored:
        _restored = True
        return_watch()


@ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_uint)
def _console_handler(ctrl_type):
    if ctrl_type in (2, 5, 6):   # window closed, log off, shut down: Windows allows ~5 s for cleanup
        restore_phone_once()
        return True
    return False


ctypes.windll.kernel32.SetConsoleCtrlHandler(_console_handler, True)
VK_F8, VK_F10 = 0x77, 0x79
MOUSEEVENTF_MOVE, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP = 0x0001, 0x0002, 0x0004
user32 = ctypes.windll.user32


def sub(a, b): return tuple(x - y for x, y in zip(a, b))
def dot(a, b): return sum(x * y for x, y in zip(a, b))
def norm(a): return math.sqrt(dot(a, a))
def scale(a, s): return tuple(x * s for x in a)


class Samples:
    """Accelerometer packets from the watch, in arrival order."""

    def __init__(self):
        self.pending = []     # (arrival_time, [(x, y, z), ...]) not yet used by the mouse loop
        self.history = []     # (arrival_time, (x, y, z)) for calibration

    def add(self, t, pts):
        self.pending.append((t, pts))
        self.history.extend((t, p) for p in pts)
        del self.history[:-2000]

    def take(self):
        out, self.pending = self.pending, []
        return out

    def mean_since(self, t0):
        pts = [p for t, p in self.history if t >= t0]
        return tuple(sum(c) / len(pts) for c in zip(*pts)) if pts else None


async def calibrate(samples):
    async def phase(prompt):
        print(f"\n>>> {prompt}")
        for n in (3, 2, 1):
            winsound.Beep(660, 120)
            print(f"    {n}...", end="", flush=True)
            await asyncio.sleep(0.9)
        winsound.Beep(990, 250)
        print(" hold it", flush=True)
        t_collect = time.monotonic() + 0.7   # the watch delivers data ~0.4 s late
        await asyncio.sleep(2.2)
        g = samples.mean_since(t_collect)
        if g is None:
            raise RuntimeError("No sensor data during calibration.")
        return g

    print("\nCalibration: three poses, about 4 seconds each. Follow the beeps.")
    g0 = await phase("Hold your hand in a comfortable NEUTRAL pointing pose")
    gr = await phase("Now TILT/ROLL your wrist to point RIGHT (20-30 degrees) and hold")
    gu = await phase("Back to neutral, then TILT your hand to point UP (20-30 degrees) and hold")

    r, u = sub(gr, g0), sub(gu, g0)
    if norm(r) < 0.12 or norm(u) < 0.12:
        raise RuntimeError("The tilts were too small to tell apart. Run again with --recal and tilt further.")
    r_hat = scale(r, 1 / norm(r))
    u = sub(u, scale(r_hat, dot(u, r_hat)))   # keep 'up' independent of 'right'
    if norm(u) < 0.08:
        raise RuntimeError("RIGHT and UP looked the same. Run again with --recal and tilt in clearly different directions.")
    calib = {"g0": g0, "right": r_hat, "right_mag": norm(r), "up": scale(u, 1 / norm(u)), "up_mag": norm(u)}
    with open(CALIB_FILE, "w") as f:
        json.dump(calib, f, indent=2)
    print(f"\nCalibration saved to {CALIB_FILE}")
    return calib


def response(x, deadzone, gain, expo):
    """Normalised tilt (1.0 = your calibrated tilt) -> cursor speed in px/s."""
    a = abs(x)
    if a <= deadzone:
        return 0.0
    a = min((a - deadzone) / (1 - deadzone), 2.0)
    return math.copysign(gain * a ** expo, x)


def key_pressed(vk):
    return bool(user32.GetAsyncKeyState(vk) & 0x0001)


def max_jerk(pts):
    return max((norm(sub(b, a)) for a, b in zip(pts, pts[1:])), default=0.0)


async def run_monitor(samples, seconds):
    print("Monitor mode: tilt the watch and watch the numbers (Ctrl+C to stop).")
    t_end = time.monotonic() + seconds if seconds else None
    prev = None
    while t_end is None or time.monotonic() < t_end:
        for t, pts in samples.take():
            gap = f"{(t - prev) * 1000:4.0f} ms" if prev else "   -   "
            prev = t
            x, y, z = pts[-1]
            print(f"+{gap}  {len(pts):2d} samples  x={x:+.2f} y={y:+.2f} z={z:+.2f} g  max jerk={max_jerk(pts):.2f}")
        await asyncio.sleep(0.02)


async def run_mouse(watch, samples, calib, args):
    g0, r_hat, u_hat = tuple(calib["g0"]), tuple(calib["right"]), tuple(calib["up"])
    r_mag, u_mag = calib["right_mag"], calib["up_mag"]
    print("\nAir mouse ON.  Tilt to move" + ("" if args.no_click else ", quick flick = click")
          + ".  F8 = pause/resume, F10 or Ctrl+C = quit.")
    winsound.Beep(880, 150); winsound.Beep(1320, 200)
    key_pressed(VK_F8); key_pressed(VK_F10)   # clear stale presses

    target = (0.0, 0.0)
    vel, frac = [0.0, 0.0], [0.0, 0.0]
    paused, freeze_until, last_click = False, 0.0, 0.0
    last_restart = time.monotonic()
    t_end = time.monotonic() + args.seconds if args.seconds else None
    prev = time.monotonic()
    tau = 0.12   # velocity smoothing, seconds

    while t_end is None or time.monotonic() < t_end:
        now = time.monotonic()
        dt, prev = now - prev, now
        if key_pressed(VK_F10):
            break
        if key_pressed(VK_F8):
            paused = not paused
            print("Paused (F8 to resume)" if paused else "Resumed")

        for _t, pts in samples.take():
            if not args.no_click and max_jerk(pts) > args.flick:
                if not paused and now - last_click > 0.8:
                    user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
                    user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
                    last_click = now
                    print("click")
                freeze_until, target = now + 0.5, (0.0, 0.0)
                continue
            n = min(3, len(pts))
            g = tuple(sum(c) / n for c in zip(*pts[-n:]))
            d = sub(g, g0)
            target = (response(dot(d, r_hat) / r_mag, args.deadzone, args.speed, args.expo),
                      -response(dot(d, u_hat) / u_mag, args.deadzone, args.speed, args.expo))

        if now - watch.last_packet > 3.0 and now - last_restart > 5.0:
            print("Sensor stream went quiet, restarting it...")
            await watch.start_stream()
            last_restart, target = now, (0.0, 0.0)

        if paused or now < freeze_until:
            vel = [0.0, 0.0]
        else:
            a = 1 - math.exp(-dt / tau)
            for i in (0, 1):
                vel[i] += (target[i] - vel[i]) * a
                frac[i] += vel[i] * dt
            mx, my = int(frac[0]), int(frac[1])
            if mx or my:
                user32.mouse_event(MOUSEEVENTF_MOVE, mx, my, 0, 0)
                frac[0] -= mx
                frac[1] -= my
        await asyncio.sleep(0.008)


async def amain(args):
    key = load_key()
    samples = Samples()
    watch = Watch(key, samples.add)
    release_watch()
    try:
        await watch.connect()
        await watch.start_stream()
        t0 = time.monotonic()
        while watch.last_packet == 0.0:
            if time.monotonic() - t0 > 8:
                raise RuntimeError("Connected, but no motion data arrived.")
            await asyncio.sleep(0.1)
        print("Motion data is flowing.")
        if args.monitor:
            await run_monitor(samples, args.seconds)
            return
        calib = None
        if not args.recal and os.path.exists(CALIB_FILE):
            with open(CALIB_FILE) as f:
                calib = json.load(f)
            print("Using saved calibration (run with --recal to redo it).")
        if calib is None:
            calib = await calibrate(samples)
        await run_mouse(watch, samples, calib, args)
    finally:
        print("\nShutting down...")
        try:
            await watch.close()
        except Exception as e:
            print(f"(watch close: {e})")
        restore_phone_once()
        print("Done. The watch is back on your phone.")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--monitor", action="store_true", help="only print sensor values, don't move the mouse")
    ap.add_argument("--recal", action="store_true", help="redo the calibration")
    ap.add_argument("--speed", type=float, default=900, help="cursor speed in px/s at your calibrated tilt (default 900)")
    ap.add_argument("--deadzone", type=float, default=0.25, help="ignore tilts below this share of your calibrated tilt (default 0.25)")
    ap.add_argument("--expo", type=float, default=1.6, help="response curve; higher = finer control near centre (default 1.6)")
    ap.add_argument("--no-click", action="store_true", help="turn off flick-to-click")
    ap.add_argument("--flick", type=float, default=0.7, help="how sharp a flick must be to click, in g (default 0.7)")
    ap.add_argument("--seconds", type=float, default=0, help="quit automatically after this many seconds (0 = never)")
    args = ap.parse_args()
    try:
        asyncio.run(amain(args))
    except KeyboardInterrupt:
        pass
    except RuntimeError as e:
        sys.exit(f"Error: {e}")


if __name__ == "__main__":
    main()
