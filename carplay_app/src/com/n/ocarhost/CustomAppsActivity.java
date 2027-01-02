package com.n.ocarhost;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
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
import com.n.ocarhost.carui.CarPlayIcons;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Phone-side manager for CarPlay desktop order, hidden built-ins and custom apps. */
public class CustomAppsActivity extends Activity {
    private final List<CarPlayCustomApps.AppEntry> allApps = new ArrayList<>();
    private final List<Drawable> allIcons = new ArrayList<>();
    private final List<SectionHolder> sections = new ArrayList<>();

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

    private static final class SectionHolder {
        final String title;
        final TextView header;
        final List<RowHolder> rows = new ArrayList<>();

        SectionHolder(String title, TextView header) {
            this.title = title;
            this.header = header;
        }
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

        // Header: back pill + title/subtitle + selected count badge + reset pill.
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
        TextView subtitle = text("调整桌面顺序、隐藏内置图标或添加第三方应用（即时生效）",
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

        LiquidButton reset = new LiquidButton(this);
        reset.setGlassStyle(0xFFFFFFFF);
        reset.setLabel("恢复默认");
        reset.setTextSizeSp(12f);
        reset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                CarPlayCustomApps.resetLayout(CustomAppsActivity.this);
                reloadApps(true);
            }
        });
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(dp(88), dp(40));
        resetLp.leftMargin = dp(8);
        header.addView(reset, resetLp);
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
        emptyLp.topMargin = dp(16);
        content.addView(emptyView, emptyLp);

        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        listLp.topMargin = dp(8);
        content.addView(listContainer, listLp);

        scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.addView(content);
        root.addView(scrollView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        updateCountBadge();
        reloadApps(false);
    }

    private void reloadApps(final boolean preserveView) {
        final String savedQuery = preserveView && searchBox != null
                ? (searchBox.getText() == null ? "" : searchBox.getText().toString()) : null;
        final int savedScroll = preserveView && scrollView != null
                ? scrollView.getScrollY() : 0;
        final Context appCtx = getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final List<CarPlayCustomApps.AppEntry> loaded =
                        CarPlayCustomApps.queryManagerApps(appCtx);
                final Drawable[] icons = new Drawable[loaded.size()];
                PackageManager pm = appCtx.getPackageManager();
                CarPlayIcons builtinIcons = new CarPlayIcons(appCtx);
                builtinIcons.setDarkMode(true);
                int iconPx = Math.max(32, Math.round(44f
                        * appCtx.getResources().getDisplayMetrics().density));
                for (int i = 0; i < loaded.size(); i++) {
                    try {
                        CarPlayCustomApps.AppEntry e = loaded.get(i);
                        if (e.isBuiltin) {
                            Bitmap bmp = builtinIcons.getIcon(e.builtinId, iconPx);
                            if (bmp != null) {
                                icons[i] = new BitmapDrawable(
                                        appCtx.getResources(), bmp);
                            }
                        } else {
                            icons[i] = pm.getApplicationIcon(e.pkg);
                        }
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
                        String query = savedQuery;
                        if (query == null) {
                            query = searchBox.getText() == null
                                    ? "" : searchBox.getText().toString();
                        }
                        applyFilter(query);
                        updateCountBadge();
                        if (savedQuery != null && scrollView != null) {
                            final int targetY = savedScroll;
                            scrollView.post(new Runnable() {
                                @Override
                                public void run() {
                                    scrollView.scrollTo(0, targetY);
                                }
                            });
                        }
                    }
                });
            }
        }, "custom-apps-load");
        t.setDaemon(true);
        t.start();
    }

    private SectionHolder addSection(String title, boolean showWhenEmpty) {
        TextView header = text(title, 12.5f, 0xA8FFFFFF, true);
        header.setPadding(dp(4), dp(12), dp(4), dp(7));
        header.setTag(Boolean.valueOf(showWhenEmpty));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        listContainer.addView(header, lp);
        SectionHolder sh = new SectionHolder(title, header);
        sections.add(sh);
        return sh;
    }

    private void buildRows() {
        listContainer.removeAllViews();
        sections.clear();
        final int[] fallbackColors = {
                0xFF0A84FF, 0xFF34C759, 0xFFFF9500, 0xFFFF375F,
                0xFFAF52DE, 0xFF5AC8FA, 0xFF5856D6, 0xFF00C7BE
        };
        boolean hasHiddenBuiltins = false;
        for (int i = 0; i < allApps.size(); i++) {
            CarPlayCustomApps.AppEntry e = allApps.get(i);
            if (e.isBuiltin && !e.enabled) {
                hasHiddenBuiltins = true;
                break;
            }
        }

        SectionHolder visibleSection = addSection(
                "已显示在 CarPlay 桌面（可排序 / 隐藏）", true);
        for (int i = 0; i < allApps.size(); i++) {
            if (allApps.get(i).enabled) {
                addRow(i, visibleSection, fallbackColors);
            }
        }
        if (hasHiddenBuiltins) {
            SectionHolder hiddenSection = addSection("已隐藏的内置图标", false);
            for (int i = 0; i < allApps.size(); i++) {
                CarPlayCustomApps.AppEntry e = allApps.get(i);
                if (e.isBuiltin && !e.enabled) {
                    addRow(i, hiddenSection, fallbackColors);
                }
            }
        }
        SectionHolder addAppsSection = addSection("添加手机应用", true);
        for (int i = 0; i < allApps.size(); i++) {
            CarPlayCustomApps.AppEntry e = allApps.get(i);
            if (!e.isBuiltin && !e.enabled) {
                addRow(i, addAppsSection, fallbackColors);
            }
        }
    }

    private TextView makeOrderButton(String glyph, final String key, final int delta) {
        TextView btn = new TextView(this);
        btn.setText(glyph);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        btn.setTextColor(0xE6FFFFFF);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(roundedBg(999f, 0x1AFFFFFF, 0x33FFFFFF, 0.8f));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (CarPlayCustomApps.moveVisibleKey(
                        CustomAppsActivity.this, key, delta)) {
                    reloadApps(true);
                }
            }
        });
        return btn;
    }

    private void addRow(int index, SectionHolder section, final int[] fallbackColors) {
        final CarPlayCustomApps.AppEntry entry = allApps.get(index);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(11), dp(14), dp(11));
        row.setBackground(roundedBg(18f, 0x12FFFFFF, 0x20FFFFFF, 0.8f));

        Drawable d = index < allIcons.size() ? allIcons.get(index) : null;
        View iconView;
        if (d != null) {
            ImageView icon = new ImageView(this);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            icon.setImageDrawable(d);
            iconView = icon;
        } else {
            String seed = entry.isBuiltin ? entry.builtinId : entry.pkg;
            int color = fallbackColors[Math.abs(
                    (seed == null ? "" : seed).hashCode())
                    % fallbackColors.length];
            TextView badge = new TextView(this);
            String label = entry.label == null ? "" : entry.label;
            badge.setText(label.length() > 0 ? label.substring(0, 1) : "A");
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
            badge.setTextColor(0xFFFFFFFF);
            badge.setTypeface(LiquidButton.TypefaceHelper.medium());
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(roundedBg(13f, color, 0, 0f));
            iconView = badge;
        }
        row.addView(iconView, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textsLp.leftMargin = dp(12);
        textsLp.rightMargin = dp(8);
        TextView name = text(entry.label, 15f, 0xF2FFFFFF, true);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(name);
        String subText = entry.isBuiltin
                ? (entry.canHide ? "内置图标 · 可隐藏/排序" : "内置图标 · 常驻桌面")
                : entry.pkg;
        TextView pkg = text(subText, 10.5f, 0x7AFFFFFF, false);
        pkg.setSingleLine(true);
        pkg.setEllipsize(android.text.TextUtils.TruncateAt.END);
        pkg.setPadding(0, dp(3), 0, 0);
        texts.addView(pkg);
        row.addView(texts, textsLp);

        if (entry.enabled) {
            final String key = entry.unifiedKey();
            TextView up = makeOrderButton("▲", key, -1);
            LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(dp(32), dp(32));
            upLp.rightMargin = dp(4);
            row.addView(up, upLp);
            TextView down = makeOrderButton("▼", key, 1);
            LinearLayout.LayoutParams downLp = new LinearLayout.LayoutParams(dp(32), dp(32));
            downLp.rightMargin = dp(6);
            row.addView(down, downLp);
        }

        final Switch toggle;
        if (entry.canHide) {
            toggle = new Switch(this);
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
                    boolean now;
                    if (entry.isBuiltin) {
                        now = CarPlayCustomApps.toggleBuiltinVisible(
                                CustomAppsActivity.this, entry.builtinId);
                    } else {
                        now = CarPlayCustomApps.togglePackage(
                                CustomAppsActivity.this, entry.pkg);
                    }
                    entry.enabled = now;
                    if (buttonView.isChecked() != now) {
                        updatingSwitch = true;
                        buttonView.setChecked(now);
                        updatingSwitch = false;
                    }
                    updateCountBadge();
                    reloadApps(true);
                }
            });
            row.addView(toggle);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggle.toggle();
                }
            });
        } else {
            toggle = null;
            TextView resident = text("常驻", 11.5f, 0x99FFFFFF, true);
            resident.setGravity(Gravity.CENTER);
            resident.setBackground(roundedBg(999f, 0x22FFFFFF, 0x33FFFFFF, 0.8f));
            row.addView(resident, new LinearLayout.LayoutParams(dp(52), dp(28)));
        }

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(9);
        listContainer.addView(row, rowLp);

        RowHolder holder = new RowHolder();
        holder.entry = entry;
        holder.view = row;
        holder.toggle = toggle;
        section.rows.add(holder);
    }

    private void applyFilter(String rawQuery) {
        String q = rawQuery == null ? ""
                : rawQuery.trim().toLowerCase(Locale.getDefault());
        boolean searching = q.length() > 0;
        int visible = 0;
        for (int s = 0; s < sections.size(); s++) {
            SectionHolder section = sections.get(s);
            int sectionVisible = 0;
            for (int i = 0; i < section.rows.size(); i++) {
                RowHolder h = section.rows.get(i);
                String label = h.entry.label == null ? ""
                        : h.entry.label.toLowerCase(Locale.getDefault());
                String pkg = h.entry.pkg == null ? ""
                        : h.entry.pkg.toLowerCase(Locale.getDefault());
                String builtinId = h.entry.builtinId == null ? ""
                        : h.entry.builtinId.toLowerCase(Locale.getDefault());
                boolean match = !searching || label.contains(q)
                        || pkg.contains(q) || builtinId.contains(q);
                h.view.setVisibility(match ? View.VISIBLE : View.GONE);
                if (match) {
                    sectionVisible++;
                    visible++;
                }
            }
            boolean showWhenEmpty = Boolean.TRUE.equals(section.header.getTag());
            boolean showHeader = !searching
                    && (sectionVisible > 0 || showWhenEmpty);
            section.header.setVisibility(showHeader ? View.VISIBLE : View.GONE);
        }
        emptyView.setVisibility(visible == 0 ? View.VISIBLE : View.GONE);
    }

    private void updateCountBadge() {
        if (countBadge == null) return;
        int count = CarPlayCustomApps.getEnabledPackages(this).size();
        countBadge.setText("已选 " + count + " 个");
    }
}
