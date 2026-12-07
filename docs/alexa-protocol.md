# How the Alexa feature on the Bip U Pro works

The watch has an Alexa app with a microphone button. It looks like the watch talks to Amazon, but it doesn't. The watch has no speech recognition and no internet. It records your voice, compresses it with Opus and streams it to the phone over Bluetooth. The Zepp app on the phone did the rest. It sent the audio to Amazon, got text back and sent that text to the watch screen.

Gadgetbridge doesn't implement any of this, so with Gadgetbridge the Alexa screen shows "connecting" and then "network error". But if something on the phone answers the watch the way Zepp did, the screen works again and you can put any assistant you like behind it. That is what the Hermes Watch app in this repo does.

Everything below was worked out on an Amazfit Bip U Pro with stock firmware, connected to Gadgetbridge 2026.11.1. Other older Amazfit watches with an Alexa app probably work the same way, but I have only tested this one.

## The two channels

All assistant traffic uses two Bluetooth characteristics in the Huami service.

| Characteristic | Direction |
|---|---|
| `00000016-0000-3512-2118-0009af100700` | phone writes to the watch |
| `00000017-0000-3512-2118-0009af100700` | watch notifies the phone (and receives receipts) |

Several features share these two characteristics. Each message carries an endpoint number that says which feature it belongs to. The assistant uses endpoint `0x0011`. In the Zepp app the same feature is the voice module with id 17, which is the same number.

## The chunked transport

Messages are cut into chunks. Every chunk starts with a four byte header, and the first chunk of a message carries six more bytes.

| Byte | Meaning |
|---|---|
| 0 | always `03` |
| 1 | flags |
| 2 | handle, the same for every chunk of one message |
| 3 | chunk index, counting up from 0 |
| 4 to 7 | total message length, 32 bit little endian (first chunk only) |
| 8 to 9 | endpoint, 16 bit little endian (first chunk only) |

The flags are a bit field.

| Flag | Meaning |
|---|---|
| `01` | first chunk of the message |
| `02` | last chunk of the message |
| `04` | the sender wants a receipt for this chunk |

A short message fits in one chunk with flags `03`. Writing chunks of up to 60 bytes worked fine. For the phone side I count handles from `C0` to `FE` and wrap around, which keeps them apart from the handles the watch uses.

So the reply message `09 48 69 00` (the text "Hi") goes out as one chunk.

```
03 03 C1 00   04 00 00 00   11 00   09 48 69 00
hdr flags h i  length = 4   endpoint  payload
```

## The receipt, or why it says network error

This is the part that took the longest, and it is the reason Gadgetbridge alone can't make the microphone work.

When the watch sends a chunk with flag `04`, it waits for a receipt. START is sent this way. The receipt this watch understands is four bytes long.

```
04 <handle> 01 <chunk index>
```

Gadgetbridge does send a receipt on its own, but it uses the newer five byte form from Zepp OS watches, `04 00 <handle> 01 00`. This older watch misreads it. The result looks like a network problem. The watch says it is listening, records about two seconds of audio into a buffer, sends nothing for five seconds, then sends the buffer in one burst and shows "network error".

Send the four byte receipt yourself and the watch streams live from the first second. I send it on both `0x0017` and `0x0016`. Sending it on `0x0016` alone did not work through Gadgetbridge. Gadgetbridge's own receipt still goes out as well, and the watch doesn't seem to mind the extra one.

I found the right form by reading how the Zepp app builds its receipts. It contains both versions, and the four byte one belongs to the older transport that this watch uses.

## One question from start to finish

Inside the transport, every assistant message starts with a command byte.

1. **You press the mic on the watch.** The watch sends START, `01 02 06 01 00`, with the receipt flag set.
2. **The phone confirms.** Send the four byte receipt right away. About 0.7 seconds later send START_ACK, `03 00`. The watch now shows "listening" and starts streaming.
3. **The watch streams audio.** It sends VOICE messages about four times a second. Each one is `05`, then four header bytes, then Opus frames. Every frame is prefixed with one byte giving its length. The frames have TOC byte `08`, which means 20 ms of audio each, and they decode fine as 16 kHz mono. To get a normal audio file, wrap the frames in an Ogg Opus container. Whisper and every audio player accept that.
4. **You stop talking.** The watch stops sending audio shortly after you go quiet. A gap of 1.2 seconds without VOICE messages works well as the end of the question. I also cap a recording at 25 seconds.
5. **The phone says it is thinking.** Send `06`. The watch shows the thinking animation.
6. **The phone sends the answer.** Send `09`, then the text as `UTF-8`, then a `00` byte. The watch shows it on screen.
7. **You close the screen.** The watch sends END, `02`.

If you open the Alexa screen and close it without saying anything, you get START and END with no audio in between.

### How long the watch waits

After `06` the watch waits for the answer for a while, then gives up and shows "network busy". Answers that arrived 15 seconds after `06` were shown fine, and much longer waits ended in "network busy". My guess is that the limit is around 30 seconds, but I haven't measured it exactly. The app has an experimental keep alive that sends `06` again every five seconds while it waits, in case that restarts the watch's timer. I haven't confirmed yet whether it helps.

### How much text fits

I sent a long numbered test text of 1070 bytes. The watch showed about the first 630 bytes, then cut it off. The app sends at most 600 bytes and cuts at a character boundary. In practice that is about four short sentences.

## Other assistant commands

These come from the Zepp app's voice module. I have only tested the ones the app uses.

| Command | Sent by | What it does | Status |
|---|---|---|---|
| `01` | watch | START | used |
| `02` | watch | END, the screen was closed | used |
| `03 00` | phone | START_ACK, start streaming | used |
| `05` | watch | audio | used |
| `06` | phone | show the thinking animation | used |
| `07 <final> <text> 00` | phone | show what the user said, up to 50 bytes | untested |
| `08` | phone | a richer reply | untested |
| `09 <text> 00` | phone | show a plain text reply | used |
| `0A`, `0B` | phone | spoken replies | untested |
| `0F <code> <text> 00` | phone | error, code 6 means not signed in | untested |
| `10`, `11` | both | ask for and list languages, the watch reported `en-AU` | seen |
| `12`, `13` | both | set the language | untested |
| `20`, `21` | both | capabilities, the watch answers `21 02 01` for version 2 | seen |
| `04`, `0C`, `0E`, `17`, `18` | watch | unknown | seen |

In the Zepp app, START_ACK only carries extra data when START has bit `10` set in its second byte. On this watch START is `01 02 ...`, so a bare `03 00` is correct.

## Doing it through Gadgetbridge without root

Gadgetbridge holds the Bluetooth connection, and Android lets only one app at a time hold a connection to the watch. So the app doesn't talk Bluetooth itself. It uses Gadgetbridge's BLE Intent API, which turns the connection into Android broadcasts.

To receive, register a receiver for `nodomain.freeyourgadget.gadgetbridge.ble_api.events.CHARACTERISTIC_CHANGED`. The extras are `EXTRA_DEVICE_ADDRESS`, `EXTRA_CHARACTERISTIC` (the UUID) and `EXTRA_PAYLOAD` (the bytes as a hex string). It is an implicit broadcast, so on modern Android it only reaches receivers registered at runtime, with `RECEIVER_EXPORTED`.

To send, broadcast `nodomain.freeyourgadget.gadgetbridge.ble_api.commands.CHARACTERISTIC_WRITE` to the Gadgetbridge package. The extras are `EXTRA_DEVICE_ADDRESS`, `EXTRA_CHARACTERISTIC_UUID` and `EXTRA_PAYLOAD` as hex. There is also `CHARACTERISTIC_READ`, and its result comes back as a CHARACTERISTIC_CHANGED event.

Some things worth knowing.

1. Gadgetbridge only forwards characteristics listed in the BLE Characteristics filter, and only applies a new filter after the watch reconnects.
2. Gadgetbridge ignores writes until the watch is fully connected. For about a second after a reconnect, writes simply vanish. If the watch reconnects while you open Alexa, that first try fails.
3. In my tests a broadcast took about half a second to arrive. Adding `FLAG_RECEIVER_FOREGROUND` to the write intents makes them noticeably faster, and receipts are time sensitive.
4. The receiver for commands is exported and has no permission check, so any app can write to the watch while this API is switched on. Keep that in mind on a phone you share.

## Things that did not work

So you don't have to try them again.

1. Reading Gadgetbridge's log file to see the watch's messages. Gadgetbridge writes the file in 8 KB blocks, so everything arrives one to two seconds late. Reading logcat over adb is fast, and that is how the first PC version worked, but it needs a cable or Termux. The broadcasts are better.
2. Sending extra commands around START, such as `04`, `07`, `0B`, `0C`, `0D`, `0E` or `06`, to fix the five second stall. Only the correct receipt fixed it.
3. Faster Bluetooth connection parameters. The stall had nothing to do with speed.
4. Connecting the PC to the watch directly while the phone is nearby. The phone keeps the watch connected, so the PC can't even see it. You have to switch the phone's Bluetooth off first.

## Where to look in the code

The Android side lives in `android-app/src/app/hermeswatch/BridgeService.java`. Look at `onChunk` for the transport and receipts, `onMessage` for the conversation, and `sendMsg` for building chunks. `pc-tools/watch_voice.py` does the same thing in Python over adb, and `pc-tools/alexa_direct.py` is the experiment harness that talks to the watch directly from a PC.
