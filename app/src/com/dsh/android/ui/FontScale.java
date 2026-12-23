package com.dsh.android.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

/**
 * 字体大小：通过 fontScale 统一缩放全应用的 SP 文字。
 *
 * <p>界面里所有 TextView 都用 {@code setTextSize(...)}（默认 SP 单位），
 * 所以改 fontScale 一处即可全局生效，不必逐个控件调整。
 */
public final class FontScale {

    private static final String SP = "dshandroid";
    private static final String KEY = "font_scale";

    public static final String[] KEYS = {"sys", "tiny", "small", "std", "medium", "large", "xlarge", "huge"};
    public static final String[] LABELS = {"跟随系统", "很小", "小", "标准", "偏大", "大", "特大", "超大"};
    private static final float[] SCALES = {0f, 0.85f, 0.93f, 1f, 1.10f, 1.22f, 1.36f, 1.55f};

    private FontScale() {}

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    public static String keyOf(Context c) {
        return sp(c).getString(KEY, "sys");
    }

    public static void set(Context c, String key) {
        sp(c).edit().putString(KEY, key).apply();
    }

    /** 当前选定的缩放系数；0 表示跟随系统。 */
    public static float scaleOf(Context c) {
        String k = keyOf(c);
        for (int i = 0; i < KEYS.length; i++) {
            if (KEYS[i].equals(k)) return SCALES[i];
        }
        return 0f;
    }

    /** 在 setContentView 之前调用，把缩放应用到当前 Activity 的资源上。 */
    public static void apply(Context c) {
        try {
            float chosen = scaleOf(c);
            float target = chosen > 0 ? chosen
                    : android.content.res.Resources.getSystem().getConfiguration().fontScale;
            Configuration cfg = c.getResources().getConfiguration();
            if (Math.abs(cfg.fontScale - target) > 0.001f) {
                cfg.fontScale = target;
                c.getResources().updateConfiguration(cfg, c.getResources().getDisplayMetrics());
            }
        } catch (Throwable ignored) {}
    }
}
