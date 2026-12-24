package io.todu.spicture;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;

import java.util.Locale;

/** 只为应用文案选择资源，不改变文件路径、排序键或网络协议使用的系统区域设置。 */
public final class AppLanguage extends Application {
    private static final String KEY = "uiLanguage";
    private static final String[] OPTIONS = {"auto", "zh-CN", "zh-HK", "en", "ja", "ko"};
    private static AppLanguage app;
    private static volatile Context localized;
    private SharedPreferences preferences;

    @Override public void onCreate() {
        super.onCreate();
        app = this;
        preferences = getSharedPreferences("gallery", MODE_PRIVATE);
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        // 折叠、旋转或切换深浅模式时，配置上下文由系统更新，无需重新创建。
        synchronized (AppLanguage.class) {
            if (localized != null && selected() == 0 && !resolve(0, config.getLocales().get(0))
                    .equals(resolve(0, locale()))) localized = null;
        }
    }

    // 语言名称使用各自的文字，方便用户切回熟悉的语言。
    static String[] labels() {
        String[] labels = new String[OPTIONS.length];
        for (int i = 0; i < OPTIONS.length; i++) {
            labels[i] = switch (OPTIONS[i]) {
                case "auto" -> tr(R.string.ui_auto);
                case "zh-CN" -> tr(R.string.lang_zh_cn);
                case "zh-HK" -> tr(R.string.ui_language_zh_hk);
                default -> {
                    Locale language = Locale.forLanguageTag(OPTIONS[i]);
                    yield language.getDisplayLanguage(language);
                }
            };
        }
        return labels;
    }

    static int selected() {
        String choice = app.preferences.getString(KEY, OPTIONS[0]);
        for (int i = 1; i < OPTIONS.length; i++)
            if (OPTIONS[i].equals(choice)) return i;
        return 0;
    }

    // 自动和手动模式可能对应同一种语言，此时只需更新选项显示。
    static synchronized boolean select(int index) {
        Locale device = app.getResources().getConfiguration().getLocales().get(0);
        boolean changed = !resolve(selected(), device).equals(resolve(index, device));
        app.preferences.edit().putString(KEY, OPTIONS[index]).apply();
        if (changed) localized = null;
        return changed;
    }

    // 取设备首选语言。显式文字体系优先于地区，例如使用简体字的香港设备。
    static String resolve(int choice, Locale device) {
        if (choice != 0) return OPTIONS[choice];
        for (String tag : OPTIONS)
            if (tag.equals(device.getLanguage())) return tag;
        if ("zh".equals(device.getLanguage())) {
            if ("Hant".equals(device.getScript())) return "zh-HK";
            if (device.getScript().isEmpty()) {
                String country = device.getCountry();
                if ("HK".equals(country) || "MO".equals(country) || "TW".equals(country)) return "zh-HK";
            }
        }
        return "zh-CN";
    }

    // 后台备份消息和前台共用同一套资源，首次使用或语言变化时才创建。
    static Context context() {
        Context current = localized;
        if (current != null) return current;
        synchronized (AppLanguage.class) {
            if (localized == null) {
                Locale device = app.getResources().getConfiguration().getLocales().get(0);
                var config = new Configuration();
                config.setLocale(Locale.forLanguageTag(resolve(selected(), device)));
                localized = app.createConfigurationContext(config);
            }
            return localized;
        }
    }

    private static Resources resources() {
        return context().getResources();
    }

    static Locale locale() {
        return resources().getConfiguration().getLocales().get(0);
    }

    static String tr(int id) {
        return resources().getString(id);
    }

    static String tr(int id, Object... args) {
        return resources().getString(id, args);
    }

    static String document(String path) {
        if (!path.startsWith("about/")) return path;
        String tag = resolve(0, locale());
        return "zh-CN".equals(tag) ? path : tag + "/" + path;
    }
}
