package app.hermeswatch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Watch mic -> Hermes, plus watch sensors. Talks to the Amazfit Bip U Pro through Gadgetbridge's BLE Intent API:
 * watch notifications arrive as CHARACTERISTIC_CHANGED broadcasts, and we write/read with CHARACTERISTIC_WRITE /
 * CHARACTERISTIC_READ broadcasts. Gadgetbridge keeps the Bluetooth link; this app speaks the assistant protocol
 * (chunked endpoint 0x0011), records the Opus audio, POSTs it to Hermes and shows the reply on the watch.
 */
public class BridgeService extends Service {
    static final String GB = "nodomain.freeyourgadget.gadgetbridge";
    static final String ACTION_EVENT = GB + ".ble_api.events.CHARACTERISTIC_CHANGED";
    static final String ACTION_WRITE = GB + ".ble_api.commands.CHARACTERISTIC_WRITE";
    static final String ACTION_READ = GB + ".ble_api.commands.CHARACTERISTIC_READ";
    static final String HUAMI = "-0000-3512-2118-0009af100700", SIG = "-0000-1000-8000-00805f9b34fb";
    static final String CH_WRITE = "00000016" + HUAMI;          // chunked transport, phone -> watch
    static final String CH_READ = "00000017" + HUAMI;           // chunked transport, watch -> phone
    static final String CH_SENSOR_CTRL = "00000001" + HUAMI;
    static final String CH_SENSOR_DATA = "00000002" + HUAMI;
    static final String CH_BATTERY = "00000006" + HUAMI;
    static final String CH_STEPS = "00000007" + HUAMI;
    static final String CH_HR = "00002a37" + SIG;
    static final String CH_HR_CTRL = "00002a39" + SIG;
    static final String CH_ALERT = "00002a06" + SIG;
    /** What Gadgetbridge's BLE Intent API filter must contain for everything in this app to work. */
    static final String GB_FILTER = CH_READ + "," + CH_SENSOR_DATA + "," + CH_HR + "," + CH_BATTERY + "," + CH_STEPS;

    static final int ENDPOINT = 0x0011;
    static final int CMD_START = 0x01, CMD_END = 0x02, CMD_VOICE = 0x05, CMD_TRIGGERED = 0x06, CMD_REPLY = 0x09;
    static final long ACK_DELAY_MS = 700, SILENCE_MS = 1200, MAX_MS = 25000, NO_AUDIO_MS = 10000;
    static final long SENSOR_AUTO_OFF_MS = 120_000;              // never leave a sensor (and its LED) running
    static final float ACCEL_PER_G = 4100f;
    static final long KEEP_THINKING_MS = 5000;
    static final int MAX_REPLY_BYTES = 600;    // measured: the watch shows ~630 bytes of a reply, then cuts

    static volatile boolean running;
    static volatile long lastWatchData;        // wall clock of the last broadcast from Gadgetbridge
    static volatile boolean testLongReply;     // next voice message gets a long numbered test text, not Hermes
    static volatile boolean verbose;           // log raw traffic (except the audio and accelerometer streams)
    private static volatile BridgeService instance;

    private HandlerThread thread;
    private Handler h;                         // all watch state lives on this thread
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private PowerManager.WakeLock wake;
    private String mac;
    private final Map<Integer, Partial> partial = new HashMap<>();
    private int handle = 0xC0;
    private Session session;
    private boolean warnedEncrypted;
    private long accelStarted, accelWindowStart, thinkingSince;
    private int accelWindowCount;

    private static final class Partial {
        int endpoint;
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
    }

    private static final class Session {
        final long started = SystemClock.elapsedRealtime();
        long lastVoice;
        byte[] carry = new byte[0];
        final List<byte[]> frames = new ArrayList<>();
        int packets;
        boolean replied;

        void addVoice(byte[] msg) {
            packets++;
            lastVoice = SystemClock.elapsedRealtime();
            if (msg.length <= 5) return;
            byte[] b = new byte[carry.length + msg.length - 5];
            System.arraycopy(carry, 0, b, 0, carry.length);
            System.arraycopy(msg, 5, b, carry.length, msg.length - 5);
            int i = 0;
            while (i < b.length && b.length - i >= 1 + (b[i] & 0xff)) {
                int n = b[i] & 0xff;
                if (n > 0) frames.add(Arrays.copyOfRange(b, i + 1, i + 1 + n));
                i += 1 + n;
            }
            carry = Arrays.copyOfRange(b, i, b.length);
        }
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {          // runs on our HandlerThread
            String addr = i.getStringExtra("EXTRA_DEVICE_ADDRESS");
            String ch = i.getStringExtra("EXTRA_CHARACTERISTIC");
            String hex = i.getStringExtra("EXTRA_PAYLOAD");
            if (addr != null && mac.isEmpty()) {                   // first data: remember which watch it is
                mac = addr.toUpperCase(Locale.US);
                Prefs.get(BridgeService.this).edit().putString(Prefs.MAC, mac).apply();
                BridgeLog.add("Found the watch: " + mac);
            }
            if (addr != null && !addr.equalsIgnoreCase(mac)) return;
            lastWatchData = System.currentTimeMillis();
            if (hex == null || ch == null) return;
            byte[] v = hexToBytes(hex);
            if (CH_READ.equalsIgnoreCase(ch)) onChunk(v);
            else if (CH_SENSOR_DATA.equalsIgnoreCase(ch)) onAccel(v);
            else {
                if (verbose) BridgeLog.add("◀ " + shortName(ch) + "  " + hex);
                if (CH_HR.equalsIgnoreCase(ch)) onHeartRate(v);
                else if (CH_BATTERY.equalsIgnoreCase(ch)) onBattery(v);
                else if (CH_STEPS.equalsIgnoreCase(ch)) onSteps(v);
            }
        }
    };

    // ------------------------------------------------------------------------------------------ lifecycle
    @Override
    public void onCreate() {
        super.onCreate();
        Live.load(this);
        verbose = Prefs.get(this).getBoolean(Prefs.VERBOSE, false);
        thread = new HandlerThread("watch-bridge");
        thread.start();
        h = new Handler(thread.getLooper());
        wake = ((PowerManager) getSystemService(POWER_SERVICE))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HermesWatch:voice");
        wake.setReferenceCounted(false);
        IntentFilter f = new IntentFilter(ACTION_EVENT);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, null, h, Context.RECEIVER_EXPORTED);
        else registerReceiver(receiver, f, null, h);
        instance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        mac = Prefs.get(this).getString(Prefs.MAC, Prefs.DEFAULT_MAC).trim();
        Notification n = notification("Waiting for the watch's Alexa button");
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(1, n);
        if (!running) BridgeLog.add(mac.isEmpty()
                ? "Bridge started. The watch address is learned from its first data (open Alexa on the watch)"
                : "Bridge started (watch " + mac + ")");
        running = true;
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (Live.accelOn) write(CH_SENSOR_CTRL, new byte[]{0x03});
        if (Live.heartRateOn) write(CH_HR_CTRL, new byte[]{0x15, 0x01, 0x00});
        Live.accelOn = Live.heartRateOn = false;
        instance = null;
        running = false;
        unregisterReceiver(receiver);
        thread.quitSafely();
        net.shutdownNow();
        if (wake.isHeld()) wake.release();
        BridgeLog.add("Bridge stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("bridge", "Watch bridge", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "bridge").setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Hermes Watch").setContentText(text).setContentIntent(open).setOngoing(true).build();
    }

    // ------------------------------------------------------------------------- commands from the screen
    /** Runs r on the bridge thread; false if the bridge isn't running. */
    private static boolean run(String what, Runnable r) {
        BridgeService s = instance;
        if (s == null) {
            BridgeLog.add(what + ": start the bridge first");
            return false;
        }
        s.h.post(r);
        return true;
    }

    static void readBattery() {
        run("Battery", () -> instance.read(CH_BATTERY));
    }

    static void readSteps() {
        run("Steps", () -> instance.read(CH_STEPS));
    }

    static void setHeartRate(boolean on) {
        run("Heart rate", () -> instance.heartRate(on));
    }

    static void setAccel(boolean on) {
        run("Accelerometer", () -> instance.accel(on));
    }

    static void buzz() {
        run("Buzz", () -> {
            instance.write(CH_ALERT, new byte[]{0x03});
            BridgeLog.add("Buzz sent to the watch");
        });
    }

    /** Gadgetbridge debug notification (needs Intent API > Allow Debug Commands). */
    static void testNotification(Context c, String body) {
        Intent i = new Intent(GB + ".command.DEBUG_SEND_NOTIFICATION").setPackage(GB)
                .putExtra("sender", "Hermes Watch").putExtra("subject", "Test").putExtra("body", body);
        c.sendBroadcast(i);
        BridgeLog.add("Test notification sent (needs Gadgetbridge > Intent API > Allow Debug Commands)");
    }

    static void resendLast() {
        run("Resend", () -> instance.net.execute(() -> instance.resendLastRecording()));
    }

    // ------------------------------------------------------------------------------------------ sensors
    private void heartRate(boolean on) {
        h.removeCallbacks(hrPing);
        h.removeCallbacks(hrAutoOff);
        if (on) {
            write(CH_HR_CTRL, new byte[]{0x15, 0x02, 0x00});              // stop manual measurement
            write(CH_HR_CTRL, new byte[]{0x15, 0x01, 0x01});              // start continuous
            Live.heartRateOn = true;
            h.postDelayed(hrPing, 10_000);
            h.postDelayed(hrAutoOff, SENSOR_AUTO_OFF_MS);
            BridgeLog.add("Heart rate: measuring (needs the watch on your wrist, first value in ~10 s)");
        } else {
            write(CH_HR_CTRL, new byte[]{0x15, 0x01, 0x00});              // stop continuous
            Live.heartRateOn = false;
            BridgeLog.add("Heart rate: stopped");
        }
    }

    private final Runnable hrPing = new Runnable() {
        @Override
        public void run() {
            if (!Live.heartRateOn) return;
            write(CH_HR_CTRL, new byte[]{0x16});                          // keep-alive, else the watch stops
            h.postDelayed(this, 10_000);
        }
    };

    private final Runnable hrAutoOff = () -> {
        if (Live.heartRateOn) {
            BridgeLog.add("Heart rate: auto-off after 2 min");
            heartRate(false);
        }
    };

    private void accel(boolean on) {
        h.removeCallbacks(accelWatchdog);
        h.removeCallbacks(accelAutoOff);
        if (on) {
            // 01 01 19 = raw accelerometer only. (01 03 19, used by the old air-mouse script, also switches on
            // the optical heart-rate sensor: that's the green LED.)
            startAccelStream();
            Live.accelOn = true;
            accelStarted = SystemClock.elapsedRealtime();
            h.postDelayed(accelWatchdog, 4000);
            h.postDelayed(accelAutoOff, SENSOR_AUTO_OFF_MS);
            BridgeLog.add("Accelerometer: streaming");
        } else {
            write(CH_SENSOR_CTRL, new byte[]{0x03});
            Live.accelOn = false;
            Live.accelRate = 0;
            BridgeLog.add("Accelerometer: stopped");
        }
    }

    private final Runnable accelWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!Live.accelOn) return;
            if (Live.accelTime < System.currentTimeMillis() - 3000) {
                Live.accelRate = 0;
                BridgeLog.add(Live.accelTime == 0
                        ? "Accelerometer: no data yet. Gadgetbridge's filter must include 00000002 (Settings tab)."
                        : "Accelerometer: stream stalled, restarting");
                startAccelStream();
            }
            h.postDelayed(this, 4000);
        }
    };

    private void startAccelStream() {
        write(CH_SENSOR_CTRL, new byte[]{0x01, 0x01, 0x19});
        h.postDelayed(() -> write(CH_SENSOR_CTRL, new byte[]{0x01, 0x01, 0x00, 0x00, 0x00, 0x19}), 150);
        h.postDelayed(() -> write(CH_SENSOR_CTRL, new byte[]{0x02}), 300);
    }

    private final Runnable accelAutoOff = () -> {
        if (Live.accelOn) {
            BridgeLog.add("Accelerometer: auto-off after 2 min");
            accel(false);
        }
    };

    private void onAccel(byte[] d) {
        // type-0 packet: 00 <counter> then (x, y, z) int16 LE samples, 4100 units per g
        if (d.length < 8 || d[0] != 0x00 || (d.length - 2) % 6 != 0) return;
        int n = (d.length - 2) / 6, i = 2 + (n - 1) * 6;
        Live.ax = (short) ((d[i] & 0xff) | (d[i + 1] << 8)) / ACCEL_PER_G;
        Live.ay = (short) ((d[i + 2] & 0xff) | (d[i + 3] << 8)) / ACCEL_PER_G;
        Live.az = (short) ((d[i + 4] & 0xff) | (d[i + 5] << 8)) / ACCEL_PER_G;
        long now = SystemClock.elapsedRealtime();
        Live.accelTime = System.currentTimeMillis();
        accelWindowCount += n;
        if (now - accelWindowStart >= 2000) {
            Live.accelRate = accelWindowCount * 1000f / Math.max(1, now - accelWindowStart);
            accelWindowStart = now;
            accelWindowCount = 0;
        }
    }

    private void onHeartRate(byte[] d) {
        if (d.length < 2) return;
        int bpm = (d[0] & 0x01) != 0 && d.length >= 3 ? (d[1] & 0xff) | (d[2] & 0xff) << 8 : d[1] & 0xff;
        Live.heartRate = bpm;
        Live.heartRateTime = System.currentTimeMillis();
        if (bpm == 0) BridgeLog.add("Heart rate: 0 (watch not on the wrist?)");
    }

    private void onBattery(byte[] d) {
        if (d.length < 2) return;
        Live.battery = d[1] & 0xff;
        Live.charging = d.length >= 3 && d[2] == 1;
        Live.batteryTime = System.currentTimeMillis();
    }

    private void onSteps(byte[] d) {
        if (d.length < 3) return;
        Live.steps = (d[1] & 0xff) | (d[2] & 0xff) << 8;
        Live.stepsTime = System.currentTimeMillis();
    }

    // ------------------------------------------------------------------------- watch -> phone (transport)
    private void onChunk(byte[] d) {
        if (d.length < 4 || (d[0] & 0xff) != 0x03) return;
        int flags = d[1] & 0xff, hnd = d[2] & 0xff, idx = d[3] & 0xff;
        if ((flags & 0x04) != 0) {
            // classic transport receipt. Gadgetbridge acks in the newer 5-byte form, which this watch
            // misreads (5 s stall, then "network error"), so we send the 4-byte form on both channels.
            byte[] receipt = {0x04, (byte) hnd, 0x01, (byte) idx};
            write(CH_READ, receipt);
            write(CH_WRITE, receipt);
        }
        if ((flags & 0x08) != 0 && !warnedEncrypted) {
            warnedEncrypted = true;
            BridgeLog.add("Warning: watch sent an encrypted chunk; this app expects plaintext");
        }
        Partial p;
        if ((flags & 0x01) != 0) {
            if (d.length < 10) return;
            p = new Partial();
            p.endpoint = (d[8] & 0xff) | (d[9] & 0xff) << 8;
            p.buf.write(d, 10, d.length - 10);
            partial.put(hnd, p);
        } else {
            p = partial.get(hnd);
            if (p == null) return;
            p.buf.write(d, 4, d.length - 4);
        }
        if ((flags & 0x02) != 0) {
            partial.remove(hnd);
            if (p.endpoint == ENDPOINT) onMessage(p.buf.toByteArray());
        }
    }

    // --------------------------------------------------------------------------- assistant protocol
    private void onMessage(byte[] m) {
        if (m.length == 0) return;
        int cmd = m[0] & 0xff;
        if (verbose && cmd != CMD_VOICE) BridgeLog.add("◀ assistant  " + bytesToHex(m));
        if (cmd == CMD_START) {
            BridgeLog.add("Watch: listening...");
            Live.watchState = "listening";
            session = new Session();
            wake.acquire(120_000);
            final Session s = session;
            h.postDelayed(() -> {
                if (session == s) sendMsg(new byte[]{0x03, 0x00});     // START_ACK -> watch starts streaming
            }, ACK_DELAY_MS);
            h.postDelayed(tick, 200);
        } else if (cmd == CMD_VOICE) {
            if (session != null && !session.replied) session.addVoice(m);
        } else if (cmd == CMD_END) {
            if (session != null && !session.replied && !session.frames.isEmpty()) finish("watch_end");
            else if (session != null && !session.replied) release("Watch closed the assistant");
            session = null;
            if (h.hasCallbacks(keepThinking)) BridgeLog.add("Watch left the assistant screen after "
                    + fmtMs(SystemClock.elapsedRealtime() - thinkingSince) + " of thinking");
            h.removeCallbacks(keepThinking);                           // screen closed: stop the keep-alive
            if (!"thinking".equals(Live.watchState)) Live.watchState = "idle";
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            Session s = session;
            if (s == null || s.replied) return;
            long now = SystemClock.elapsedRealtime();
            if (!s.frames.isEmpty() && now - s.lastVoice > SILENCE_MS) {
                sendMsg(new byte[]{CMD_TRIGGERED});                   // "thinking"
                finish("silence");
            } else if (!s.frames.isEmpty() && now - s.started > MAX_MS) {
                sendMsg(new byte[]{CMD_TRIGGERED});
                finish("max_seconds");
            } else if (s.frames.isEmpty() && now - s.started > NO_AUDIO_MS) {
                session = null;
                release("No audio from the watch");
            } else {
                h.postDelayed(this, 200);
            }
        }
    };

    /** Experimental: re-send "thinking" while Hermes works, hoping the watch restarts its ~30 s timer. */
    private final Runnable keepThinking = new Runnable() {
        @Override
        public void run() {
            if (!"thinking".equals(Live.watchState)) return;
            sendMsg(new byte[]{CMD_TRIGGERED});
            if (verbose) BridgeLog.add("Keep-alive: still thinking (" + fmtMs(SystemClock.elapsedRealtime() - thinkingSince) + ")");
            h.postDelayed(this, KEEP_THINKING_MS);
        }
    };

    private void release(String why) {
        BridgeLog.add(why);
        Live.watchState = "idle";
        if (wake.isHeld()) wake.release();
    }

    private void finish(String reason) {
        final Session s = session;
        s.replied = true;
        final List<byte[]> frames = new ArrayList<>(s.frames);
        final double secs = OggOpus.seconds(frames);
        if (testLongReply) {                                          // "Long text test" button
            testLongReply = false;
            StringBuilder sb = new StringBuilder();
            for (int i = 1; sb.length() < MAX_REPLY_BYTES - 30; i++) {
                sb.append(String.format(Locale.US, "[%02d] long text test. ", i));   // fills MAX_REPLY_BYTES
            }
            String text = sb.toString().trim();
            BridgeLog.add("Test: sending " + text.length() + " bytes ([01] to " + text.substring(text.lastIndexOf('[')) + ") to the watch");
            sendReply(text);
            release("Test done");
            return;
        }
        Live.watchState = "thinking";
        int wait = Prefs.waitSeconds(this);
        wake.acquire(wait * 1000L + 60_000);
        thinkingSince = SystemClock.elapsedRealtime();
        h.postDelayed(keepThinking, KEEP_THINKING_MS);
        BridgeLog.add(String.format(Locale.US, "Heard %.1f s of audio (%s), sending to Hermes", secs, reason));
        net.execute(() -> {
            byte[] ogg = OggOpus.build(frames);
            saveRecording(ogg);
            String reply = askHermes(ogg, secs, reason, false);
            h.post(() -> {
                h.removeCallbacks(keepThinking);
                sendReply(reply);
                Live.watchState = "idle";
                if (wake.isHeld()) wake.release();
            });
        });
    }

    // ------------------------------------------------------------------------------------- Hermes (HTTP)
    /** POSTs one recording; returns the text for the watch. Also records the exchange in the history. */
    private String askHermes(byte[] ogg, double secs, String reason, boolean resent) {
        SharedPreferences p = Prefs.get(this);
        String url = p.getString(Prefs.URL, "").trim(), token = p.getString(Prefs.TOKEN, "").trim();
        int wait = Prefs.waitSeconds(this);
        Live.Exchange ex = new Live.Exchange();
        ex.time = System.currentTimeMillis();
        ex.audioSeconds = secs;
        ex.resent = resent;
        long t0 = SystemClock.elapsedRealtime();
        String reply;
        if (url.isEmpty()) {
            reply = String.format(Locale.US, "Got it (%.0fs) - set the Hermes URL in the app", secs);
            ex.reply = reply;
            Live.add(this, ex);
            return reply;
        }
        HttpURLConnection c = null;
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", "watch_voice");
            ev.put("trigger", resent ? "app_resend" : "alexa_button");
            ev.put("time", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(new Date()));
            ev.put("device", "Amazfit Bip U Pro");
            ev.put("bridge", "android-app");
            ev.put("end_reason", reason);
            ev.put("audio_seconds", Math.round(secs * 100) / 100.0);
            ev.put("audio_format", "ogg/opus 16kHz mono");
            ev.put("max_wait_seconds", wait);   // the server should answer before this (minus a margin)
            ev.put("audio_ogg_base64", Base64.encodeToString(ogg, Base64.NO_WRAP));
            byte[] body = ev.toString().getBytes(StandardCharsets.UTF_8);
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(wait * 1000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            c.setRequestProperty("Content-Type", "application/json");
            if (!token.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + token);
            try (OutputStream o = c.getOutputStream()) {
                o.write(body);
            }
            int code = c.getResponseCode();
            if (code == 401 || code == 403) {
                BridgeLog.add("Hermes: wrong token (HTTP " + code + ")");
                Live.setHermes(false, "wrong token");
                reply = "Hermes: wrong token";
            } else if (code != 200) {
                BridgeLog.add("Hermes: HTTP " + code);
                Live.setHermes(false, "HTTP " + code);
                reply = "Hermes error " + code;
            } else {
                JSONObject res = new JSONObject(readAll(c.getInputStream()));
                ex.you = res.optString("transcript", "");
                reply = res.optString("reply", "");
                if (!ex.you.isEmpty()) BridgeLog.add("You: " + ex.you);
                BridgeLog.add("Hermes: " + reply);
                if (reply.isEmpty()) reply = "(Hermes sent no reply)";
                ex.ok = true;
                Live.setHermes(true, "answered in " + fmtMs(SystemClock.elapsedRealtime() - t0));
            }
        } catch (java.net.SocketTimeoutException e) {
            BridgeLog.add("Hermes took longer than " + wait + " s");
            Live.setHermes(false, "slower than " + wait + " s");
            reply = "Still thinking - check WhatsApp";
        } catch (Exception e) {
            BridgeLog.add("Hermes unreachable: " + e);
            Live.setHermes(false, "unreachable");
            reply = "Hermes unreachable";
        } finally {
            if (c != null) c.disconnect();
        }
        ex.ms = SystemClock.elapsedRealtime() - t0;
        ex.reply = reply;
        Live.add(this, ex);
        return reply;
    }

    private void resendLastRecording() {
        File f = lastRecording(this);
        if (f == null) {
            BridgeLog.add("Resend: no recording yet");
            return;
        }
        try {
            byte[] ogg = readFile(f);
            double secs = OggOpus.durationOf(ogg);
            BridgeLog.add(String.format(Locale.US, "Resending %s (%.1f s) to Hermes", f.getName(), secs));
            askHermes(ogg, secs, "resend", true);
        } catch (Exception e) {
            BridgeLog.add("Resend failed: " + e);
        }
    }

    static File recordingsDir(Context c) {
        return new File(c.getExternalFilesDir(null), "recordings");
    }

    static File lastRecording(Context c) {
        File[] all = recordingsDir(c).listFiles();
        if (all == null || all.length == 0) return null;
        File best = all[0];
        for (File f : all) if (f.lastModified() > best.lastModified()) best = f;
        return best;
    }

    private void saveRecording(byte[] ogg) {
        File dir = recordingsDir(this);
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        try (FileOutputStream f = new FileOutputStream(new File(dir, "watch-" + stamp + ".ogg"))) {
            f.write(ogg);
        } catch (Exception ignored) {
        }
        File[] all = dir.listFiles();
        if (all != null && all.length > 30) {                       // keep the newest 30
            Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < all.length - 30; i++) all[i].delete();
        }
    }

    private static byte[] readFile(File f) throws java.io.IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readBytes(in);
        }
    }

    private static byte[] readBytes(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toByteArray();
    }

    private static String readAll(InputStream in) throws java.io.IOException {
        try {
            return new String(readBytes(in), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    static String fmtMs(long ms) {
        return String.format(Locale.US, "%.1f s", ms / 1000.0);
    }

    // ------------------------------------------------------------------------------- phone -> watch
    private void sendReply(String text) {
        byte[] t = text.getBytes(StandardCharsets.UTF_8);
        int n = Math.min(t.length, MAX_REPLY_BYTES);
        while (n > 0 && n < t.length && (t[n] & 0xC0) == 0x80) n--;   // don't cut a UTF-8 character
        byte[] msg = new byte[n + 2];
        msg[0] = CMD_REPLY;
        System.arraycopy(t, 0, msg, 1, n);
        sendMsg(msg);                                                 // last byte stays 0 (terminator)
    }

    /** Classic chunked transport: 03 flags handle index [+ u32 length + u16 endpoint on the first chunk]. */
    private void sendMsg(byte[] payload) {
        if (verbose) BridgeLog.add("▶ assistant  " + bytesToHex(payload.length > 40 ? Arrays.copyOf(payload, 40) : payload)
                + (payload.length > 40 ? "… (" + payload.length + " bytes)" : ""));
        handle = handle >= 0xFE ? 0xC0 : handle + 1;
        final int maxChunk = 60;
        int pos = 0, idx = 0;
        do {
            int headerLen = idx == 0 ? 10 : 4;
            int take = Math.min(maxChunk - headerLen, payload.length - pos);
            boolean last = pos + take >= payload.length;
            byte[] chunk = new byte[headerLen + take];
            chunk[0] = 0x03;
            chunk[1] = (byte) ((idx == 0 ? 0x01 : 0) | (last ? 0x02 : 0));
            chunk[2] = (byte) handle;
            chunk[3] = (byte) idx;
            if (idx == 0) {
                int len = payload.length;
                chunk[4] = (byte) len;
                chunk[5] = (byte) (len >> 8);
                chunk[6] = (byte) (len >> 16);
                chunk[7] = (byte) (len >> 24);
                chunk[8] = (byte) ENDPOINT;
                chunk[9] = (byte) (ENDPOINT >> 8);
            }
            System.arraycopy(payload, pos, chunk, headerLen, take);
            sendRaw(CH_WRITE, chunk);
            pos += take;
            idx++;
        } while (pos < payload.length);
    }

    /** Write with a verbose-log line (transport chunks go through sendRaw to avoid double logging). */
    private void write(String uuid, byte[] data) {
        if (verbose) BridgeLog.add("▶ " + shortName(uuid) + "  " + bytesToHex(data));
        sendRaw(uuid, data);
    }

    private void sendRaw(String uuid, byte[] data) {
        Intent i = new Intent(ACTION_WRITE).setPackage(GB)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)              // fast broadcast queue: receipts are time-critical
                .putExtra("EXTRA_DEVICE_ADDRESS", mac)
                .putExtra("EXTRA_CHARACTERISTIC_UUID", uuid)
                .putExtra("EXTRA_PAYLOAD", bytesToHex(data));
        sendBroadcast(i);
    }

    private void read(String uuid) {
        if (verbose) BridgeLog.add("▶ read " + shortName(uuid));
        sendBroadcast(new Intent(ACTION_READ).setPackage(GB).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra("EXTRA_DEVICE_ADDRESS", mac).putExtra("EXTRA_CHARACTERISTIC_UUID", uuid));
    }

    static String shortName(String uuid) {
        String u = uuid.toLowerCase(Locale.US);
        if (u.equals(CH_READ)) return "0017";
        if (u.equals(CH_WRITE)) return "0016";
        if (u.equals(CH_SENSOR_CTRL)) return "sensor-ctrl";
        if (u.equals(CH_SENSOR_DATA)) return "sensor-data";
        if (u.equals(CH_BATTERY)) return "battery";
        if (u.equals(CH_STEPS)) return "steps";
        if (u.equals(CH_HR)) return "heart-rate";
        if (u.equals(CH_HR_CTRL)) return "hr-ctrl";
        if (u.equals(CH_ALERT)) return "alert";
        return u.substring(0, 8);
    }

    static byte[] hexToBytes(String s) {
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}
