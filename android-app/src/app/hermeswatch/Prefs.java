package app.hermeswatch;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final String URL = "url";
    static final String TOKEN = "token";
    static final String MAC = "mac";
    static final String ENABLED = "enabled";
    static final String WAIT = "wait_seconds";
    static final String VERBOSE = "verbose";
    static final int DEFAULT_WAIT = 28;      // the watch gives up ~30 s after "thinking"
    static final String DEFAULT_MAC = "";    // empty = learn it from the first data Gadgetbridge forwards

    private Prefs() {
    }

    static final int MAX_WAIT = 600;

    /** Seconds to wait for Hermes' answer, kept within 5..MAX_WAIT. */
    static int waitSeconds(Context c) {
        return Math.max(5, Math.min(MAX_WAIT, get(c).getInt(WAIT, DEFAULT_WAIT)));
    }

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences("hermes_watch", Context.MODE_PRIVATE);
    }
}
