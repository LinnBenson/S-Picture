package io.todu.spicture;

import android.content.*;
import android.media.AudioManager;
import android.view.*;

/** 触觉反馈遵循系统静音模式和触觉开关。 */
final class TapFeedback {
    static final String HAPTIC = "clickHaptic";
    private final SharedPreferences prefs;
    private final AudioManager audio;

    TapFeedback(Screen screen) {
        prefs = screen.prefs;
        audio = screen.getSystemService(AudioManager.class);
    }

    boolean enabled(String key) {
        return prefs.getBoolean(key, true);
    }

    void change(String key, boolean enabled, View control) {
        prefs.edit().putBoolean(key, enabled).apply();
        tap(control);
    }

    void bind(View view, View.OnClickListener action) {
        view.setSoundEffectsEnabled(false);
        view.setOnClickListener(
                v -> {
                    tap(v);
                    action.onClick(v);
                });
    }

    void tap(View view) {
        if (audio != null && audio.getRingerMode() != AudioManager.RINGER_MODE_SILENT)
            haptic(view, HapticFeedbackConstants.VIRTUAL_KEY);
    }

    void snap(View view) {
        if (audio != null && audio.getRingerMode() != AudioManager.RINGER_MODE_SILENT)
            haptic(view, HapticFeedbackConstants.CLOCK_TICK);
    }

    void hold(View view) {
        if (audio != null && audio.getRingerMode() != AudioManager.RINGER_MODE_SILENT)
            haptic(view, HapticFeedbackConstants.LONG_PRESS);
    }

    private void haptic(View view, int effect) {
        if (!enabled(HAPTIC)) return;
        boolean original = view.isHapticFeedbackEnabled();
        if (!original) view.setHapticFeedbackEnabled(true);
        view.performHapticFeedback(effect);
        if (!original) view.setHapticFeedbackEnabled(false);
    }

    void longClick(View view, View.OnLongClickListener action) {
        view.setHapticFeedbackEnabled(false);
        view.setOnLongClickListener(
                v -> {
                    hold(v);
                    return action.onLongClick(v);
                });
    }
}
