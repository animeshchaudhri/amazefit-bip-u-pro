# Everything else I found

Notes from getting the Bip U Pro working again, apart from the Alexa protocol, which has [its own page](alexa-protocol.md). Where something is a guess or only half tested, it says so.

## Pairing when your Zepp account uses Google login

Gadgetbridge needs the watch's auth key, and the key lives on the Zepp servers. The usual tools, `huami-token` and Zelp, log in with an email and password, so they don't work if you signed up to Zepp with Google. The browser method on the Gadgetbridge site does work. You log in at watchface.zepp.com, paste a small script into the browser console and it prints your devices with an `auth_key` field. The steps are on the [Huami and Xiaomi server pairing](https://gadgetbridge.org/basics/pairing/huami-xiaomi-server/) page.

The key only exists if the watch was paired with Zepp at some point. If Zepp can't pair it anymore, you are stuck unless you still have an old pairing on your account.

After that, Gadgetbridge kept showing "looking for device" in its pairing screen. It started working once I force stopped Zepp and removed the watch from Android's Bluetooth list.

Don't unpair or reset the watch in Zepp afterwards. That throws the key away.

## Gadgetbridge and privacy

Gadgetbridge doesn't request internet access at all, so your health data stays on the phone. The Hermes Watch app does need internet, because it sends your recordings to the server you choose and nowhere else.

There is no custom firmware for this watch that I could find. Everything here works with the stock firmware.

## The login handshake

With the auth key, anything can log in to the watch, not just Zepp or Gadgetbridge. The PC tools use this to connect directly. The auth characteristic is `00000009-0000-3512-2118-0009af100700`.

1. Write `82 00 02 01 00` to it.
2. The watch answers `10 82 01` followed by 16 random bytes.
3. Encrypt those 16 bytes with AES in ECB mode, using the auth key, and write `83 00` followed by the result.
4. The watch answers `10 83 01` when the login worked.

## Connecting from a PC

The phone keeps the watch connected all the time, and while it does, a PC can't even see the watch in a Bluetooth scan. The PC tools switch the phone's Bluetooth off over adb with `adb shell cmd bluetooth_manager disable`, connect, and switch it back on when they exit. If a script is killed hard, you may have to switch the phone's Bluetooth back on yourself.

## The accelerometer

The watch can stream its raw accelerometer. There is no gyroscope.

The sensor control characteristic is `00000001-0000-3512-2118-0009af100700` and the data arrives on `00000002-0000-3512-2118-0009af100700`. The air mouse starts the stream with three writes, `01 03 19`, then `01 03 00 00 00 19`, then `02`, and stops it with `03`.

Data packets of type 0 start with `00` and a counter byte, followed by samples of x, y and z as signed 16 bit little endian numbers. One g is about 4100. The stream runs at about 26 samples a second, delivered in packets of 10 or 11 samples about every 0.4 seconds.

That start sequence also seems to switch on the optical heart rate sensor, which keeps the green light on the back of the watch lit, even off the wrist. If a script exits without sending `03`, the light stays on until you send it. The app asks for the accelerometer alone with `01 01 19` and switches every sensor off after two minutes. Whether `01 01 19` really leaves the light off is not confirmed yet.

## Heart rate, battery and steps

These are what the app's Sensors page uses, all through Gadgetbridge's BLE Intent API.

1. **Battery.** Read `00000006-0000-3512-2118-0009af100700`. Byte 1 is the charge in percent and byte 2 is 1 while charging. Works.
2. **Steps.** Read `00000007-0000-3512-2118-0009af100700`. Bytes 1 and 2 are today's steps as a 16 bit little endian number. Works.
3. **Heart rate.** Write `15 02 00` and then `15 01 01` to the heart rate control point, `00002a39-0000-1000-8000-00805f9b34fb`. Values arrive in the standard heart rate format on `00002a37-0000-1000-8000-00805f9b34fb`. The watch stops after a while unless you write `16` about every ten seconds. Stop with `15 01 00`. This follows how Gadgetbridge does it, and I haven't verified it on the wrist yet.

## Buttons and other triggers

Before the microphone worked, I looked for any way to trigger something on the phone from the watch. The side button sends nothing to the phone. The music screen does, since Gadgetbridge sees play, pause and skip. Opening the Alexa screen sends START. So the Alexa screen is the natural way to start a conversation, and it gives you the microphone for free.

## Sending a notification to the watch from a PC

With Intent API, Allow Debug Commands switched on in Gadgetbridge, one adb command makes the watch buzz with your text.

```
adb shell am broadcast -a nodomain.freeyourgadget.gadgetbridge.command.DEBUG_SEND_NOTIFICATION \
    -p nodomain.freeyourgadget.gadgetbridge --es sender "PC" --es subject "Hello" --es body "From the command line"
```

## Dead ends

1. Reading Gadgetbridge's log file for live data. It is written in 8 KB blocks, so it lags one to two seconds behind.
2. Releasing the watch from Gadgetbridge so a PC can connect. Gadgetbridge lets go, but Android keeps the link open. Only switching the phone's Bluetooth off works.
3. Everything I tried for the microphone stall before finding the receipt. See the protocol page.
