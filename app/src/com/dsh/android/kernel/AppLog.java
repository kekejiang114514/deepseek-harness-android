package com.dsh.android.kernel;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 运行日志：应用自身的事件流水，写在私有目录的 run.log。
 *
 * <p>与崩溃记录、压缩日志、QQ 连接日志互补：那些各记一类，这份记
 * 「应用启动了、开始了一轮对话、遇到异常」这类时间线，方便事后回看。
 */
public final class AppLog {

    private static final String FILE = "run.log";
    private static final int MAX_LINES = 1500;

    private AppLog() {}

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), FILE);
    }

    public static synchronized void i(Context ctx, String tag, String msg) {
        if (ctx == null) return;
        try {
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
            String line = ts + " [" + (tag == null ? "" : tag) + "] " + (msg == null ? "" : msg);
            String all = read(ctx);
            String merged = all + line + "\n";
            String[] lines = merged.split("\n");
            if (lines.length > MAX_LINES) {
                StringBuilder sb = new StringBuilder();
                for (int k = lines.length - MAX_LINES; k < lines.length; k++) sb.append(lines[k]).append('\n');
                merged = sb.toString();
            }
            FileOutputStream fo = new FileOutputStream(file(ctx), false);
            fo.write(merged.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) {}
    }

    public static String read(Context ctx) {
        try {
            File f = file(ctx);
            if (!f.exists()) return "";
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    public static String tail(Context ctx, int n) {
        String all = read(ctx);
        if (all.length() == 0) return "";
        String[] lines = all.split("\n");
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, lines.length - n);
        for (int i = from; i < lines.length; i++) sb.append(lines[i]).append('\n');
        return sb.toString();
    }

    public static void clear(Context ctx) {
        try { file(ctx).delete(); } catch (Throwable ignored) {}
    }
}
