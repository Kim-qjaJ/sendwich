package app.sendwich;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Small set of native widgets shared between the connection, browser and sharing screens. */
abstract class Screen extends Activity {
    static final int PAPER = 0xfffbf8f1, WHITE = 0xffffffff, INK = 0xff222821, MUTED = 0xff656960,
            LINE = 0xffe2dfd5, SAND = 0xffedeae1, ORANGE = 0xfff47a42, BURNT = 0xffa93910,
            PEACH = 0xffffe6d4, MINT = 0xffdef0df, GREEN = 0xff23633d;
    static final int FULL = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    LinearLayout root;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(PAPER);
        outer.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                outer.setPadding(i.left, i.top, i.right, i.bottom);
            }
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        root = column();
        root.setPadding(dp(18), 0, dp(18), 0);
        outer.addView(root, new FrameLayout.LayoutParams(FULL, FULL, Gravity.CENTER_HORIZONTAL));
        outer.addOnLayoutChangeListener((v, l, t, r, b, pl, pt, pr, pb) -> {
            ViewGroup.LayoutParams lp = root.getLayoutParams();
            int width = r - l > dp(610) ? dp(610) : FULL;
            if (lp.width != width) {
                lp.width = width;
                root.setLayoutParams(lp);
            }
        });
        setContentView(outer);
    }

    int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(FULL, WRAP);
        lp.topMargin = dp(top);
        parent.addView(child, lp);
    }

    void flex(LinearLayout parent, View child, int gap) {
        boolean vertical = parent.getOrientation() == LinearLayout.VERTICAL;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(vertical ? FULL : 0, vertical ? 0 : WRAP, 1);
        if (vertical) lp.topMargin = dp(gap);
        else lp.leftMargin = dp(gap);
        parent.addView(child, lp);
    }

    GradientDrawable surface(int color, int radius, boolean border) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        if (border) bg.setStroke(dp(1), LINE);
        return bg;
    }

    LinearLayout card(LinearLayout parent) {
        LinearLayout view = column();
        view.setBackground(surface(WHITE, 20, true));
        view.setPadding(dp(18), dp(18), dp(18), dp(18));
        add(parent, view, 20);
        return view;
    }

    LinearLayout scrollBody() {
        ScrollView scroller = new ScrollView(this);
        scroller.setVerticalScrollBarEnabled(false);
        LinearLayout page = column();
        page.setPadding(0, dp(4), 0, dp(28));
        scroller.addView(page, FULL, WRAP);
        flex(root, scroller, 2);
        return page;
    }

    TextView label(String value, int size, int color, boolean bold) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        text.setLineSpacing(dp(1), 1.05f);
        return text;
    }

    TextView title(String value) { return label(value, 25, INK, true); }
    TextView caption(String value) { return label(value, 14, MUTED, false); }
    TextView strong(String value) { return label(value, 14, INK, true); }

    Button button(String value, int color, Runnable click) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(value);
        b.setTextSize(15);
        b.setTextColor(color == INK ? WHITE : color == PEACH ? BURNT : INK);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setStateListAnimator(null);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22000000),
                surface(color, 13, color == WHITE), null));
        b.setPadding(dp(11), dp(9), dp(11), dp(9));
        b.setOnClickListener(v -> click.run());
        return b;
    }

    Button link(String value, Runnable click) {
        Button b = button(value, Color.TRANSPARENT, click);
        b.setTextSize(14);
        b.setTextColor(BURNT);
        return b;
    }

    EditText input(String hint, String current, boolean secret) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_VARIATION_URI));
        field.setHint(hint);
        field.setText(current);
        field.setBackground(surface(WHITE, 12, true));
        field.setTextSize(15);
        field.setMinHeight(dp(50));
        field.setTextColor(INK);
        field.setHintTextColor(0xff75776f);
        field.setPadding(dp(13), dp(10), dp(13), dp(10));
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return field;
    }

    void hint(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }
}
