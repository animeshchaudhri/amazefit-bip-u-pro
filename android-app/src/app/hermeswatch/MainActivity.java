package app.hermeswatch;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements BridgeLog.Listener {
    private static final String[] TABS = {"Home", "Sensors", "Debug", "Settings"};
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final View[] pages = new View[4];
    private final TextView[] tabViews = new TextView[4];
    private int tab;

    // header + home
    private TextView headerStatus, stBridge, stWatch, stHermes, stBackground, convEmpty;
    private Button bridgeToggle;
    private LinearLayout convList, setupHint;
    private String convSignature = "";
    // sensors
    private TextView batteryValue, batteryMeta, stepsValue, stepsMeta, hrValue, hrMeta, accelMeta;
    private Button hrButton, accelButton;
    private Ui.AxisBars bars;
    // debug
    private TextView logView;
    private final List<TextView> miniLogs = new ArrayList<>();
    private ScrollView logScroll;
    private Button longTextButton, verboseButton;
    private MediaPlayer player;
    // settings
    private EditText url, token, mac, wait;
    private TextView batteryOptStatus;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            update();
            ui.postDelayed(this, tab == 1 && Live.accelOn ? 100 : 500);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Live.load(this);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.CARD);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.addView(header());

        FrameLayout content = new FrameLayout(this);
        pages[0] = scroll(homePage());
        pages[1] = scroll(sensorsPage());
        pages[2] = debugPage();
        pages[3] = scroll(settingsPage());
        for (View p : pages) content.addView(p);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(tabBar());
        setContentView(root);
        selectTab(saved != null ? saved.getInt("tab", 0) : 0);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab", tab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        logView.setText(BridgeLog.dump());
        scrollLogDown();
        renderMiniLogs();
        BridgeLog.setListener(this);
        ui.post(refresh);
    }

    @Override
    protected void onPause() {
        BridgeLog.setListener(null);
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (player != null) player.release();
        super.onDestroy();
    }

    @Override
    public void onLog(String line) {
        logView.append(line + "\n");
        scrollLogDown();
        renderMiniLogs();
    }

    /** A small live log (last few lines) to put under a button, so you can see what it did. */
    private TextView miniLog(LinearLayout parent) {
        TextView t = Ui.text(this, "", 11.5f, 0xFFB9C3CE, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setBackground(Ui.round(this, Ui.FIELD, 10));
        t.setPadding(dp(10), dp(8), dp(10), dp(8));
        t.setMinLines(3);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(10), 0, 0);
        parent.addView(t, lp);
        miniLogs.add(t);
        return t;
    }

    private void renderMiniLogs() {
        String[] lines = BridgeLog.dump().split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, lines.length - 8); i < lines.length; i++) {
            if (lines[i].isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        String text = sb.length() == 0 ? "Nothing yet. What the app does shows up here." : sb.toString();
        for (TextView t : miniLogs) t.setText(text);
    }

    // ===================================================================================== layout pieces
    private View header() {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.VERTICAL);
        h.setPadding(dp(20), dp(18), dp(20), dp(12));
        h.addView(Ui.text(this, "Hermes Watch", 24, Ui.TEXT, true));
        headerStatus = Ui.text(this, "", 13.5f, Ui.DIM, false);
        headerStatus.setPadding(0, dp(2), 0, 0);
        h.addView(headerStatus);
        return h;
    }

    private View tabBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Ui.CARD);
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, TABS[i], 13.5f, Ui.DIM, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(14), 0, dp(14));
            t.setOnClickListener(v -> selectTab(idx));
            tabViews[i] = t;
            bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        return bar;
    }

    private void selectTab(int i) {
        if (tab == 1 && i != 1) stopSensorsQuietly();
        tab = i;
        for (int k = 0; k < pages.length; k++) {
            pages[k].setVisibility(k == i ? View.VISIBLE : View.GONE);
            tabViews[k].setTextColor(k == i ? Ui.ACCENT : Ui.DIM);
        }
        if (i == 1) {                                     // fresh numbers when the sensor page opens
            BridgeService.readBattery();
            BridgeService.readSteps();
        }
        update();
    }

    private ScrollView scroll(View page) {
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.addView(page);
        return s;
    }

    private LinearLayout page() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(16), dp(4), dp(16), dp(16));
        return p;
    }

    // ---------------------------------------------------------------------------------------------- home
    private View homePage() {
        LinearLayout p = page();

        setupHint = Ui.card(this, null);
        setupHint.setBackground(Ui.round(this, 0xFF2B2417, 18));
        TextView hint = Ui.text(this, "Add your Hermes URL and token in Settings to start talking from the watch.",
                14, Ui.ACCENT, false);
        setupHint.addView(hint);
        setupHint.setOnClickListener(v -> selectTab(3));
        p.addView(setupHint);

        LinearLayout status = Ui.card(this, "Status");
        stBridge = Ui.statusRow(this, status, "Bridge");
        stWatch = Ui.statusRow(this, status, "Watch");
        stHermes = Ui.statusRow(this, status, "Hermes");
        stBackground = Ui.statusRow(this, status, "Background");
        bridgeToggle = Ui.primary(this, "Start", v -> {
            if (BridgeService.running) stopBridge();
            else saveAndCheck();
        });
        status.addView(Ui.buttonRow(this, bridgeToggle));
        miniLog(status);
        p.addView(status);

        LinearLayout conv = Ui.card(this, "Conversations");
        convEmpty = Ui.text(this, "Open Alexa on the watch and talk. Your conversations show up here.", 14, Ui.DIM, false);
        conv.addView(convEmpty);
        convList = new LinearLayout(this);
        convList.setOrientation(LinearLayout.VERTICAL);
        conv.addView(convList);
        conv.addView(Ui.buttonRow(this, Ui.secondary(this, "Clear history", v -> {
            Live.clear(this);
            convSignature = "";
            update();
        })));
        p.addView(conv);
        return p;
    }

    private void renderConversations() {
        List<Live.Exchange> list = Live.history();
        String sig = list.size() + ":" + (list.isEmpty() ? 0 : list.get(0).time);
        if (sig.equals(convSignature)) return;
        convSignature = sig;
        convList.removeAllViews();
        convEmpty.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        SimpleDateFormat f = new SimpleDateFormat("EEE HH:mm", Locale.US);
        for (int i = 0; i < list.size(); i++) {
            Live.Exchange e = list.get(i);
            if (i > 0) convList.addView(Ui.divider(this));
            String meta = f.format(new Date(e.time)) + String.format(Locale.US, "  ·  %.1f s audio", e.audioSeconds)
                    + (e.ms > 0 ? "  ·  answered in " + BridgeService.fmtMs(e.ms) : "") + (e.resent ? "  ·  resent" : "");
            TextView m = Ui.text(this, meta, 12, e.ok ? Ui.DIM : Ui.WARN, false);
            convList.addView(m);
            if (!e.you.isEmpty()) {
                TextView you = Ui.text(this, "You  " + e.you, 14.5f, Ui.TEXT, false);
                you.setPadding(0, dp(4), 0, 0);
                convList.addView(you);
            }
            TextView her = Ui.text(this, "Hermes  " + e.reply, 14.5f, e.ok ? Ui.ACCENT : Ui.WARN, false);
            her.setPadding(0, dp(4), 0, 0);
            convList.addView(her);
        }
    }

    // ------------------------------------------------------------------------------------------- sensors
    private View sensorsPage() {
        LinearLayout p = page();

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout bat = Ui.card(this, "Battery");
        batteryValue = Ui.text(this, "–", 30, Ui.TEXT, true);
        batteryMeta = Ui.text(this, "", 12, Ui.DIM, false);
        bat.addView(batteryValue);
        bat.addView(batteryMeta);
        bat.addView(Ui.buttonRow(this, Ui.secondary(this, "Refresh", v -> BridgeService.readBattery())));
        LinearLayout st = Ui.card(this, "Steps today");
        stepsValue = Ui.text(this, "–", 30, Ui.TEXT, true);
        stepsMeta = Ui.text(this, "", 12, Ui.DIM, false);
        st.addView(stepsValue);
        st.addView(stepsMeta);
        st.addView(Ui.buttonRow(this, Ui.secondary(this, "Refresh", v -> BridgeService.readSteps())));
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half2.setMarginStart(dp(12));
        top.addView(bat, half);
        top.addView(st, half2);
        p.addView(top);

        LinearLayout hr = Ui.card(this, "Heart rate");
        hrValue = Ui.text(this, "–", 30, Ui.TEXT, true);
        hrMeta = Ui.text(this, "Wear the watch, then start. The first value takes about 10 s.", 12, Ui.DIM, false);
        hr.addView(hrValue);
        hr.addView(hrMeta);
        hrButton = Ui.primary(this, "Start", v -> BridgeService.setHeartRate(!Live.heartRateOn));
        hr.addView(Ui.buttonRow(this, hrButton));
        p.addView(hr);

        LinearLayout ac = Ui.card(this, "Accelerometer");
        bars = new Ui.AxisBars(this);
        ac.addView(bars);
        accelMeta = Ui.text(this, "", 12, Ui.DIM, false);
        accelMeta.setPadding(0, dp(6), 0, 0);
        ac.addView(accelMeta);
        accelButton = Ui.primary(this, "Start", v -> BridgeService.setAccel(!Live.accelOn));
        ac.addView(Ui.buttonRow(this, accelButton));
        p.addView(ac);

        LinearLayout note = Ui.card(this, null);
        note.addView(Ui.text(this, "Live sensors switch off by themselves after 2 minutes, or when you leave this tab, "
                + "so the watch's sensor light never stays on. If a sensor shows nothing, check the Gadgetbridge filter "
                + "in Settings.", 12.5f, Ui.DIM, false));
        p.addView(note);
        return p;
    }

    private void stopSensorsQuietly() {
        if (Live.heartRateOn) BridgeService.setHeartRate(false);
        if (Live.accelOn) BridgeService.setAccel(false);
    }

    // --------------------------------------------------------------------------------------------- debug
    private View debugPage() {
        LinearLayout p = page();

        LinearLayout tools = Ui.card(this, "Tools");
        longTextButton = Ui.secondary(this, "Long text test", v -> {
            BridgeService.testLongReply = !BridgeService.testLongReply;
            BridgeLog.add(BridgeService.testLongReply
                    ? "Long text test ON: your next question gets a numbered test text instead of Hermes."
                    : "Long text test cancelled.");
            update();
        });
        verboseButton = Ui.secondary(this, "Raw log", v -> {
            BridgeService.verbose = !BridgeService.verbose;
            Prefs.get(this).edit().putBoolean(Prefs.VERBOSE, BridgeService.verbose).apply();
            BridgeLog.add(BridgeService.verbose ? "Raw log ON (watch traffic in hex)" : "Raw log OFF");
            update();
        });
        tools.addView(Ui.buttonRow(this,
                Ui.secondary(this, "Test Hermes", v -> testHermes()),
                Ui.secondary(this, "Resend last", v -> BridgeService.resendLast()),
                Ui.secondary(this, "Play last", v -> playLast())));
        tools.addView(Ui.buttonRow(this,
                Ui.secondary(this, "Buzz watch", v -> BridgeService.buzz()),
                Ui.secondary(this, "Notify watch", v -> BridgeService.testNotification(this,
                        "Hello from Hermes Watch at " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()))),
                longTextButton));
        tools.addView(Ui.buttonRow(this,
                verboseButton,
                Ui.secondary(this, "Copy log", v -> copy("Hermes Watch log", BridgeLog.dump())),
                Ui.secondary(this, "Clear log", v -> {
                    BridgeLog.clear();
                    logView.setText("");
                })));
        p.addView(tools);

        LinearLayout logCard = Ui.card(this, "Log");
        logScroll = new ScrollView(this);
        logView = Ui.text(this, "", 11.5f, 0xFFB9C3CE, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logScroll.addView(logView);
        logCard.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        p.addView(logCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return p;
    }

    private void scrollLogDown() {
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void playLast() {
        File f = BridgeService.lastRecording(this);
        if (f == null) {
            BridgeLog.add("Play: no recording yet");
            return;
        }
        try {
            if (player != null) player.release();
            player = new MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            player.start();
            BridgeLog.add("Playing " + f.getName());
        } catch (Exception e) {
            BridgeLog.add("Play failed: " + e);
        }
    }

    private void copy(String label, String text) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(label, text));
        BridgeLog.add("Copied " + label.toLowerCase(Locale.US));
    }

    /** GET <scheme>://<host>[:port]/health on the Hermes gateway. */
    private void testHermes() {
        final String u = Prefs.get(this).getString(Prefs.URL, "").trim();
        if (u.isEmpty()) {
            BridgeLog.add("Test: set the Hermes URL in Settings first");
            return;
        }
        new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try {
                URL base = new URL(u);
                URL health = new URL(base.getProtocol(), base.getHost(), base.getPort(), "/health");
                HttpURLConnection c = (HttpURLConnection) health.openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                int code = c.getResponseCode();
                c.disconnect();
                long ms = System.currentTimeMillis() - t0;
                BridgeLog.add("Test " + health + " -> HTTP " + code + " in " + ms + " ms");
                Live.setHermes(code == 200, code == 200 ? "online (" + ms + " ms)" : "HTTP " + code);
            } catch (Exception e) {
                BridgeLog.add("Test failed: " + e);
                Live.setHermes(false, "unreachable");
            }
        }).start();
    }

    // ------------------------------------------------------------------------------------------ settings
    private View settingsPage() {
        LinearLayout p = page();
        SharedPreferences prefs = Prefs.get(this);

        LinearLayout hermes = Ui.card(this, "Hermes");
        url = Ui.input(this, hermes, "Server URL", "https://your-server/watch/voice", prefs.getString(Prefs.URL, ""), Ui.textUri());
        token = Ui.input(this, hermes, "Token", "shared secret from Hermes", prefs.getString(Prefs.TOKEN, ""),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        wait = Ui.input(this, hermes, "Max wait for an answer, seconds (5–600). Past ~30 s the watch may say \"network busy\"; the answer still goes to WhatsApp",
                String.valueOf(Prefs.DEFAULT_WAIT), String.valueOf(Prefs.waitSeconds(this)), InputType.TYPE_CLASS_NUMBER);
        final Button show = Ui.secondary(this, "Show token", null);
        show.setOnClickListener(v -> {
            boolean hidden = (token.getInputType() & InputType.TYPE_TEXT_VARIATION_PASSWORD) == InputType.TYPE_TEXT_VARIATION_PASSWORD;
            token.setInputType(InputType.TYPE_CLASS_TEXT | (hidden ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            token.setSelection(token.getText().length());
            show.setText(hidden ? "Hide token" : "Show token");
        });
        hermes.addView(Ui.buttonRow(this, show, Ui.primary(this, "Save & start", v -> saveAndCheck())));
        miniLog(hermes);
        p.addView(hermes);

        LinearLayout watch = Ui.card(this, "Watch");
        mac = Ui.input(this, watch, "Bluetooth address (leave empty to detect it automatically)", "auto",
                prefs.getString(Prefs.MAC, Prefs.DEFAULT_MAC), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        p.addView(watch);

        LinearLayout phone = Ui.card(this, "Phone");
        batteryOptStatus = Ui.text(this, "", 14, Ui.TEXT, false);
        phone.addView(batteryOptStatus);
        phone.addView(Ui.buttonRow(this, Ui.secondary(this, "Battery settings", v -> battery())));
        p.addView(phone);

        LinearLayout gb = Ui.card(this, "Gadgetbridge setup");
        gb.addView(Ui.text(this, "In Gadgetbridge → watch settings → Developer settings:\n"
                + "•  Allow GATT interaction through BLE Intent API: ON\n"
                + "•  Broadcast GATT notification Intents: ON\n"
                + "•  BLE Characteristics filter: the text below (voice + sensors)\n"
                + "•  Reconnect the watch after changing it\n"
                + "Optional: Intent API → Allow Debug Commands (for \"Notify watch\").", 13, Ui.DIM, false));
        TextView filter = Ui.text(this, BridgeService.GB_FILTER.replace(",", ",\n"), 11.5f, Ui.TEXT, false);
        filter.setTypeface(Typeface.MONOSPACE);
        filter.setTextIsSelectable(true);
        filter.setBackground(Ui.round(this, Ui.FIELD, 10));
        filter.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.setMargins(0, dp(10), 0, 0);
        gb.addView(filter, flp);
        gb.addView(Ui.buttonRow(this,
                Ui.secondary(this, "Copy filter", v -> copy("Gadgetbridge filter", BridgeService.GB_FILTER)),
                Ui.secondary(this, "Open Gadgetbridge", v -> {
                    Intent i = getPackageManager().getLaunchIntentForPackage(BridgeService.GB);
                    if (i != null) startActivity(i);
                    else BridgeLog.add("Gadgetbridge is not installed");
                })));
        p.addView(gb);

        LinearLayout about = Ui.card(this, "About");
        String version = "?";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        about.addView(Ui.text(this, "Hermes Watch " + version + "\nRecordings: " + BridgeService.recordingsDir(this)
                + "\n(newest 30 are kept)", 12.5f, Ui.DIM, false));
        p.addView(about);
        return p;
    }

    private void save() {
        int w;
        try {
            w = Math.max(5, Math.min(Prefs.MAX_WAIT, Integer.parseInt(wait.getText().toString().trim())));
        } catch (NumberFormatException e) {
            w = Prefs.DEFAULT_WAIT;
        }
        Prefs.get(this).edit()
                .putString(Prefs.URL, url.getText().toString().trim())
                .putString(Prefs.TOKEN, token.getText().toString().trim())
                .putString(Prefs.MAC, mac.getText().toString().trim().toUpperCase(Locale.US))
                .putInt(Prefs.WAIT, w)
                .apply();
        wait.setText(String.valueOf(w));
        String u = url.getText().toString().trim(), t = token.getText().toString().trim();
        BridgeLog.add("Saved: wait " + w + " s, watch " + (mac.getText().toString().trim().isEmpty() ? "auto" : mac.getText().toString().trim().toUpperCase(Locale.US)));
        BridgeLog.add(u.isEmpty() ? "No Hermes URL yet: the watch will only say \"set the Hermes URL\""
                : "Hermes: " + u + (t.isEmpty() ? "  (no token!)" : "  (token " + t.length() + " chars)"));
        if (w > 30) BridgeLog.add("Note: past ~30 s the watch may show \"network busy\"; the answer still goes to WhatsApp");
    }

    /** Save, (re)start the bridge, then check Hermes and the watch, explaining each step in the log. */
    private void saveAndCheck() {
        save();
        BridgeLog.add("Starting the bridge…");
        startBridge();
        final long t0 = System.currentTimeMillis();
        ui.postDelayed(() -> {
            BridgeLog.add("Checking Hermes and the watch…");
            testHermes();
            BridgeService.readBattery();
        }, 1500);
        ui.postDelayed(() -> {
            if (Live.batteryTime >= t0) {
                BridgeLog.add("Watch: connected through Gadgetbridge (battery " + Live.battery + "%)");
                BridgeLog.add("All set. Open Alexa on the watch and talk.");
            } else {
                BridgeLog.add("Watch: no answer. Is it connected in Gadgetbridge, and is the BLE filter set "
                        + "(see Gadgetbridge setup below)?");
            }
        }, 5000);
    }

    private void startBridge() {
        Prefs.get(this).edit().putBoolean(Prefs.ENABLED, true).apply();
        Intent i = new Intent(this, BridgeService.class);
        if (BridgeService.running) stopService(i);
        startForegroundService(i);
        ui.postDelayed(this::update, 300);
    }

    private void stopBridge() {
        Prefs.get(this).edit().putBoolean(Prefs.ENABLED, false).apply();
        BridgeLog.add("Stopping the bridge: the watch's Alexa button won't reach Hermes until you start it again");
        stopService(new Intent(this, BridgeService.class));
        ui.postDelayed(this::update, 300);
    }

    private void battery() {
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } else {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        }
    }

    // ============================================================================================ refresh
    private void update() {
        boolean on = BridgeService.running;
        long last = BridgeService.lastWatchData;
        boolean configured = !Prefs.get(this).getString(Prefs.URL, "").trim().isEmpty();
        boolean unrestricted = getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());

        String state = Live.watchState;
        headerStatus.setText(!on ? "Bridge is off"
                : "listening".equals(state) ? "Listening to the watch…"
                : "thinking".equals(state) ? "Waiting for Hermes…"
                : "Ready  ·  open Alexa on the watch and talk");

        if (tab == 0) {
            setupHint.setVisibility(configured ? View.GONE : View.VISIBLE);
            Ui.setStatus(this, stBridge, on ? Ui.GOOD : Ui.BAD, on ? "Running" : "Stopped");
            if (!on) Ui.setStatus(this, stWatch, Ui.DIM, "–");
            else if (last == 0) Ui.setStatus(this, stWatch, Ui.WARN, "no data from Gadgetbridge yet");
            else Ui.setStatus(this, stWatch, System.currentTimeMillis() - last < 15 * 60_000 ? Ui.GOOD : Ui.WARN,
                    "last data " + Ui.ago(last));
            Ui.setStatus(this, stHermes, !configured ? Ui.WARN : Live.hermesStatusTime == 0 ? Ui.DIM
                            : Live.hermesOk ? Ui.GOOD : Ui.BAD,
                    !configured ? "not set up" : Live.hermesStatus
                            + (Live.hermesStatusTime > 0 ? "  ·  " + Ui.ago(Live.hermesStatusTime) : ""));
            Ui.setStatus(this, stBackground, unrestricted ? Ui.GOOD : Ui.WARN,
                    unrestricted ? "allowed" : "restricted, fix in Settings");
            bridgeToggle.setText(on ? "Stop bridge" : "Start bridge");
            renderConversations();
        } else if (tab == 1) {
            batteryValue.setText(Live.battery < 0 ? "–" : Live.battery + "%");
            batteryMeta.setText(Live.battery < 0 ? "" : (Live.charging ? "charging  ·  " : "") + Ui.ago(Live.batteryTime));
            stepsValue.setText(Live.steps < 0 ? "–" : String.format(Locale.US, "%,d", Live.steps));
            stepsMeta.setText(Live.steps < 0 ? "" : Ui.ago(Live.stepsTime));
            boolean hrFresh = Live.heartRate > 0 && System.currentTimeMillis() - Live.heartRateTime < 30_000;
            hrValue.setText(Live.heartRate < 0 ? "–" : Live.heartRate + " bpm");
            hrValue.setTextColor(hrFresh ? Ui.TEXT : Ui.DIM);
            if (Live.heartRateOn) hrMeta.setText(Live.heartRate < 0 ? "measuring…" : "live  ·  " + Ui.ago(Live.heartRateTime));
            else if (Live.heartRate >= 0) hrMeta.setText("last reading " + Ui.ago(Live.heartRateTime));
            hrButton.setText(Live.heartRateOn ? "Stop" : "Start");
            bars.set(Live.ax, Live.ay, Live.az);
            accelMeta.setText(Live.accelOn ? String.format(Locale.US, "live  ·  %.0f samples/s", Live.accelRate)
                    : "Tilt the watch to see x / y / z in g.");
            accelButton.setText(Live.accelOn ? "Stop" : "Start");
        } else if (tab == 2) {
            longTextButton.setText(BridgeService.testLongReply ? "Long text: ON" : "Long text test");
            verboseButton.setText(BridgeService.verbose ? "Raw log: ON" : "Raw log");
        } else {
            batteryOptStatus.setText(unrestricted
                    ? "Background use is allowed, so Android won't stop the bridge."
                    : "Android may stop the bridge in the background. Tap below and choose Allow.");
        }
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }
}
