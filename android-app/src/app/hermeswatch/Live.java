package app.hermeswatch;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Live state shared by the service and the screen: watch sensors, Hermes status and conversation history. */
final class Live {
    // watch
    static volatile String watchState = "idle";        // idle / listening / thinking
    static volatile int battery = -1;
    static volatile boolean charging;
    static volatile long batteryTime;
    static volatile int steps = -1;
    static volatile long stepsTime;
    static volatile int heartRate = -1;
    static volatile long heartRateTime;
    static volatile boolean heartRateOn;
    static volatile float ax, ay, az;
    static volatile long accelTime;
    static volatile boolean accelOn;
    static volatile float accelRate;                   // samples per second
    // hermes
    static volatile String hermesStatus = "not tested yet";
    static volatile boolean hermesOk;
    static volatile long hermesStatusTime;

    static final class Exchange {
        long time;
        String you = "";
        String reply = "";
        long ms;
        double audioSeconds;
        boolean ok;
        boolean resent;
    }

    private static final int MAX = 30;
    private static final List<Exchange> HISTORY = new ArrayList<>();
    private static boolean loaded;

    private Live() {
    }

    static void setHermes(boolean ok, String status) {
        hermesOk = ok;
        hermesStatus = status;
        hermesStatusTime = System.currentTimeMillis();
    }

    static synchronized void load(Context c) {
        if (loaded) return;
        loaded = true;
        try {
            JSONArray a = new JSONArray(Prefs.get(c).getString("history", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Exchange e = new Exchange();
                e.time = o.optLong("t");
                e.you = o.optString("you");
                e.reply = o.optString("reply");
                e.ms = o.optLong("ms");
                e.audioSeconds = o.optDouble("audio", 0);
                e.ok = o.optBoolean("ok");
                e.resent = o.optBoolean("resent");
                HISTORY.add(e);
            }
        } catch (Exception ignored) {
        }
    }

    static synchronized void add(Context c, Exchange e) {
        load(c);
        HISTORY.add(0, e);
        while (HISTORY.size() > MAX) HISTORY.remove(HISTORY.size() - 1);
        save(c);
    }

    static synchronized void clear(Context c) {
        HISTORY.clear();
        save(c);
    }

    static synchronized List<Exchange> history() {
        return new ArrayList<>(HISTORY);
    }

    private static void save(Context c) {
        JSONArray a = new JSONArray();
        try {
            for (Exchange e : HISTORY) {
                a.put(new JSONObject().put("t", e.time).put("you", e.you).put("reply", e.reply).put("ms", e.ms)
                        .put("audio", e.audioSeconds).put("ok", e.ok).put("resent", e.resent));
            }
        } catch (Exception ignored) {
        }
        Prefs.get(c).edit().putString("history", a.toString()).apply();
    }
}
