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
            // 同时镜像一份到外部目录（Android/data/com.dsh.android/files/run.log），
            // 应用卡死/打不开时也能用文件管理拿到日志。
            try {
                File ext = ctx.getExternalFilesDir(null);
                if (ext != null) {
                    if (!ext.exists()) ext.mkdirs();
                    FileOutputStream fe = new FileOutputStream(new File(ext, FILE), false);
                    fe.write(merged.getBytes("UTF-8"));
                    fe.close();
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /** 把当前日志再发布一份到「下载」目录（Download/DShAndroid/run.log），文件管理器直接能看到。 */
    public static synchronized void publishToDownloads(Context ctx) {
        if (ctx == null) return;
        try {
            if (android.os.Build.VERSION.SDK_INT < 29) return;
            String text = read(ctx);
            if (text.length() == 0) return;
            android.content.ContentResolver cr = ctx.getContentResolver();
            android.net.Uri col = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            String name = "dshandroid-run.log";
            // 删掉旧的那份，避免越积越多
            try {
                android.database.Cursor c = cr.query(col, new String[]{android.provider.MediaStore.Downloads._ID},
                        android.provider.MediaStore.Downloads.DISPLAY_NAME + "=?", new String[]{name}, null);
                if (c != null) {
                    while (c.moveToNext()) {
                        long id = c.getLong(0);
                        try {
                            cr.delete(android.content.ContentUris.withAppendedId(col, id), null, null);
                        } catch (Throwable ignored) {}
                    }
                    c.close();
                }
            } catch (Throwable ignored) {}
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain");
            cv.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/DShAndroid");
            android.net.Uri uri = cr.insert(col, cv);
            if (uri == null) return;
            java.io.OutputStream os = cr.openOutputStream(uri);
            if (os != null) {
                os.write(text.getBytes("UTF-8"));
                os.flush();
                os.close();
            }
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
