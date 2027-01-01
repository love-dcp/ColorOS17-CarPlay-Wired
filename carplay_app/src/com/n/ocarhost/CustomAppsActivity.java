package com.n.ocarhost;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import com.n.ocarhost.carui.CarPlayCustomApps;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Phone-side picker for apps shown on the CarPlay screen. */
public class CustomAppsActivity extends Activity {
    private final List<CarPlayCustomApps.AppEntry> allApps = new ArrayList<>();
    private final List<Drawable> allIcons = new ArrayList<>();
    private final List<RowHolder> rows = new ArrayList<>();

    private LinearLayout listContainer;
    private TextView loadingView;
    private TextView emptyView;
    private TextView countBadge;
    private EditText searchBox;
    private ScrollView scrollView;
    private boolean updatingSwitch;

    private static final class RowHolder {
        CarPlayCustomApps.AppEntry entry;
        View view;
        Switch toggle;
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String s, float sp, int color, boolean medium) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        if (medium) v.setTypeface(LiquidButton.TypefaceHelper.medium());
        return v;
    }

    private GradientDrawable roundedBg(float radiusDp, int fillColor, int strokeColor, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(radiusDp));
        g.setColor(fillColor);
        if (strokeDp > 0f) g.setStroke(Math.max(1, dp(strokeDp)), strokeColor);
        return g;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF04070E);
        root.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(26), dp(20), dp(28));

        // Header: back pill + title/subtitle + selected count badge.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LiquidButton back = new LiquidButton(this);
        back.setGlassStyle(0xFFFFFFFF);
        back.setIconKind(LiquidIcons.BACK);
        back.setLabel("");
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(52), dp(46));
        backLp.rightMargin = dp(12);
        header.addView(back, backLp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titles.addView(text("自定义车机应用", 24f, 0xF5FFFFFF, true));
        TextView subtitle = text("勾选要在 CarPlay 桌面显示的手机应用（即时生效）",
                12f, 0x99FFFFFF, false);
        subtitle.setPadding(0, dp(4), 0, 0);
        titles.addView(subtitle);
        header.addView(titles);

        countBadge = text("已选 0 个", 12f, 0xFF62E6B4, true);
        countBadge.setPadding(dp(11), dp(5), dp(11), dp(5));
        countBadge.setBackground(roundedBg(999f, 0x1F34C759, 0x5534C759, 0.8f));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.leftMargin = dp(8);
        header.addView(countBadge, badgeLp);
        content.addView(header);

        // Search bar.
        searchBox = new EditText(this);
        searchBox.setSingleLine(true);
        searchBox.setHint("搜索应用名称，如 微信 / QQ / 抖音");
        searchBox.setHintTextColor(0x66FFFFFF);
        searchBox.setTextColor(0xF2FFFFFF);
        searchBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        searchBox.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchBox.setPadding(dp(16), dp(12), dp(16), dp(12));
        searchBox.setBackground(roundedBg(20f, 0x14FFFFFF, 0x26FFFFFF, 0.8f));
        searchBox.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyFilter(s == null ? "" : s.toString());
            }
        });
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = dp(16);
        content.addView(searchBox, searchLp);

        loadingView = text("正在加载应用列表…", 13.5f, 0x99FFFFFF, false);
        loadingView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams loadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        loadLp.topMargin = dp(28);
        content.addView(loadingView, loadLp);

        emptyView = text("未找到匹配的应用", 13.5f, 0x88FFFFFF, false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(View.GONE);
        LinearLayout.LayoutParams emptyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        emptyLp.topMargin = dp(28);
        content.addView(emptyView, emptyLp);

        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        listLp.topMargin = dp(14);
        content.addView(listContainer, listLp);

        scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.addView(content);
        root.addView(scrollView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        updateCountBadge();
        startLoad();
    }

    private void startLoad() {
        final android.content.Context appCtx = getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final List<CarPlayCustomApps.AppEntry> loaded =
                        CarPlayCustomApps.queryLaunchableApps(appCtx);
                final Drawable[] icons = new Drawable[loaded.size()];
                for (int i = 0; i < loaded.size(); i++) {
                    try {
                        icons[i] = appCtx.getPackageManager()
                                .getApplicationIcon(loaded.get(i).pkg);
                    } catch (Throwable ignored) {
                        icons[i] = null;
                    }
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        allApps.clear();
                        allIcons.clear();
                        for (int i = 0; i < loaded.size(); i++) {
                            allApps.add(loaded.get(i));
                            allIcons.add(icons[i]);
                        }
                        loadingView.setVisibility(View.GONE);
                        buildRows();
                        applyFilter(searchBox.getText() == null
                                ? "" : searchBox.getText().toString());
                        updateCountBadge();
                    }
                });
            }
        }, "custom-apps-load");
        t.setDaemon(true);
        t.start();
    }

    private void buildRows() {
        listContainer.removeAllViews();
        rows.clear();
        final int[] fallbackColors = {
                0xFF0A84FF, 0xFF34C759, 0xFFFF9500, 0xFFFF375F,
                0xFFAF52DE, 0xFF5AC8FA, 0xFF5856D6, 0xFF00C7BE
        };
        for (int i = 0; i < allApps.size(); i++) {
            final CarPlayCustomApps.AppEntry entry = allApps.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            row.setBackground(roundedBg(18f, 0x12FFFFFF, 0x20FFFFFF, 0.8f));

            ImageView icon = new ImageView(this);
            icon.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            Drawable d = i < allIcons.size() ? allIcons.get(i) : null;
            if (d != null) {
                icon.setImageDrawable(d);
            } else {
                int color = fallbackColors[Math.abs(entry.pkg.hashCode())
                        % fallbackColors.length];
                GradientDrawable fb = roundedBg(13f, color, 0, 0f);
                icon.setBackground(fb);
            }
            row.addView(icon);

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textsLp.leftMargin = dp(12);
            textsLp.rightMargin = dp(10);
            TextView name = text(entry.label, 15f, 0xF2FFFFFF, true);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(name);
            TextView pkg = text(entry.pkg, 10.5f, 0x7AFFFFFF, false);
            pkg.setSingleLine(true);
            pkg.setEllipsize(android.text.TextUtils.TruncateAt.END);
            pkg.setPadding(0, dp(3), 0, 0);
            texts.addView(pkg);
            row.addView(texts);

            final Switch toggle = new Switch(this);
            toggle.setChecked(entry.enabled);
            ColorStateList track = new ColorStateList(
                    new int[][]{
                            new int[]{android.R.attr.state_checked},
                            new int[]{}
                    },
                    new int[]{0xFF34C759, 0x44FFFFFF});
            ColorStateList thumb = new ColorStateList(
                    new int[][]{
                            new int[]{android.R.attr.state_checked},
                            new int[]{}
                    },
                    new int[]{0xFFFFFFFF, 0xFFE5E5EA});
            toggle.setTrackTintList(track);
            toggle.setThumbTintList(thumb);
            toggle.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton buttonView,
                                             boolean isChecked) {
                    if (updatingSwitch) return;
                    boolean now = CarPlayCustomApps.togglePackage(
                            CustomAppsActivity.this, entry.pkg);
                    entry.enabled = now;
                    if (buttonView.isChecked() != now) {
                        updatingSwitch = true;
                        buttonView.setChecked(now);
                        updatingSwitch = false;
                    }
                    updateCountBadge();
                }
            });
            row.addView(toggle);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggle.toggle();
                }
            });

            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(9);
            listContainer.addView(row, rowLp);

            RowHolder holder = new RowHolder();
            holder.entry = entry;
            holder.view = row;
            holder.toggle = toggle;
            rows.add(holder);
        }
    }

    private void applyFilter(String rawQuery) {
        String q = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.getDefault());
        int visible = 0;
        for (int i = 0; i < rows.size(); i++) {
            RowHolder h = rows.get(i);
            String label = h.entry.label == null ? "" : h.entry.label.toLowerCase(Locale.getDefault());
            String pkg = h.entry.pkg == null ? "" : h.entry.pkg.toLowerCase(Locale.getDefault());
            boolean match = q.length() == 0 || label.contains(q) || pkg.contains(q);
            h.view.setVisibility(match ? View.VISIBLE : View.GONE);
            if (match) visible++;
        }
        if (allApps.size() == 0) {
            emptyView.setVisibility(View.GONE);
        } else {
            emptyView.setVisibility(visible == 0 ? View.VISIBLE : View.GONE);
        }
    }

    private void updateCountBadge() {
        if (countBadge == null) return;
        int count = CarPlayCustomApps.getEnabledPackages(this).size();
        countBadge.setText("已选 " + count + " 个");
    }
}
