package com.dsh.android.kernel;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 本地用量统计：请求次数与 token 消耗。
 *
 * <p>只记录服务端在响应里回传的 usage，不在本地估算——估算出来的数字对不上账单，
 * 反而误导用户。余额另由 {@link Balance} 查询。
 */
public final class UsageStats {

    private static final String K_REQ = "usage_requests";
    private static final String K_PROMPT = "usage_prompt";
    private static final String K_COMPLETION = "usage_completion";

    private UsageStats() {}

    public static void addRequest(Context c) {
        SharedPreferences sp = prefs(c);
        sp.edit().putInt(K_REQ, sp.getInt(K_REQ, 0) + 1).apply();
    }

    public static void addUsage(Context c, long prompt, long completion) {
        if (prompt <= 0 && completion <= 0) return;
        SharedPreferences sp = prefs(c);
        sp.edit()
                .putLong(K_PROMPT, getLong(sp, K_PROMPT) + Math.max(0, prompt))
                .putLong(K_COMPLETION, getLong(sp, K_COMPLETION) + Math.max(0, completion))
                .apply();
    }

    /** 安全读取 long：导入备份或旧版本可能把同一个键存成 Integer/String，直接 getLong 会抛 ClassCastException。 */
    private static long getLong(SharedPreferences sp, String key) {
        try {
            Object v = sp.getAll().get(key);
            if (v instanceof Long) return (Long) v;
            if (v instanceof Integer) return ((Integer) v).longValue();
            if (v instanceof Float) return ((Float) v).longValue();
            if (v instanceof String) {
                try { return Long.parseLong(((String) v).trim()); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    public static int requests(Context c) {
        return prefs(c).getInt(K_REQ, 0);
    }

    public static long promptTokens(Context c) {
        return getLong(prefs(c), K_PROMPT);
    }

    public static long completionTokens(Context c) {
        return getLong(prefs(c), K_COMPLETION);
    }

    public static long totalTokens(Context c) {
        return promptTokens(c) + completionTokens(c);
    }

    public static void reset(Context c) {
        prefs(c).edit().remove(K_REQ).remove(K_PROMPT).remove(K_COMPLETION).apply();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(C.SP_NAME, Context.MODE_PRIVATE);
    }
}
