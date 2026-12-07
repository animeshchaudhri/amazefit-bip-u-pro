package app.hermeswatch;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** In-memory log shown in the app (and mirrored to logcat with tag HermesWatch). */
public final class BridgeLog {
    public interface Listener {
        void onLog(String line);
    }

    private static final int MAX = 300;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Listener listener;

    private BridgeLog() {
    }

    public static void add(String msg) {
        Log.i("HermesWatch", msg);
        final String line = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + msg;
        final Listener l;
        synchronized (LINES) {
            LINES.addLast(line);
            while (LINES.size() > MAX) LINES.removeFirst();
            l = listener;
        }
        if (l != null) MAIN.post(() -> l.onLog(line));
    }

    public static String dump() {
        StringBuilder sb = new StringBuilder();
        synchronized (LINES) {
            for (String s : LINES) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    public static void clear() {
        synchronized (LINES) {
            LINES.clear();
        }
    }

    public static void setListener(Listener l) {
        synchronized (LINES) {
            listener = l;
        }
    }
}
