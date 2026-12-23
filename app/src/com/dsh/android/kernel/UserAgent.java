package com.dsh.android.kernel;

/** 自定义 User-Agent 的读取（留空用默认 DShAndroid/<版本>）。 */
public final class UserAgent {

    private UserAgent() {}

    public static String get(android.content.Context ctx) {
        try {
            String ua = ctx.getSharedPreferences(C.SP_NAME, android.content.Context.MODE_PRIVATE)
                    .getString(C.KEY_USER_AGENT, "");
            if (ua != null && ua.trim().length() > 0) return ua.trim();
        } catch (Throwable ignored) {}
        return "DShAndroid/" + C.VERSION;
    }
}
