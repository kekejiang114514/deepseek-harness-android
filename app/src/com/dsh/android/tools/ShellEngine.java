package com.dsh.android.tools;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.Map;

/**
 * 命令执行：优先用随包带的 busybox（Termux 风格的多合一二进制，ash + wget/tar/unzip/awk/vi 等 300 多个 applet），
 * 找不到时退回系统的 {@code /system/bin/sh}。
 *
 * <p>busybox 作为 native 库（lib/arm64-v8a/libbusybox.so）随包安装，Android 会把它解到
 * 应用可执行的 lib 目录，规避了 Android 10 起对应用私有目录 exec 的限制。
 *
 * <p>权限边界：以本应用身份运行，只能访问应用有权访问的路径；没有 root 就做不了需要 root 的事。
 */
public final class ShellEngine {

    private static final String BB_LIB = "libbusybox.so";
    private static final int MAX_OUTPUT = 20000;
    private static final int DEFAULT_TIMEOUT = 20000;

    private static boolean scanned;
    private static String bbPath;
    private static String appletDir;

    private ShellEngine() {}

    public static final class Result {
        public int exit = -1;
        public String out = "";
        public String err = "";
        public boolean timeout;
        public String error;
    }

    /** 随包带的 busybox 可执行文件路径；没有就返回 null。
     *  busybox 用 argv[0] 的 basename 判断要跑哪个 applet，直接执行 libbusybox.so 会报
     *  “applet not found”，所以先建一个名为 busybox 的软链，再通过软链执行。 */
    public static String busybox(Context ctx) {
        if (scanned) return bbPath;
        scanned = true;
        try {
            File f = new File(ctx.getApplicationInfo().nativeLibraryDir, BB_LIB);
            if (!f.exists() || !f.canExecute()) return null;
            File bin = new File(ctx.getFilesDir(), "bin");
            if (!bin.exists()) bin.mkdirs();
            File link = new File(bin, "busybox");
            if (!link.exists()) {
                try {
                    java.nio.file.Files.createSymbolicLink(link.toPath(), f.toPath());
                } catch (Throwable t) {
                    try {
                        Process p = new ProcessBuilder("/system/bin/ln", "-s",
                                f.getAbsolutePath(), link.getAbsolutePath()).start();
                        p.waitFor();
                    } catch (Throwable ignored) {}
                }
            }
            if (link.exists()) bbPath = link.getAbsolutePath();
        } catch (Throwable ignored) {}
        return bbPath;
    }

    /** busybox 的 applet 软链目录（首次使用时 busybox --install -s 生成），把它放进 PATH。 */
    public static String appletDir(Context ctx) {
        if (appletDir != null) return appletDir;
        String bb = busybox(ctx);
        if (bb == null) return null;
        try {
            File dir = new File(ctx.getFilesDir(), "bbbin");
            if (!dir.exists()) dir.mkdirs();
            if (!new File(dir, "sh").exists()) {
                Process p = new ProcessBuilder(bb, "--install", "-s", dir.getAbsolutePath())
                        .redirectErrorStream(true).start();
                drain(p.getInputStream());
                p.waitFor();
            }
            if (!new File(dir, "awk").exists()) return null;
            appletDir = dir.getAbsolutePath();
        } catch (Throwable t) {
            appletDir = null;
        }
        return appletDir;
    }

    /** 给子进程准备环境变量：PATH（busybox applet 在前）、HOME、TMPDIR、TERM。 */
    public static void applyEnv(Context ctx, ProcessBuilder pb) {
        Map<String, String> env = pb.environment();
        String ad = appletDir(ctx);
        String path = (ad == null ? "" : ad + ":") + "/system/bin:/system/xbin:/product/bin:/vendor/bin";
        env.put("PATH", path);
        try {
            File home = new File(ctx.getFilesDir(), "home");
            if (!home.exists()) home.mkdirs();
            File tmp = new File(ctx.getFilesDir(), "tmp");
            if (!tmp.exists()) tmp.mkdirs();
            env.put("HOME", home.getAbsolutePath());
            env.put("TMPDIR", tmp.getAbsolutePath());
            pb.directory(home);
        } catch (Throwable ignored) {}
        env.put("TERM", "xterm-256color");
        env.put("LANG", "en_US.UTF-8");
    }

    /** 起一个可用的 shell 的命令行：有 busybox 用 busybox ash，否则系统 sh。 */
    public static String[] shellCommand(Context ctx, String... extra) {
        String bb = busybox(ctx);
        String[] out;
        if (bb != null) {
            out = new String[2 + (extra == null ? 0 : extra.length)];
            out[0] = bb;
            out[1] = "sh";
        } else {
            out = new String[1 + (extra == null ? 0 : extra.length)];
            out[0] = "/system/bin/sh";
        }
        if (extra != null) {
            for (int i = 0; i < extra.length; i++) out[out.length - extra.length + i] = extra[i];
        }
        return out;
    }

    /** 带 Context：有 busybox 就用它跑命令，否则退回系统 sh。 */
    public static Result run(Context ctx, String command, int timeoutMs) {
        if (command == null || command.trim().length() == 0) {
            Result r = new Result();
            r.error = "命令为空";
            return r;
        }
        ProcessBuilder pb = new ProcessBuilder(shellCommand(ctx, "-c", command));
        if (ctx != null) applyEnv(ctx, pb);
        pb.redirectErrorStream(false);
        return exec(pb, timeoutMs);
    }

    /** 旧接口：系统 sh 直接跑（没有 Context，用不了 busybox）。 */
    public static Result run(String command, int timeoutMs) {
        if (command == null || command.trim().length() == 0) {
            Result r = new Result();
            r.error = "命令为空";
            return r;
        }
        return exec(new ProcessBuilder("/system/bin/sh", "-c", command), timeoutMs);
    }

    private static Result exec(ProcessBuilder pb, int timeoutMs) {
        Result r = new Result();
        int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT : Math.min(timeoutMs, 120000);
        Process p = null;
        try {
            p = pb.start();
            final Process proc = p;
            final long deadline = System.currentTimeMillis() + timeout;

            final String[] outHolder = new String[1];
            final String[] errHolder = new String[1];
            Thread t1 = new Thread(new Runnable() {
                public void run() { outHolder[0] = read(proc.getInputStream()); }
            });
            Thread t2 = new Thread(new Runnable() {
                public void run() { errHolder[0] = read(proc.getErrorStream()); }
            });
            t1.start();
            t2.start();

            while (true) {
                try {
                    r.exit = proc.exitValue();
                    break;
                } catch (IllegalThreadStateException e) {
                    if (System.currentTimeMillis() > deadline) {
                        r.timeout = true;
                        proc.destroy();
                        break;
                    }
                    Thread.sleep(50);
                }
            }
            t1.join(2000);
            t2.join(2000);
            r.out = clip(outHolder[0]);
            r.err = clip(errHolder[0]);
            return r;
        } catch (Exception e) {
            r.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return r;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static void drain(InputStream in) {
        try {
            byte[] buf = new byte[4096];
            while (in.read(buf) > 0) { /* 丢弃 */ }
            in.close();
        } catch (Throwable ignored) {}
    }

    private static String read(InputStream in) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                if (total < MAX_OUTPUT * 2) {
                    bos.write(buf, 0, n);
                    total += n;
                }
            }
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static String clip(String s) {
        if (s == null) return "";
        if (s.length() <= MAX_OUTPUT) return s;
        return s.substring(0, MAX_OUTPUT) + "\n…（已截断）";
    }
}
