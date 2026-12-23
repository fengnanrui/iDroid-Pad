// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.widget.EditText;
import android.view.ViewGroup;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * The app's settings: what the launcher's shortcut opens (a long press on the app's icon,
 * res/xml/shortcuts.xml). Checking for a new version (UpdateCheck), reporting a problem on
 * GitHub, about the app, and the licenses. A task of its
 * own (AndroidManifest.xml), so that opening it leaves iOS's where it is.
 */
public final class SettingsActivity extends Activity {
    private enum Page { MAIN, DEVICE, DISPLAY, CONTROLS, APPS, HARDWARE, LANGUAGE, SUPPORT, ABOUT, LICENSES, TEXT }
    private Ui ui;
    private int WHITE, GREY, GREEN, RED;
    private android.animation.ValueAnimator revealAnim;
    private View revealTarget;
    private android.graphics.drawable.Drawable revealRestoreBg;
    static final String SITE = "https://idroid.run";
    static final String SOURCE = "https://github.com/" + UpdateCheck.REPO;

    private static final String EXTRA_PAGE = "page";
    private static final String EXTRA_FOCUS = "focus";
    private static final String EXTRA_TEXT_ASSET = "text";

    private Page page = Page.MAIN;
    private String homeQuery = "";
    private String focusSetting;
    private TextView homeEmpty;
    private LinearLayout homeResults;
    private EditText homeSearchInput;
    private final java.util.List<SearchEntry> searchIndex = new java.util.ArrayList<>();
    private int appliedThemeMode;
    private boolean appliedMonet;
    private Device appliedDevice;
    private ImageView back;
    private TextView title;
    private String textAsset;
    private LinearLayout body;
    private ScrollView scroll;
    private TextView updateDetail, logsDetail;
    private Dialogs.Modal crashes;

    @Override protected void onStop() {
        if (crashes != null) crashes.dismiss();
        super.onStop();
    }
    private boolean checking, collecting;

    @Override
    protected void attachBaseContext(android.content.Context base) {
        appliedThemeMode = ThemePrefs.mode(base);
        appliedMonet = ThemePrefs.monet(base);
        // Keep both user choices: uiMode comes from ThemePrefs, the locale from AppLanguage.
        super.attachBaseContext(AppLanguage.wrap(ThemePrefs.wrap(base)));
    }

    @Override
    protected void onCreate(Bundle saved) {
        if (ThemePrefs.monet(this)) setTheme(R.style.Theme_Idroid_Monet);
        super.onCreate(saved);
        appliedDevice = Device.current(this);
        ui = new Ui(this);
        WHITE = ui.textPrimary;
        GREY = ui.textSecondary;
        GREEN = ui.ok;
        RED = ui.error;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(64));
        bar.setPadding(dp(8), dp(8), dp(16), dp(8));
        back = new ImageView(this);
        back.setImageResource(R.drawable.ic_ui_back);
        back.setColorFilter(WHITE);
        back.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        back.setPadding(dp(12), dp(12), dp(12), dp(12));
        back.setContentDescription(getString(R.string.back));
        back.setOnClickListener(v -> goBack());
        android.graphics.drawable.RippleDrawable backRipple = new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf((WHITE & 0x00FFFFFF) | 0x22000000), null,
                new android.graphics.drawable.ColorDrawable(WHITE));
        back.setBackground(backRipple);
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        title = new TextView(this);
        title.setTextSize(22);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(dp(8), 0, 0, 0);
        bar.addView(title);
        root.addView(bar);

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(4), dp(16), dp(24));
        scroll.addView(body);
        ui.column(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        if (saved != null) {
            page = parsePage(saved.getString("page", Page.MAIN.name()));
            if (!available(page)) page = Page.MAIN;
            textAsset = saved.getString("text");
            homeQuery = saved.getString("query", "");
        } else {
            Intent intent = getIntent();
            if (intent != null && intent.hasExtra(EXTRA_PAGE)) {
                page = parsePage(intent.getStringExtra(EXTRA_PAGE));
                if (!available(page)) page = Page.MAIN;
                textAsset = intent.getStringExtra(EXTRA_TEXT_ASSET);
                focusSetting = intent.getStringExtra(EXTRA_FOCUS);
                intent.removeExtra(EXTRA_FOCUS);
            }
        }
        render();
        if (focusSetting != null) {
            String wanted = focusSetting;
            focusSetting = null;
            scroll.postDelayed(() -> revealSetting(wanted), 180);
        }
    }

    private static Page parsePage(String name) {
        if (name == null) return Page.MAIN;
        try {
            return Page.valueOf(name);
        } catch (IllegalArgumentException e) {
            return Page.MAIN;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page.name());
        out.putString("text", textAsset);
        out.putString("query", homeQuery);
    }

    private void goBack() {
        finish();
    }

    private void go(Page p) {
        go(p, null);
    }

    private void go(Page p, String focusTitle) {
        if (p == Page.MAIN) {
            finish();
            return;
        }
        Intent intent = new Intent(this, SettingsActivity.class);
        intent.putExtra(EXTRA_PAGE, p.name());
        if (focusTitle != null) intent.putExtra(EXTRA_FOCUS, focusTitle);
        if (p == Page.TEXT && textAsset != null) intent.putExtra(EXTRA_TEXT_ASSET, textAsset);
        startActivity(intent);
    }

    private void clearRevealHighlight() {
        if (revealAnim != null) {
            revealAnim.cancel();
            revealAnim = null;
        }
        if (revealTarget != null) {
            revealTarget.setBackground(revealRestoreBg);
            revealTarget = null;
            revealRestoreBg = null;
        }
    }

    /** Bring a search target into view and breathe-highlight it three times. */
    private void revealSetting(String title) {
        View target = findSettingRow(body, "setting:" + title);
        if (target == null) return;
        int top = 0;
        View v = target;
        while (v != null && v != body) {
            top += v.getTop();
            Object parent = v.getParent();
            v = parent instanceof View ? (View) parent : null;
        }
        scroll.smoothScrollTo(0, Math.max(0, top - dp(16)));
        clearRevealHighlight();
        revealTarget = target;
        revealRestoreBg = target.getBackground();
        final int accent = ui.accent;
        final GradientDrawable pulse = new GradientDrawable();
        pulse.setCornerRadius(dp(8));
        pulse.setColor(accent & 0x00FFFFFF);
        target.setBackground(pulse);
        revealAnim = android.animation.ValueAnimator.ofFloat(0f, 1f, 0f, 1f, 0f, 1f, 0f);
        revealAnim.setDuration(1500);
        revealAnim.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        revealAnim.addUpdateListener(a -> {
            int alpha = Math.round((float) a.getAnimatedValue() * 58f);
            pulse.setColor((accent & 0x00FFFFFF) | (alpha << 24));
        });
        revealAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationCancel(android.animation.Animator a) {
                if (revealTarget == target) {
                    target.setBackground(revealRestoreBg);
                    revealTarget = null;
                    revealRestoreBg = null;
                }
            }
            @Override public void onAnimationEnd(android.animation.Animator a) {
                if (revealTarget == target) {
                    target.setBackground(revealRestoreBg);
                    revealTarget = null;
                    revealRestoreBg = null;
                }
                revealAnim = null;
            }
        });
        revealAnim.start();
    }

    private View findSettingRow(ViewGroup parent, String tag) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (tag.equals(child.getTag())) return child;
            if (child instanceof ViewGroup) {
                View found = findSettingRow((ViewGroup) child, tag);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void render() {
        if (isFinishing() || isDestroyed()) return;  // a preference change can outlive the page
        clearRevealHighlight();
        body.removeAllViews();
        body.animate().cancel();
        body.setAlpha(1f);
        body.setScaleX(1f);
        body.setScaleY(1f);
        body.setTranslationX(0f);
        body.setTranslationY(0f);
        title.setTextSize(page == Page.MAIN ? 28 : 22);
        title.setTypeface(page == Page.MAIN ? Typeface.DEFAULT_BOLD
                : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(dp(8), 0, 0, 0);
        if (back != null) back.setVisibility(page == Page.MAIN ? View.GONE : View.VISIBLE);
        updateDetail = logsDetail = null;
        homeSearchInput = null;
        switch (page) {
            case MAIN: main(); break;
            case DEVICE: device(); break;
            case DISPLAY: display(); break;
            case CONTROLS: controls(); break;
            case APPS: apps(); break;
            case HARDWARE: hardware(); break;
            case LANGUAGE: language(); break;
            case SUPPORT: support(); break;
            case ABOUT: about(); break;
            case LICENSES: licenses(); break;
            case TEXT: text(); break;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (isFinishing() || shuttingDown) return;
        if (appliedThemeMode != ThemePrefs.mode(this) || appliedMonet != ThemePrefs.monet(this)
                || AppLanguage.needsRefresh(this) || appliedDevice != Device.current(this)) recreate();
    }

    private boolean available(Page p) {
        if (p == Page.CONTROLS) return Device.current(this) == Device.TABLET && MainActivity.hasPip(this);
        return (p != Page.APPS && p != Page.HARDWARE) || Device.current(this) == Device.TABLET;
    }

    private void main() {
        title.setText(R.string.settings_title);
        addHomeSearch();
        searchIndex.clear();
        Device current = Device.current(this);
        LinearLayout g = group(null);
        category(g, Page.DEVICE, R.drawable.ic_ui_home_device, R.string.settings_device,
                current.name + " · " + current.system + " " + current.version,
                current == Device.WATCH ? new int[]{R.string.settings_watch_charger} : new int[0]);
        category(g, Page.DISPLAY, R.drawable.ic_ui_home_display, R.string.settings_cat_display, null,
                R.string.settings_theme, Build.VERSION.SDK_INT >= 31 ? R.string.settings_color_style : 0);
        if (available(Page.CONTROLS))
            category(g, Page.CONTROLS, R.drawable.ic_ui_home_controls, R.string.settings_cat_controls, null,
                    R.string.settings_pip);
        if (available(Page.APPS))
            category(g, Page.APPS, R.drawable.ic_ui_home_apps, R.string.settings_cat_apps, null,
                    R.string.pick_ipa, R.string.ipa_history);
        if (available(Page.HARDWARE))
            category(g, Page.HARDWARE, R.drawable.ic_ui_home_hardware, R.string.settings_cat_hardware, null,
                    R.string.settings_camera);
        category(g, Page.LANGUAGE, R.drawable.ic_ui_home_language, R.string.settings_language,
                AppLanguage.summary(this), R.string.settings_language_app);
        g = group(null);
        category(g, Page.SUPPORT, R.drawable.ic_ui_home_diagnostics, R.string.settings_cat_support, null,
                R.string.settings_feedback, R.string.settings_logs,
                current == Device.TABLET ? R.string.crashes_title : 0);
        category(g, Page.ABOUT, R.drawable.ic_ui_home_update, R.string.settings_cat_about,
                getString(R.string.settings_version, version()), R.string.settings_update, R.string.settings_licenses,
                R.string.about_site, R.string.about_source, R.string.about_releases);
        g = group(null);
        ui.leadingRow(g, R.drawable.ic_ui_home_vm, ui.error, getString(R.string.settings_shutdown_all),
                getString(R.string.settings_shutdown_all_detail), null, v -> confirmShutdownAll());
        searchIndex.add(new SearchEntry(getString(R.string.settings_shutdown_all), "", "", "",
                Page.MAIN, R.drawable.ic_ui_home_vm, ui.error));
        homeResults = group(null);
        homeResults.setVisibility(View.GONE);
        homeEmpty = ui.label(body, getString(R.string.settings_search_empty), 15, ui.textSecondary);
        homeEmpty.setPadding(dp(20), dp(28), dp(20), 0);
        homeEmpty.setVisibility(View.GONE);
        filterHome(homeQuery);
    }

    private void addHomeSearch() {
        LinearLayout box = new LinearLayout(this);
        box.setTag("home_search");
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(14), 0, dp(14), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(24));
        bg.setColor(ui.card);
        box.setBackground(bg);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_ui_search);
        icon.setColorFilter(ui.textSecondary);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(19), dp(19));
        iconParams.rightMargin = dp(10);
        box.addView(icon, iconParams);

        EditText query = new EditText(this);
        homeSearchInput = query;
        query.setBackground(null);
        query.setHint(R.string.settings_search_hint);
        query.setHintTextColor(ui.textSecondary);
        query.setTextColor(ui.textPrimary);
        query.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        query.setSingleLine(true);
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        query.setText(homeQuery);
        query.setSelection(homeQuery.length());
        query.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                homeQuery = s.toString();
                filterHome(homeQuery);
            }
        });
        box.addView(query, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        params.topMargin = dp(4);
        params.bottomMargin = dp(10);
        body.addView(box, params);
    }

    /** Filter the home categories in place; rebuilding the search field would dismiss the IME. */
    private void filterHome(String rawQuery) {
        if (homeEmpty == null || homeResults == null) return;
        String q = foldSearch(rawQuery.trim());
        boolean searching = !q.isEmpty();
        int resultCount = searching ? updateSearchResults(q) : 0;
        homeResults.setVisibility(searching ? View.VISIBLE : View.GONE);

        for (int i = 0; i < body.getChildCount(); i++) {
            View child = body.getChildAt(i);
            if (child == homeResults || child == homeEmpty || "home_search".equals(child.getTag())) continue;
            if (!(child instanceof LinearLayout)) continue;
            child.setVisibility(searching ? View.GONE : View.VISIBLE);
            if (!searching) {
                LinearLayout card = (LinearLayout) child;
                for (int j = 0; j < card.getChildCount(); j++) card.getChildAt(j).setVisibility(View.VISIBLE);
            }
        }
        homeEmpty.setVisibility(searching && resultCount == 0 ? View.VISIBLE : View.GONE);
    }

    private int updateSearchResults(String q) {
        homeResults.removeAllViews();
        int shown = 0;
        for (SearchEntry entry : searchIndex) {
            if (!entry.searchText.contains(q)) continue;
            if (shown >= 80) break;
            ui.leadingRow(homeResults, entry.icon, entry.color,
                    entry.title, entry.category, null,
                    v -> openSearchResult(entry.page, entry.targetTitle));
            shown++;
        }
        return shown;
    }

    /**
     * Open a search result. A result that lives on Home itself (the shutdown row) is revealed
     * in place: the query is cleared so the home rows come back, then the row is scrolled to.
     * Routing it through go(Page.MAIN) would finish() this activity and exit Settings, which
     * is only right for a real Back press.
     */
    private void openSearchResult(Page targetPage, String targetTitle) {
        if (targetPage != Page.MAIN) {
            go(targetPage, targetTitle);
            return;
        }
        if (homeSearchInput != null) {
            homeSearchInput.setText("");
        } else {
            homeQuery = "";
            filterHome("");
        }
        if (targetTitle != null) {
            final String wanted = targetTitle;
            scroll.post(() -> revealSetting(wanted));
        }
    }

    /** Case- and accent-insensitive folding so a query reaches translations without exact accents. */
    private static String foldSearch(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "");
        n = n.replace('\u0131', 'i').replace('\u0130', 'i');
        return n.toLowerCase(java.util.Locale.ROOT);
    }


    private void category(LinearLayout group, Page page, int icon, int titleId, String detail, int... rows) {
        String title = getString(titleId);
        ui.leadingRow(group, icon, ui.textSecondary, title, detail, null, v -> go(page));
        searchIndex.add(new SearchEntry(title, detail, "", "", page, icon, ui.textSecondary, null));
        for (int id : rows) if (id != 0)
            searchIndex.add(new SearchEntry(getString(id), title, "", "", page, icon, ui.textSecondary));
    }

    private static final class SearchEntry {
        final String title;
        final String category;
        final String summary;
        final String keywords;
        final String searchText;
        final String targetTitle;
        final Page page;
        final int icon;
        final int color;

        SearchEntry(String title, String category, String summary, String keywords,
                    Page page, int icon, int color) {
            this(title, category, summary, keywords, page, icon, color, title);
        }

        SearchEntry(String title, String category, String summary, String keywords,
                    Page page, int icon, int color, String targetTitle) {
            this.title = title;
            this.category = category;
            this.summary = summary;
            this.keywords = keywords;
            this.searchText = foldSearch(title + ' ' + (category == null ? "" : category) + ' ' + summary + ' ' + keywords);
            this.targetTitle = targetTitle;
            this.page = page;
            this.icon = icon;
            this.color = color;
        }
    }

    private void device() {
        title.setText(R.string.settings_device);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        for (Device d : Device.values()) {
            boolean now = d == current;
            String detail = d.system + " " + d.version + (now ? " · " + getString(R.string.settings_device_current) : "");
            row(g, d.name, detail, v -> { if (!now) switchTo(d); });
        }
        if (current == Device.WATCH) {
            // On a wrist by default: a watch on its charger shows Nightstand mode when left alone.
            boolean on = BatteryLink.watchOnCharger(this);
            ui.switchRow(g, getString(R.string.settings_watch_charger),
                    getString(on ? R.string.settings_watch_charger_on : R.string.settings_watch_charger_off), on,
                    (button, checked) -> {
                        BatteryLink.setWatchOnCharger(this, checked);
                        button.post(this::render);
                    });
        }
    }

    private void display() {
        title.setText(R.string.settings_cat_display);
        // Appearance belongs to this page, as in iOS/HyperOS: the rest of the page changes
        // iDroid's rendering, while these three choices only repaint the Android UI.
        LinearLayout appearance = group(getString(R.string.settings_appearance));
        themePicker(appearance);
        if (Build.VERSION.SDK_INT >= 31) {
            ui.switchRow(appearance, getString(R.string.settings_color_style),
                    getString(R.string.settings_color_style_detail),
                    ThemePrefs.monet(this),
                    (button, checked) -> {
                        if (ThemePrefs.monet(this) == checked) return;
                        ThemePrefs.setMonet(this, checked);
                        recreate();
                    });
        }
    }

    private void controls() {
        title.setText(R.string.settings_cat_controls);
        if (available(Page.CONTROLS)) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            boolean on = prefs.getBoolean(MainActivity.PIP, false);
            ui.switchRow(group(null), getString(R.string.settings_pip),
                    getString(on ? R.string.settings_pip_on : R.string.settings_pip_off), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.PIP, checked).apply();
                        button.post(this::render);
                    });
        }
    }

    private void hardware() {
        title.setText(R.string.settings_cat_hardware);
        android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
        ui.switchRow(group(null), getString(R.string.settings_camera), getString(R.string.settings_camera_detail),
                prefs.getBoolean(MainActivity.CAMERA_ENABLED, true),
                (button, checked) -> prefs.edit().putBoolean(MainActivity.CAMERA_ENABLED, checked).apply());
    }

    private boolean shuttingDown;

    private void confirmShutdownAll() {
        if (shuttingDown) return;
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(R.string.settings_shutdown_all_confirm)
                .setMessage(R.string.settings_shutdown_all_confirm_detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_shutdown_all_action, (dialog, which) -> shutdownAll())
                .show());
    }

    private void shutdownAll() {
        if (shuttingDown) return;
        shuttingDown = true;
        new Thread(() -> {
            Kernel.shutdown();
            runOnUiThread(() -> {
                for (android.app.ActivityManager.AppTask task :
                        getSystemService(android.app.ActivityManager.class).getAppTasks())
                    task.finishAndRemoveTask();
            });
        }, "shutdown-all").start();
    }

    private void themePicker(LinearLayout card) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(14));
        box.setTag("setting:" + getString(R.string.settings_theme));
        TextView themeHeader = ui.label(box, getString(R.string.settings_theme), 16, ui.textPrimary);
        themeHeader.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));

        String[] labels = {
                getString(R.string.theme_system),
                getString(R.string.theme_light),
                getString(R.string.theme_dark)
        };
        final int current = ThemePrefs.mode(this);

        android.widget.FrameLayout segments = new android.widget.FrameLayout(this);
        segments.setClipToOutline(true);
        GradientDrawable track = new GradientDrawable();
        track.setColor(ui.bg);
        track.setCornerRadius(dp(20));
        segments.setBackground(track);

        View thumb = new View(this);
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(dp(17));
        pill.setColor(ui.accent);
        thumb.setBackground(pill);
        android.widget.FrameLayout.LayoutParams thumbParams =
                new android.widget.FrameLayout.LayoutParams(dp(100), dp(34), Gravity.START | Gravity.CENTER_VERTICAL);
        segments.addView(thumb, thumbParams);

        LinearLayout labelRow = new LinearLayout(this);
        labelRow.setOrientation(LinearLayout.HORIZONTAL);
        labelRow.setPadding(dp(3), dp(3), dp(3), dp(3));
        labelRow.setElevation(dp(1));
        TextView[] items = new TextView[labels.length];
        int rippleColor = (ui.textPrimary & 0x00FFFFFF) | 0x1F000000;

        for (int i = 0; i < labels.length; i++) {
            final int mode = i;
            TextView item = new TextView(this);
            item.setText(labels[i]);
            item.setGravity(Gravity.CENTER);
            item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            item.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            item.setContentDescription(labels[i]);
            item.setTextColor(i == current ? ui.bg : ui.textSecondary);
            android.graphics.drawable.RippleDrawable ripple = new android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf(rippleColor), null,
                    new android.graphics.drawable.ColorDrawable(Color.WHITE));
            item.setBackground(ripple);
            item.setOnClickListener(v -> {
                if (ThemePrefs.mode(this) == mode || !thumb.isEnabled()) return;
                thumb.setEnabled(false);
                animateThemeThumb(thumb, items[mode]);
                animateThemeText(items, mode);
                ThemePrefs.setMode(this, mode);
                // Let the thumb finish sliding before the activity is rebuilt with the new
                // resources; the stored mode is applied by attachBaseContext on recreate.
                segments.postDelayed(this::recreate, 170);
            });
            items[i] = item;

            LinearLayout.LayoutParams itemParams =
                    new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1);
            itemParams.leftMargin = i == 0 ? 0 : dp(2);
            itemParams.rightMargin = i == labels.length - 1 ? 0 : dp(2);
            labelRow.addView(item, itemParams);
        }
        segments.addView(labelRow, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));

        segments.post(() -> {
            if (current < 0 || current >= items.length) return;
            View selected = items[current];
            android.view.ViewGroup.LayoutParams lp = thumb.getLayoutParams();
            lp.width = selected.getWidth();
            lp.height = selected.getHeight();
            thumb.setLayoutParams(lp);
            thumb.setX(selected.getLeft());
        });

        LinearLayout.LayoutParams trackParams =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40));
        trackParams.topMargin = dp(12);
        box.addView(segments, trackParams);
        ui.addGroupItem(card, box);
    }

    private void animateThemeThumb(View thumb, View target) {
        thumb.animate().cancel();
        thumb.animate()
                .x(target.getLeft())
                .setDuration(160)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.2f))
                .start();
        android.view.ViewGroup.LayoutParams lp = thumb.getLayoutParams();
        if (lp.width != target.getWidth() || lp.height != target.getHeight()) {
            lp.width = target.getWidth();
            lp.height = target.getHeight();
            thumb.setLayoutParams(lp);
        }
    }

    private void animateThemeText(TextView[] items, int selected) {
        for (int i = 0; i < items.length; i++) {
            final TextView item = items[i];
            int target = i == selected ? ui.bg : ui.textSecondary;
            android.animation.ValueAnimator color = android.animation.ValueAnimator.ofArgb(
                    item.getCurrentTextColor(), target);
            color.setDuration(130);
            color.addUpdateListener(animator ->
                    item.setTextColor((Integer) animator.getAnimatedValue()));
            color.start();
        }
    }

    private void apps() {
        title.setText(R.string.settings_cat_apps);
        LinearLayout g = group(null);
        row(g, getString(R.string.pick_ipa), getString(R.string.ipa_pick_detail, Device.current(this).system),
                v -> startActivity(new Intent(this, PickIpaActivity.class)));
        row(g, getString(R.string.ipa_history), getString(R.string.ipa_history_detail), v -> InstallHistory.show(this));
    }

    private void language() {
        title.setText(R.string.settings_language);
        LinearLayout g = group(null);
        row(g, getString(R.string.settings_language_app), AppLanguage.summary(this), v -> chooseLanguage());
        ui.footer(g, getString(R.string.settings_language_note));
    }

    private void chooseLanguage() {
        String[] labels = AppLanguage.labels(this);
        ui.choose(getString(R.string.settings_language), labels, AppLanguage.selected(this), which -> {
            AppLanguage.save(this, AppLanguage.TAGS[which]);
            recreate();
        });
    }

    private void support() {
        title.setText(R.string.settings_cat_support);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        row(g, getString(R.string.settings_feedback), getString(R.string.settings_feedback_detail), v -> feedback());
        logsDetail = ui.row(g, getString(R.string.settings_logs), getString(R.string.settings_logs_detail),
                R.string.settings_logs_help, v -> shareLogs());
        if (collecting) logsDetail.setText(R.string.logs_collecting);
        if (current == Device.TABLET)
            row(group(getString(R.string.settings_developer_diagnostics)), getString(R.string.crashes_title),
                    getString(R.string.crashes_detail), v -> showCrashes());
    }

    /**
     * Makes the app the other device: the one that runs is powered off, and the app opens
     * again as the other, at the guide's firmware step if that one has none yet. Not while a
     * firmware is downloaded or installed: that is the current device's.
     */
    private void switchTo(Device d) {
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        Dialogs.builder(this)
                .setTitle(getString(R.string.settings_device_switch, d.name))
                .setMessage(getString(R.string.settings_device_switch_detail, Device.current(this).name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        Kernel.switchTo(app, d);
                        runOnUiThread(() -> {
                            startActivity(new android.content.Intent(app, MainActivity.class)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
                            finish();
                        });
                    }, "switch device").start();
                })
                .show();
    }

    private void about() {
        title.setText(R.string.settings_cat_about);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(Gravity.CENTER_HORIZONTAL);
        head.setPadding(0, dp(16), 0, dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        head.addView(icon, new LinearLayout.LayoutParams(dp(88), dp(88)));
        TextView name = label(head, getApplicationInfo().loadLabel(getPackageManager()), 24, WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setPadding(0, dp(10), 0, 0);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        label(head, getString(R.string.settings_version, version()), 14, GREY).setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(head);

        LinearLayout g = group(null);
        updateDetail = row(g, getString(R.string.settings_update), getString(R.string.settings_version, version()), v -> checkUpdate());
        if (checking) updateDetail.setText(R.string.update_checking);
        paragraph(getString(R.string.about_body));
        g = group(null);
        row(g, getString(R.string.about_site), "idroid.run", v -> UpdateCheck.open(this, SITE));
        row(g, getString(R.string.about_source), "github.com/" + UpdateCheck.REPO, v -> UpdateCheck.open(this, SOURCE));
        row(g, getString(R.string.about_releases), null, v -> UpdateCheck.open(this, SOURCE + "/releases"));
        row(g, getString(R.string.settings_licenses), null, v -> go(Page.LICENSES));
        paragraph(getString(R.string.about_firmware));
        paragraph(getString(R.string.about_trademark));
    }

    private void licenses() {
        title.setText(R.string.settings_licenses);
        paragraph(getString(R.string.licenses_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.licenses_gpl), "GPL-3.0-or-later", v -> showText("LICENSE"));
        if (hasAsset("NOTICES.txt"))
            row(g, getString(R.string.licenses_notices), null, v -> showText("NOTICES.txt"));

        g = group(getString(R.string.licenses_components));
        row(g, "reims-vgpu", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/reims-vgpu"));
        row(g, "metal2vulkan", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/metal2vulkan"));
        row(g, "go-apfs", "Apache-2.0", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-apfs"));
        row(g, "lzfse-cgo (LZFSE)", "MIT, BSD-3-Clause", v -> UpdateCheck.open(this, "https://github.com/blacktop/lzfse-cgo"));
        row(g, "go-plist", "BSD", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-plist"));
        row(g, "golang-lru", "MPL-2.0", v -> UpdateCheck.open(this, "https://github.com/hashicorp/golang-lru"));
        row(g, "Go", "BSD-3-Clause", v -> UpdateCheck.open(this, "https://go.dev/LICENSE"));
        row(g, getString(R.string.licenses_robot), "CC BY 3.0",
                v -> UpdateCheck.open(this, "https://developer.android.com/distribute/marketing-tools/brand-guidelines"));
    }

    private void showText(String asset) {
        textAsset = asset;
        go(Page.TEXT);
    }

    private void text() {
        title.setText("LICENSE".equals(textAsset) ? R.string.licenses_gpl : R.string.licenses_notices);
        TextView t = label(body, reflow(readAsset(textAsset)), 13, WHITE);
        t.setTextIsSelectable(true);
    }

    /**
     * A license file's lines, broken for a terminal's 80 columns, made into paragraphs that the
     * screen breaks: a line goes on the one before it unless it is blank, or indented (a
     * paragraph's or a section's start), or the one before is blank or a part's heading
     * ("== name", scripts/build-apk.sh).
     */
    static String reflow(String text) {
        StringBuilder out = new StringBuilder();
        String before = "";
        for (String line : text.replace("\r\n", "\n").split("\n", -1)) {
            boolean joins = !before.trim().isEmpty() && !line.trim().isEmpty() && !line.startsWith(" ")
                    && !line.startsWith("\t") && !line.startsWith("==") && !before.startsWith("==");
            if (joins) out.append(' ').append(line.trim());
            else out.append(out.length() > 0 ? "\n" : "").append(line.trim());
            before = line;
        }
        return out.toString();
    }

    // ---- what the rows do ----

    private void checkUpdate() {
        if (checking) return;
        checking = true;
        if (updateDetail != null) {
            updateDetail.setText(R.string.update_checking);
            updateDetail.setTextColor(GREY);
        }
        UpdateCheck.check(this, (newer, error) -> {
            checking = false;
            if (isFinishing() || isDestroyed()) return;
            if (updateDetail != null) {
                if (error != null) {
                    updateDetail.setText(getString(R.string.update_failed, error));
                    updateDetail.setTextColor(RED);
                } else if (newer == null) {
                    updateDetail.setText(getString(R.string.update_latest, version()));
                    updateDetail.setTextColor(GREEN);
                } else {
                    updateDetail.setText(getString(R.string.update_available, newer.version));
                    updateDetail.setTextColor(GREEN);
                }
            }
            if (newer != null) UpdateCheck.offer(this, newer, false);
        });
    }

    /** Read only when opened. No archive, saved history or share intent. */
    private void showCrashes() {
        Device device = Device.current(this);
        if (device != Device.TABLET || crashes != null) return;
        Dialogs.Modal dialog = Dialogs.builder(this).setTitle(R.string.crashes_title)
                .setMessage(R.string.crashes_reading).setPositiveButton(android.R.string.ok, null).show();
        crashes = dialog;
        dialog.setOnDismissListener(d -> crashes = null);
        new Thread(() -> {
            java.util.List<AppCrashes.Entry> entries;
            try {
                entries = AppCrashes.read(new java.io.File(device.home(this), "ikernel.log"));
            } catch (IOException | SecurityException | UnsupportedOperationException e) {
                entries = null;
            }
            final java.util.List<AppCrashes.Entry> found = entries;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !dialog.isShowing()) return;
                if (device != Device.current(this)) { dialog.dismiss(); return; }
                if (found == null) { dialog.setMessage(getString(R.string.crashes_failed)); return; }
                StringBuilder message = new StringBuilder(getString(R.string.crashes_scope,
                        AppCrashes.GROUPS, AppCrashes.LIMIT / 1024));
                if (found.isEmpty()) message.append("\n\n").append(getString(R.string.crashes_empty));
                for (AppCrashes.Entry e : found) {
                    message.append("\n\n").append(getString(e.extension ? R.string.crashes_extension
                            : R.string.crashes_app, e.process, e.signal, e.count));
                }
                dialog.setMessage(message);
            });
        }, "app-crashes").start();
    }

    /** The logs in an archive (LogShare), made on a thread of its own, then the share sheet. */
    private void shareLogs() {
        if (collecting) return;
        collecting = true;
        if (logsDetail != null) {
            logsDetail.setText(R.string.logs_collecting);
            logsDetail.setTextColor(GREY);
        }
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            java.io.File zip = null;
            String error = null;
            try {
                zip = LogShare.collect(app);
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final java.io.File z = zip;
            final String err = error;
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                if (logsDetail != null) {
                    logsDetail.setText(z != null ? getString(R.string.settings_logs_detail) : getString(R.string.logs_failed, err));
                    logsDetail.setTextColor(z != null ? GREY : RED);
                }
                if (z != null) LogShare.share(this, z);
            });
        }, "logs").start();
    }

    /**
     * GitHub's chooser of what to open: the bug form (ISSUE_TEMPLATE/bug.yml), or Discussions
     * for a question or an idea. Not issues/new with a text, which opens a blank issue past the
     * form. The device's facts reach the report in the logs' device.txt.
     */
    private void feedback() {
        UpdateCheck.open(this, SOURCE + "/issues/new/choose");
    }

    /** This device and app, as a Markdown list: the logs' device.txt. */
    static String device(android.content.Context c) {
        StringBuilder s = new StringBuilder();
        s.append("- iDroid: ").append(UpdateCheck.currentVersion(c)).append('\n');
        s.append("- Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) s.append("- SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        else s.append("- Hardware: ").append(Build.HARDWARE).append('\n');
        s.append("- Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        s.append("- ROM: ").append(Build.DISPLAY).append('\n');
        s.append("- Kernel: ").append(Setup.kernelRelease()).append('\n');
        s.append("- Memory: ").append(Setup.bytes(Setup.totalMemory(c))).append('\n');
        Setup.CpuCheck cpu = Setup.checkCpu();
        String missing = cpu.missingRequired;
        s.append("- CPU: ").append(missing == null ? "ok" : missing.isEmpty() ? "not arm64" : "missing " + missing)
                .append(cpu.emulated == null ? "" : ", in software: " + cpu.emulated).append('\n');
        s.append("- Setup: ").append(Setup.needed(c) ? "not done" : "done")
                .append(", firmware ").append(Kernel.hasFirmware(c) ? "installed" : "not installed").append('\n');
        return s.toString();
    }

    private String version() {
        return UpdateCheck.currentVersion(this);
    }

    // ---- the pieces ----

    private int dp(float v) {
        return ui.dp(v);
    }

    private TextView label(LinearLayout parent, CharSequence s, float sp, int color) {
        return ui.label(parent, s, sp, color);
    }

    private void paragraph(CharSequence s) {
        ui.paragraph(body, s);
    }

    /** A card of rows, with a heading above it if one is given. */
    private LinearLayout group(String heading) {
        return ui.card(body, heading);
    }

    /** A row of a card: its label, a line under it if given (returned, to change), and a chevron. */
    private TextView row(LinearLayout group, String label, String detail, View.OnClickListener click) {
        return ui.row(group, label, detail, click);
    }

    private boolean hasAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return getString(R.string.licenses_missing, name);
        }
    }
}
