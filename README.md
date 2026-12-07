# Amazfit Bip U Pro without Zepp

The Zepp servers stopped letting me pair my Amazfit Bip U Pro, which left a perfectly good watch sitting in a drawer. This repo is everything I ended up with after bringing it back with open source tools. The watch now runs on Gadgetbridge, and its built in Alexa screen talks to my own AI agent instead of Amazon. You speak into the watch, the phone sends the audio to your server, and the answer shows up on the watch screen a few seconds later.

None of this needs root. It works with the stock watch firmware and the normal Gadgetbridge app.

The idea behind all of it is simple. If I own the hardware, I get to use it, whether or not the company that sold it still runs a server for it.

## What you get

1. **Hermes Watch**, a small Android app. It sits next to Gadgetbridge, answers the watch's Alexa screen, records what you say and sends it to your server. The reply goes back to the watch. It also shows watch battery, steps, live heart rate and the accelerometer, and has a debug page with a raw traffic log.
2. **The Hermes plugin**, a small server that receives the recordings, turns speech into text, asks your agent and returns a short answer for the watch. It can also post the whole conversation into your WhatsApp chat with the agent. It was built for [Hermes Agent](https://hermes-agent.nousresearch.com), but anything that can answer an HTTP request will work.
3. **A guide to how the Alexa feature works** on this watch, down to the bytes. See the [protocol guide](docs/alexa-protocol.md). If you only want the trick that makes the microphone work, read the part about the receipt.
4. **Everything else I found along the way** in [docs/findings.md](docs/findings.md). Pairing with a Google login Zepp account, the login handshake, sensors, and the dead ends.
5. **PC tools** in `pc-tools`. Python scripts from the research, including an air mouse driven by the watch's accelerometer.

## How it fits together

```
watch microphone
   │  Bluetooth
   ▼
Gadgetbridge on the phone  ──  BLE Intent API broadcasts  ──▶  Hermes Watch app
                                                                   │  HTTPS
                                                                   ▼
                                                          Hermes plugin on your server
                                                          speech to text, ask the agent
                                                                   │
watch screen  ◀──────────────  short reply  ◀──────────────────────┘
```

Gadgetbridge keeps the Bluetooth connection to the watch. The app never touches Bluetooth itself. It reads what the watch sends through Gadgetbridge's BLE Intent API and writes back the same way.

## Setup

### 1. Pair the watch with Gadgetbridge

You need the watch's auth key. The Gadgetbridge page on [Huami and Xiaomi server pairing](https://gadgetbridge.org/basics/pairing/huami-xiaomi-server/) explains the options. If your Zepp account uses Google login, the email and password tools like `huami-token` won't work for you. The browser method on that page will. You log in at watchface.zepp.com and run a short script in the browser console, and the key comes out in the `auth_key` field.

A few things that tripped me up.

1. Never unpair or reset the watch in Zepp after you have the key. Doing that invalidates the key and you have to start over.
2. If Gadgetbridge sits on "looking for device", force stop Zepp and forget the watch in Android's Bluetooth settings, then try again.
3. Enter the key with `0x` in front.

### 2. Turn on the BLE Intent API in Gadgetbridge

Open the watch's settings in Gadgetbridge, then Developer settings, and turn on these two.

1. Allow GATT interaction through BLE Intent API
2. Broadcast GATT notification Intents through BLE Intent API

Then set **BLE Characteristics** to this line. It covers the voice channel and the sensors the app reads.

```
00000017-0000-3512-2118-0009af100700,00000002-0000-3512-2118-0009af100700,00002a37-0000-1000-8000-00805f9b34fb,00000006-0000-3512-2118-0009af100700,00000007-0000-3512-2118-0009af100700
```

Disconnect and reconnect the watch afterwards, because Gadgetbridge only applies this on a new connection. The app's Settings tab shows the same line with a copy button.

For the "Notify watch" debug button you also need Intent API, Allow Debug Commands, in Gadgetbridge's main settings. Nothing else needs it.

### 3. Build and install the app

You need the Android SDK (build tools 35.0.0 and platform 35) and JDK 17 or newer. There is no Gradle. A plain shell script runs the SDK tools directly, so it builds in a few seconds. On Windows it runs in Git Bash.

```
cd android-app
./build.sh
adb install -r hermes-watch.apk
```

The first build creates a signing key in `android-app/hermes-watch.keystore`. Keep it, because Android only accepts updates signed with the same key.

Open the app, go to Settings, enter your server URL and token, and press Save & start. The log under the button walks through each check. It saves your settings, starts the bridge, tests the server and asks the watch for its battery level. The watch address fills itself in the first time the watch sends something, or you can type it in.

Tap Battery in Settings once and allow it. Otherwise Android may stop the bridge in the background.

### 4. Run the Hermes plugin on your server

See the [plugin guide](hermes-plugin/README.md). It is written so you can hand it straight to your agent and let it set itself up. For a quick local test without any agent, `hermes-plugin/hermes_stub.py` answers every recording with a fixed line.

## Using it

Open the Alexa app on the watch and talk. When you stop, the watch shows "thinking" and the answer appears a few seconds later. Short questions get the real answer on the watch. If your agent needs longer than the wait time you set, the watch says it is working on it and the full answer goes to WhatsApp.

The watch shows about 600 bytes of text, which is roughly four short sentences. After about 30 seconds of thinking the watch gives up on its own and shows "network busy". The app has an experimental keep alive for this, described in the protocol guide.

## Repo layout

```
android-app/     the Hermes Watch app (Java, no libraries, no Gradle)
hermes-plugin/   the server side, plus a stub for testing
docs/            how the Alexa feature works, and everything else I found
pc-tools/        Python research tools and the air mouse
```

## Credits and notes

Huge thanks to the [Gadgetbridge](https://gadgetbridge.org) project. None of this would exist without it, and its BLE Intent API is what makes a separate app like this possible without root.

The protocol notes come from watching the Bluetooth traffic and from studying how the official Zepp app talks to the watch, purely so this watch keeps working with free software. No Zepp code is included here.

This project has nothing to do with Amazfit, Zepp or Amazon. Use it at your own risk.

## License

The code is under the MIT license. See [LICENSE](LICENSE).
