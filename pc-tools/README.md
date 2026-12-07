# PC tools

Python scripts from the research, for a Windows PC with the phone connected over USB. The Android app does everything most people need, so these are for poking at the watch yourself.

## Setup

```
python -m venv .venv
.venv\Scripts\pip install -r requirements.txt
```

Put the watch's Bluetooth address in `watch_mac.txt` (or set `WATCH_MAC`). Scripts that log in to the watch directly also need the auth key in `watch_key.txt`, as 32 hex characters. Both files are ignored by git. You also need adb on the PATH (`winget install Google.PlatformTools` works) and USB debugging on the phone.

## The Alexa script

`watch_voice.py` runs the whole Alexa feature from the PC, the same way the app does it. Gadgetbridge keeps the watch, and the script reads Gadgetbridge's debug log over adb and writes to the watch through the BLE Intent API. It answers START, sends the correct receipts, records the audio to `inbox/` as Ogg Opus (and WAV), and shows a reply on the watch.

```
.venv\Scripts\python watch_voice.py
.venv\Scripts\python watch_voice.py --reply "Heard you"
.venv\Scripts\python watch_voice.py --webhook https://your-server/watch/voice --token <token>
```

With `--webhook` it posts each recording to your server using the same contract as the app, and shows the server's `reply` on the watch. `watch_voice.bat` runs it with the local venv.

For this script, Gadgetbridge needs Write log files switched on (in its developer options) and the BLE Intent API switched on for the watch. The script can also run on the phone itself inside Termux, where it calls `logcat` and `am` directly after a one time `pm grant com.termux android.permission.READ_LOGS` over adb. I never tested that path, because the app replaced it.

## Other scripts

1. `airmouse.py` turns the watch into a tilt mouse. It connects to the watch directly, so it switches the phone's Bluetooth off while it runs and back on when it exits. It starts with a short calibration. F8 pauses and F10 quits, and a quick flick of the wrist clicks. Rough but fun.
2. `watch_trigger.py` starts a recording on the PC microphone when you open Alexa or tap the music screen six times. This came before the watch microphone worked.
3. `alexa_direct.py` is the harness I used to find the cause of the microphone stall. It talks to the watch's Alexa channel directly from the PC and tries a different fix on each attempt. The flags `--plain`, `--ack-to both` and `--long-ack` select the variants.
4. `opus_tools.py` decodes the watch's Opus frames to WAV.
5. `scan_test.py` checks whether the PC can see the watch.
6. `watch_ble.py` holds the shared pieces, such as the login handshake, sensor start and stop, and switching the phone's Bluetooth.
