package com.dsh.android.kernel;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;

/**
 * 应用设置备份：把「设置参数 + API Key + 各模块配置」导出成一个 JSON，
 * 可在本应用（或另一台设备）再次导入。
 *
 * <p>凭证（API Key、QQ AppSecret）以明文写入备份文件——跨设备恢复时
 * 本机的 Keystore 解不开别的设备加密的密文，所以只能是明文。
 * 备份文件本身就是敏感文件，导出后请妥善保管。
 */
public final class AppBackup {

    private AppBackup() {}

    public static JSONObject exportAll(Context ctx) {
        JSONObject root = new JSONObject();
        try {
            root.put("app", "DShAndroid");
            root.put("schema", 1);
            root.put("exportedAt", System.currentTimeMillis());
            root.put("version", C.VERSION);

            // 1) 设置项（dshandroid）——api_key 单独放 secrets
            SharedPreferences sp = ctx.getSharedPreferences(C.SP_NAME, Context.MODE_PRIVATE);
            JSONObject settings = new JSONObject();
            Map<String, ?> all = sp.getAll();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                String k = e.getKey();
                if (C.KEY_API_KEY.equals(k)) continue;
                // 本机用量统计与崩溃标记不跟着备份走
                if (k.startsWith("usage_") || "last_crash".equals(k)) continue;
                Object v = e.getValue();
                if (v instanceof Boolean) settings.put(k, v);
                else if (v instanceof Integer) settings.put(k, v);
                else if (v instanceof Long) settings.put(k, v);
                else if (v instanceof Float) settings.put(k, (double) (Float) v);
                else settings.put(k, String.valueOf(v));
            }
            root.put("settings", settings);
            root.put("apiKey", SecureStore.readKey(sp));

            // 2) API 配置档案（含 plaintext key）
            root.put("profiles", new SessionStore(ctx).profiles().toJson());

            // 3) QQ 机器人
            JSONObject qq = new JSONObject();
            qq.put("appId", QqConfig.appId(ctx));
            qq.put("secret", QqConfig.secret(ctx));
            qq.put("enabled", QqConfig.enabled(ctx));
            qq.put("mode", QqConfig.mode(ctx));
            qq.put("allowGroup", QqConfig.allowGroup(ctx));
            qq.put("allowC2c", QqConfig.allowC2c(ctx));
            qq.put("keepHistory", QqConfig.keepHistory(ctx));
            JSONArray wl = new JSONArray();
            java.util.List<String> list = QqConfig.whitelist(ctx);
            for (int i = 0; i < list.size(); i++) wl.put(list.get(i));
            qq.put("whitelist", wl);
            root.put("qq", qq);

            // 4) MCP 与定时任务（原始 JSON 直接带走）
            root.put("mcp", ctx.getSharedPreferences("dsh_mcp", Context.MODE_PRIVATE)
                    .getString("servers", "[]"));
            root.put("schedules", ctx.getSharedPreferences("dsh_schedules", Context.MODE_PRIVATE)
                    .getString("tasks", "{}"));
        } catch (Throwable ignored) {}
        return root;
    }

    /**
     * 导入设置。
     *
     * @return 0 表示成功，否则为错误说明
     */
    /** prefs 里是 long 类型的键。 */
    private static boolean isLongKey(String k) {
        return "usage_prompt".equals(k) || "usage_completion".equals(k)
                || "updater_last_ts".equals(k) || "care_muted_until".equals(k);
    }

    public static String importAll(Context ctx, String json) {
        try {
            JSONObject root = new JSONObject(json);
            if (!"DShAndroid".equals(root.optString("app", "")))
                return "这不是本应用导出的设置备份";
            int schema = root.optInt("schema", 0);
            if (schema <= 0) return "备份文件格式不认识";

            // 1) 设置项
            JSONObject settings = root.optJSONObject("settings");
            if (settings != null) {
                SharedPreferences.Editor ed = ctx.getSharedPreferences(C.SP_NAME,
                        Context.MODE_PRIVATE).edit();
                java.util.Iterator<String> it = settings.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = settings.opt(k);
                    if (v instanceof Boolean) ed.putBoolean(k, (Boolean) v);
                    else if (v instanceof Integer) {
                        // 原本是 long 的键（JSON 解析回来会变小成 int）必须按 long 写回
                        if (isLongKey(k)) ed.putLong(k, ((Integer) v).longValue());
                        else ed.putInt(k, (Integer) v);
                    }
                    else if (v instanceof Long) ed.putLong(k, (Long) v);
                    else if (v instanceof Double) ed.putFloat(k, ((Double) v).floatValue());
                    else ed.putString(k, String.valueOf(v));
                }
                ed.apply();
            }

            // 2) API Key（重新用本机 Keystore 加密）
            String apiKey = root.optString("apiKey", "");
            if (apiKey.length() > 0) {
                SharedPreferences.Editor ed = ctx.getSharedPreferences(C.SP_NAME,
                        Context.MODE_PRIVATE).edit();
                SecureStore.putKey(ed, apiKey);
                ed.apply();
            }

            // 3) 配置档案
            JSONObject profiles = root.optJSONObject("profiles");
            if (profiles != null) {
                Profiles p = Profiles.fromJson(profiles.toString());
                if (!p.items().isEmpty()) {
                    SessionStore ss = new SessionStore(ctx);
                    ss.saveProfiles(p);
                }
            }

            // 4) QQ 机器人
            JSONObject qq = root.optJSONObject("qq");
            if (qq != null) {
                String appId = qq.optString("appId", "");
                String secret = qq.optString("secret", "");
                if (appId.length() > 0 && secret.length() > 0) {
                    QqConfig.save(ctx, appId, secret);
                }
                QqConfig.setEnabled(ctx, qq.optBoolean("enabled", false));
                QqConfig.setMode(ctx, qq.optString("mode", "all"));
                QqConfig.setAllowGroup(ctx, qq.optBoolean("allowGroup", true));
                QqConfig.setAllowC2c(ctx, qq.optBoolean("allowC2c", true));
                QqConfig.setKeepHistory(ctx, qq.optBoolean("keepHistory", true));
                JSONArray wl = qq.optJSONArray("whitelist");
                if (wl != null) {
                    java.util.List<String> out = new java.util.ArrayList<String>();
                    for (int i = 0; i < wl.length(); i++) {
                        String s = wl.optString(i, "");
                        if (s.length() > 0) out.add(s);
                    }
                    QqConfig.setWhitelist(ctx, out);
                }
            }

            // 5) MCP 与定时任务
            if (root.has("mcp")) {
                ctx.getSharedPreferences("dsh_mcp", Context.MODE_PRIVATE).edit()
                        .putString("servers", root.optString("mcp", "[]")).apply();
            }
            if (root.has("schedules")) {
                ctx.getSharedPreferences("dsh_schedules", Context.MODE_PRIVATE).edit()
                        .putString("tasks", root.optString("schedules", "{}")).apply();
            }
            return "";
        } catch (Throwable e) {
            return "导入失败：" + e.getMessage();
        }
    }
}
