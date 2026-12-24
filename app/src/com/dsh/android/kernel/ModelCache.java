package com.dsh.android.kernel;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型列表缓存：按接口地址（base）存一份，聊天页的模型弹层与设置页的模型区共用同一份数据，
 * 谁去读取/更新，另一边都能看到最新结果。
 */
public final class ModelCache {

    private ModelCache() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(C.SP_NAME, Context.MODE_PRIVATE);
    }

    private static String norm(String base) {
        if (base == null) return "";
        String b = base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    private static String keyFor(String base) {
        return "models::" + norm(base);
    }

    /** 取某一套接口缓存的模型列表；没有缓存返回空列表。 */
    public static List<String> get(Context c, String base) {
        List<String> out = new ArrayList<String>();
        try {
            SharedPreferences sp = prefs(c);
            String raw = sp.getString(keyFor(base), "");
            if (raw == null || raw.length() == 0) {
                // 兼容旧缓存：当前生效接口沿用 "models_cache"
                String curBase = new SessionStore(c).activeBase();
                if (norm(base).length() > 0 && norm(base).equals(norm(curBase))) {
                    raw = sp.getString("models_cache", "");
                }
            }
            if (raw == null || raw.length() == 0) return out;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                String id = arr.optString(i, "");
                if (id != null && id.length() > 0) out.add(id);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** 写入某一套接口的模型列表；如果它就是当前生效接口，同步更新 "models_cache"。 */
    public static void put(Context c, String base, List<String> models) {
        try {
            SharedPreferences sp = prefs(c);
            JSONArray arr = new JSONArray();
            if (models != null) {
                for (int i = 0; i < models.size(); i++) arr.put(models.get(i));
            }
            SharedPreferences.Editor e = sp.edit();
            e.putString(keyFor(base), arr.toString());
            String curBase = new SessionStore(c).activeBase();
            if (norm(base).length() > 0 && norm(base).equals(norm(curBase))) {
                e.putString("models_cache", arr.toString());
            }
            e.apply();
        } catch (Throwable ignored) {}
    }

    /** 清掉某一套接口的缓存（下次强制重新读取时用）。 */
    public static void clear(Context c, String base) {
        try {
            SharedPreferences sp = prefs(c);
            SharedPreferences.Editor e = sp.edit();
            e.remove(keyFor(base));
            String curBase = new SessionStore(c).activeBase();
            if (norm(base).length() > 0 && norm(base).equals(norm(curBase))) {
                e.remove("models_cache");
            }
            e.apply();
        } catch (Throwable ignored) {}
    }
}
