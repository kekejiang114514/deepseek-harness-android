package com.dsh.android.kernel;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * QQ 机器人的「扫码连接」绑定流程。
 *
 * <p>官方 Agent 接入的标准步骤是：创建机器人 → 安装 Agent → 扫码连接。
 * 只填 appId/appSecret 能连上网关并收到 READY，但机器人没有和这个 Agent
 * 建立绑定，控制台会显示「服务未连接」，消息也不会推过来。
 *
 * <p>流程（与 @tencent-connect/qqbot-connector 一致）：
 * <ol>
 *   <li>POST q.qq.com/lite/create_bind_task {key} → task_id</li>
 *   <li>打开 https://q.qq.com/qqbot/openclaw/connect.html?task_id=... 显示二维码</li>
 *   <li>轮询 POST q.qq.com/lite/poll_bind_result {task_id}，status=2 即完成</li>
 *   <li>用 key 解密 bot_encrypt_secret 得到 appSecret</li>
 * </ol>
 */
public final class QqBind {

    private static final String HOST = "https://q.qq.com";

    private QqBind() {}

    /** 一次绑定任务。 */
    public static final class Task {
        public String taskId = "";
        public String key = "";
        public String url = "";
        public String error = "";
        public boolean ok() { return taskId.length() > 0; }
    }

    /** 轮询结果。 */
    public static final class Result {
        public int status = 0;      // 0 none / 1 pending / 2 completed / 3 expired
        public String appId = "";
        public String appSecret = "";
        public String userOpenid = "";
    }

    /** 创建绑定任务，并生成用户要打开的二维码页面地址。 */
    public static Task create() {
        Task t = new Task();
        try {
            byte[] raw = new byte[32];
            new java.security.SecureRandom().nextBytes(raw);
            t.key = b64(raw);

            JSONObject body = new JSONObject();
            body.put("key", t.key);
            JSONObject resp = post("/lite/create_bind_task", body.toString());
            JSONObject data = resp.optJSONObject("data");
            if (resp.optInt("retcode", -1) != 0 || data == null) {
                t.error = "创建绑定任务失败：" + resp.optString("msg", "retcode=" + resp.optInt("retcode"));
                return t;
            }
            t.taskId = data.optString("task_id", "");
            if (t.taskId.length() == 0) {
                t.error = "创建绑定任务失败：没有返回 task_id";
                return t;
            }
            t.url = HOST + "/qqbot/openclaw/connect.html?task_id="
                    + android.net.Uri.encode(t.taskId) + "&source=dshandroid&_wv=2";
        } catch (Throwable e) {
            t.error = "创建绑定任务失败：" + e.getMessage();
        }
        return t;
    }

    /** 轮询一次。status==2 时 appId/appSecret 有效。 */
    public static Result poll(Task t) {
        Result r = new Result();
        try {
            JSONObject body = new JSONObject();
            body.put("task_id", t.taskId);
            JSONObject resp = post("/lite/poll_bind_result", body.toString());
            JSONObject data = resp.optJSONObject("data");
            if (data == null) return r;
            r.status = data.optInt("status", 0);
            if (r.status == 2) {
                r.appId = data.optString("bot_appid", "");
                r.userOpenid = data.optString("user_openid", "");
                r.appSecret = decrypt(data.optString("bot_encrypt_secret", ""), t.key);
            }
        } catch (Throwable ignored) {}
        return r;
    }

    /**
     * 解密服务端用本次 key 加密的 appSecret。
     *
     * <p>格式与 connector 的实现一致：base64 解码后前 12 字节是 IV，
     * 最后 16 字节是 GCM 认证标签，中间是密文。
     */
    public static String decrypt(String encryptedB64, String keyB64) {
        try {
            byte[] key = unb64(keyB64);
            byte[] blob = unb64(encryptedB64);
            if (blob.length <= 28) return "";
            byte[] iv = new byte[12];
            System.arraycopy(blob, 0, iv, 0, 12);
            byte[] tag = new byte[16];
            System.arraycopy(blob, blob.length - 16, tag, 0, 16);
            byte[] ct = new byte[blob.length - 28];
            System.arraycopy(blob, 12, ct, 0, ct.length);

            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(key, "AES"),
                    new javax.crypto.spec.GCMParameterSpec(128, iv));
            c.updateAAD(new byte[0]);
            byte[] out = doFinal(c, ct, tag);
            return out == null ? "" : new String(out, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static byte[] doFinal(javax.crypto.Cipher c, byte[] ct, byte[] tag) {
        try {
            byte[] all = new byte[ct.length + tag.length];
            System.arraycopy(ct, 0, all, 0, ct.length);
            System.arraycopy(tag, 0, all, ct.length, tag.length);
            return c.doFinal(all);
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject post(String path, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(HOST + path).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json");
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = readAll(in);
            if (code >= 400) throw new Exception("HTTP " + code + "：" + text);
            return new JSONObject(text.length() == 0 ? "{}" : text);
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static String b64(byte[] d) {
        return android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP);
    }

    private static byte[] unb64(String s) {
        return android.util.Base64.decode(s, android.util.Base64.NO_WRAP);
    }
}
