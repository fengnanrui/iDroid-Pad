// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.res.Configuration;
import android.os.LocaleList;

import java.util.Locale;

/** Language of Android screens. The Mini 8 guest keeps its own locale. */
final class AppLanguage {
    private static final String PREFS = "panel";
    private static final String KEY = "language";

    /** BCP 47 tags offered in Settings; "" follows Android (or the app's default). */
    static final String[] TAGS = {"", "en-US", "zh-CN"};
    /** Each language's name in itself; the first is replaced by a translated resource. */
    private static final String[] NATIVE_NAMES = {null, "English", "简体中文"};

    private AppLanguage() { }

    static String saved(Context c) {
        String tag = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "");
        return indexOf(tag) >= 0 ? tag : "";
    }

    static int selected(Context c) {
        return Math.max(0, indexOf(saved(c)));
    }

    static void save(Context c, String tag) {
        int i = indexOf(tag);
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY, i >= 0 ? tag : "").apply();
    }

    static String[] labels(Context c) {
        String[] labels = new String[TAGS.length];
        labels[0] = c.getString(R.string.settings_language_system);
        for (int i = 1; i < TAGS.length; i++) labels[i] = NATIVE_NAMES[i];
        return labels;
    }

    static String summary(Context c) {
        return labels(c)[selected(c)];
    }

    /**
     * The locale the saved app language selects. With no saved language, the unwrapped
     * application context holds the system-resolved locale even when this screen still carries
     * the configuration of a language override that was just cleared.
     */
    static Locale locale(Context c) {
        String tag = saved(c);
        if (!tag.isEmpty()) return Locale.forLanguageTag(tag);
        Context app = c.getApplicationContext();
        Context base = app instanceof android.content.ContextWrapper
                ? ((android.content.ContextWrapper) app).getBaseContext() : app;
        LocaleList all = (base != null ? base : c).getResources().getConfiguration().getLocales();
        return all.isEmpty() ? Locale.getDefault() : all.get(0);
    }

    /** A context whose resources use the chosen language, or base for the system default. */
    static Context wrap(Context base) {
        return wrap(base, saved(base));
    }

    static Context wrap(Context base, String tag) {
        if (tag == null || tag.isEmpty()) return base;
        Locale locale = Locale.forLanguageTag(tag);
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.setLocales(new LocaleList(locale));
        config.setLayoutDirection(locale);
        return base.createConfigurationContext(config);
    }

    /** Whether a screen made before a language change needs to be made again. */
    static boolean needsRefresh(Context c) {
        Locale want = locale(c);
        Locale have = c.getResources().getConfiguration().getLocales().get(0);
        return !have.getLanguage().equals(want.getLanguage())
                || !have.getCountry().equals(want.getCountry());
    }

    private static int indexOf(String tag) {
        if (tag == null) return 0;
        for (int i = 0; i < TAGS.length; i++) if (TAGS[i].equals(tag)) return i;
        return -1;
    }
}
