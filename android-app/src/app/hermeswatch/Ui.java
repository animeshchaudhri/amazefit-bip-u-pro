package app.hermeswatch;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small styling kit: dark cards, rounded buttons and inputs, built in code (no XML, no libraries). */
final class Ui {
    static final int BG = 0xFF0E1216, CARD = 0xFF181E25, FIELD = 0xFF222A33, LINE = 0xFF2A333D;
    static final int TEXT = 0xFFE9EDF2, DIM = 0xFF8D99A6, ACCENT = 0xFFF2B33D, ON_ACCENT = 0xFF14181D;
    static final int GOOD = 0xFF4CC38A, BAD = 0xFFE5534B, WARN = 0xFFE5A73A, BLUE = 0xFF5AA9E6;

    private Ui() {
    }

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable round(Context c, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static TextView text(Context c, CharSequence s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    /** A rounded card with an optional small caps title; add children to the returned layout. */
    static LinearLayout card(Context c, String title) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(c, CARD, 18));
        int p = dp(c, 16);
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(c, 12));
        card.setLayoutParams(lp);
        if (title != null) {
            TextView t = text(c, title.toUpperCase(), 11.5f, DIM, true);
            t.setLetterSpacing(0.08f);
            t.setPadding(0, 0, 0, dp(c, 10));
            card.addView(t);
        }
        return card;
    }

    static Button button(Context c, String label, int bg, int fg, View.OnClickListener click) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(fg);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setStateListAnimator(null);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), round(c, bg, 12), null));
        b.setMinHeight(dp(c, 44));
        b.setMinimumHeight(dp(c, 44));
        b.setPadding(dp(c, 12), 0, dp(c, 12), 0);
        b.setOnClickListener(click);
        return b;
    }

    static Button primary(Context c, String label, View.OnClickListener click) {
        return button(c, label, ACCENT, ON_ACCENT, click);
    }

    static Button secondary(Context c, String label, View.OnClickListener click) {
        return button(c, label, FIELD, TEXT, click);
    }

    /** Equal-width buttons side by side. */
    static LinearLayout buttonRow(Context c, View... buttons) {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.setMarginStart(dp(c, 8));
            r.addView(buttons[i], lp);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(c, 8), 0, 0);
        r.setLayoutParams(lp);
        return r;
    }

    static EditText input(Context c, LinearLayout parent, String label, String hint, String value, int type) {
        TextView l = text(c, label, 12.5f, DIM, false);
        l.setPadding(0, dp(c, 6), 0, dp(c, 4));
        parent.addView(l);
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setHintTextColor(0xFF5D6873);
        e.setText(value);
        e.setTextColor(TEXT);
        e.setTextSize(14.5f);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setBackground(round(c, FIELD, 12));
        e.setPadding(dp(c, 12), dp(c, 10), dp(c, 12), dp(c, 10));
        parent.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    static int textUri() {
        return InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
    }

    /** "● label .......... value" status line; returns the value TextView, the dot is its compound drawable. */
    static TextView statusRow(Context c, LinearLayout parent, String label) {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(c, 5), 0, dp(c, 5));
        TextView l = text(c, label, 14, DIM, false);
        r.addView(l, new LinearLayout.LayoutParams(dp(c, 104), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView v = text(c, "…", 14, TEXT, false);
        v.setCompoundDrawablePadding(dp(c, 8));
        r.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(r);
        return v;
    }

    static void setStatus(Context c, TextView v, int color, String s) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        int n = dp(c, 9);
        d.setSize(n, n);
        v.setCompoundDrawablesRelativeWithIntrinsicBounds(d, null, null, null);
        v.setText(s);
    }

    static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(LINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.setMargins(0, dp(c, 10), 0, dp(c, 10));
        v.setLayoutParams(lp);
        return v;
    }

    static String ago(long t) {
        if (t <= 0) return "never";
        long s = (System.currentTimeMillis() - t) / 1000;
        if (s < 2) return "just now";
        if (s < 60) return s + " s ago";
        if (s < 3600) return (s / 60) + " min ago";
        if (s < 86400) return (s / 3600) + " h ago";
        return (s / 86400) + " d ago";
    }

    /** Three horizontal bars for x/y/z acceleration, centred at 0, full scale ±2 g. */
    static final class AxisBars extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), bar = new Paint(Paint.ANTI_ALIAS_FLAG),
                label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] v = new float[3];
        private final int[] colors = {BAD, GOOD, BLUE};
        private final RectF r = new RectF();

        AxisBars(Context c) {
            super(c);
            track.setColor(FIELD);
            label.setColor(DIM);
            label.setTextSize(dp(c, 12));
            label.setTypeface(Typeface.MONOSPACE);
        }

        void set(float x, float y, float z) {
            v[0] = x;
            v[1] = y;
            v[2] = z;
            invalidate();
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), dp(getContext(), 96));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float rowH = getHeight() / 3f, pad = dp(getContext(), 4), lw = dp(getContext(), 86);
            float left = lw, right = getWidth(), mid = (left + right) / 2, half = (right - left) / 2;
            String[] names = {"x", "y", "z"};
            for (int i = 0; i < 3; i++) {
                float top = i * rowH + pad, bot = (i + 1) * rowH - pad, rad = (bot - top) / 2;
                canvas.drawText(String.format(java.util.Locale.US, "%s %+5.2fg", names[i], v[i]), 0,
                        (top + bot) / 2 + label.getTextSize() / 3, label);
                r.set(left, top, right, bot);
                canvas.drawRoundRect(r, rad, rad, track);
                float f = Math.max(-1f, Math.min(1f, v[i] / 2f));
                bar.setColor(colors[i]);
                r.set(Math.min(mid, mid + f * half), top, Math.max(mid, mid + f * half), bot);
                canvas.drawRoundRect(r, rad, rad, bar);
            }
        }
    }
}
