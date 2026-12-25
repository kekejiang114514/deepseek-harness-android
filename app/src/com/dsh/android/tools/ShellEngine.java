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

    // ------------------------------------------------------------ Alpine (proot) 沙箱
    // 参照 Minis 的做法：proot + Alpine rootfs。proot 与 loader 放在 APK 的 lib 目录（可执行），
    // rootfs 首次启动时从 assets 解压到应用私有目录，用 proot 把 /dev /proc /sys 绑进去后跑 /bin/sh。
    private static final String ALPINE_ASSET = "alpine-rootfs.tar.gz";
    private static final String ALPINE_DIR = "alpine-rootfs";
    private static Boolean alpineOk;
    /** 最近一次准备 Alpine 失败的原因（终端页横幅里显示，方便排查）。 */
    private static String alpineError = "";

    public static String alpineError() {
        return alpineError == null ? "" : alpineError;
    }

    /** 文件存在，或本身就是一条软链（rootfs 里的 bin/sh 指向 /bin/busybox 这种绝对路径，
     *  在 Android 宿主文件系统上 exists() 会跟软链目标 → 为 false；只想知道它建没建好要用这个）。 */
    private static boolean present(File f) {
        if (f.exists()) return true;
        try { return java.nio.file.Files.isSymbolicLink(f.toPath()); } catch (Throwable t) { return false; }
    }

    public static File alpineRoot(Context ctx) {
        return new File(ctx.getFilesDir(), ALPINE_DIR);
    }

    public static String prootPath(Context ctx) {
        try {
            File f = new File(ctx.getApplicationInfo().nativeLibraryDir, "libproot.so");
            if (f.exists()) return f.getAbsolutePath();
        } catch (Throwable ignored) {}
        return null;
    }

    /** Alpine（proot）沙箱是否已经就绪。 */
    public static boolean alpineReady(Context ctx) {
        if (ctx == null) return false;
        if (alpineOk != null) return alpineOk;
        try {
            File r = alpineRoot(ctx);
            alpineOk = present(new File(r, ".dsh-ready")) && present(new File(r, "bin/sh"));
        } catch (Throwable t) {
            alpineOk = false;
        }
        return alpineOk;
    }

    /** 是否走 Alpine 沙箱（有 proot 且 rootfs 已解压）。 */
    public static boolean useAlpine(Context ctx) {
        return ctx != null && prootPath(ctx) != null && alpineReady(ctx);
    }

    /** 首次准备：解压 Alpine rootfs、写 resolv.conf、把 apk 源换成国内镜像。阻塞调用，放后台线程。 */
    public static synchronized boolean prepareAlpine(Context ctx) {
        if (ctx == null) return false;
        if (alpineReady(ctx)) return true;
        try {
            if (prootPath(ctx) == null) {
                alpineError = "找不到 libproot.so";
                com.dsh.android.kernel.AppLog.i(ctx, "终端", "Alpine：" + alpineError);
                return false;
            }
            File root = alpineRoot(ctx);
            // 用 .dsh-ready 判断是否完整解压过；上次解到一半（没 marker）就整个重来
            if (!present(new File(root, ".dsh-ready"))) {
                if (root.exists()) deleteTree(root);
                root.mkdirs();
                // 纯 Java 解 gzip+tar：不依赖外部 tar，也不用先落一份 tgz
                boolean ok;
                InputStream in = ctx.getAssets().open(ALPINE_ASSET);
                try {
                    ok = untarGz(in, root);
                } finally {
                    try { in.close(); } catch (Throwable ignored) {}
                }
                if (!ok || !present(new File(root, "bin/sh"))) {
                    alpineError = "解压 rootfs 失败";
                    com.dsh.android.kernel.AppLog.i(ctx, "终端", "Alpine：" + alpineError
                            + "（bin/sh " + (present(new File(root, "bin/sh")) ? "有" : "没有") + "）");
                    return false;
                }
            }
            try {
                File rc = new File(root, "etc/resolv.conf");
                if (!rc.exists() || rc.length() == 0) {
                    rc.getParentFile().mkdirs();
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(rc);
                    fo.write("nameserver 223.5.5.5\nnameserver 1.1.1.1\n".getBytes("UTF-8"));
                    fo.close();
                }
            } catch (Throwable ignored) {}
            try {
                String ver = "v3.25";
                File rel = new File(root, "etc/alpine-release");
                if (rel.exists()) {
                    byte[] b = new byte[64];
                    int n = new java.io.FileInputStream(rel).read(b);
                    if (n > 0) {
                        String[] parts = new String(b, 0, n, "UTF-8").trim().split("\\.");
                        if (parts.length >= 2) ver = "v" + parts[0] + "." + parts[1];
                    }
                }
                java.io.FileOutputStream fo = new java.io.FileOutputStream(
                        new File(root, "etc/apk/repositories"));
                fo.write(("https://mirrors.cloud.tencent.com/alpine/" + ver + "/main\n"
                        + "https://mirrors.cloud.tencent.com/alpine/" + ver + "/community\n")
                        .getBytes("UTF-8"));
                fo.close();
            } catch (Throwable ignored) {}
            new File(root, ".dsh-ready").createNewFile();
            alpineOk = true;
            alpineError = "";
            return true;
        } catch (Throwable t) {
            alpineError = "准备失败：" + t;
            try { com.dsh.android.kernel.AppLog.i(ctx, "终端", "Alpine：" + alpineError); } catch (Throwable ignored) {}
            return false;
        }
    }

    // ------------------------------------------------------------ 纯 Java 解 gzip+tar

    private static boolean readFully(InputStream in, byte[] buf, int len) throws Exception {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return off == len;
            off += n;
        }
        return true;
    }

    private static void skipFully(InputStream in, long len) throws Exception {
        byte[] junk = new byte[4096];
        while (len > 0) {
            int n = in.read(junk, 0, (int) Math.min(junk.length, len));
            if (n < 0) return;
            len -= n;
        }
    }

    private static String tarStr(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        try { return new String(h, off, end - off, "UTF-8"); } catch (Throwable t) { return ""; }
    }

    private static long tarLong(byte[] h, int off, int len) {
        long v = 0;
        int i = off, e = off + len;
        while (i < e && (h[i] == ' ' || h[i] == 0)) i++;
        while (i < e && h[i] >= '0' && h[i] <= '7') { v = v * 8 + (h[i] - '0'); i++; }
        return v;
    }

    /** 把 gzip 压缩的 tar 解到 dest：支持目录 / 普通文件 / 软链（Alpine minirootfs 里只有这三种）。 */
    private static boolean untarGz(InputStream raw, File dest) {
        java.util.zip.GZIPInputStream gz = null;
        try {
            gz = new java.util.zip.GZIPInputStream(raw);
            byte[] hdr = new byte[512];
            while (readFully(gz, hdr, 512)) {
                boolean zero = true;
                for (int i = 0; i < 512; i++) { if (hdr[i] != 0) { zero = false; break; } }
                if (zero) continue;      // tar 的结束块（全 0）
                String name = tarStr(hdr, 0, 100);
                String prefix = tarStr(hdr, 345, 155);
                if (prefix.length() > 0) name = prefix + "/" + name;
                long size = tarLong(hdr, 124, 12);
                char type = (char) (hdr[156] & 0xFF);
                int mode = (int) tarLong(hdr, 100, 8);
                String link = tarStr(hdr, 157, 100);
                if (name.startsWith("/")) name = name.substring(1);
                if (name.length() > 0 && !name.contains("..")) {
                    File f = new File(dest, name);
                    if (type == '5' || name.endsWith("/")) {
                        f.mkdirs();
                    } else if (type == '2') {
                        File parent = f.getParentFile();
                        if (parent != null) parent.mkdirs();
                        try {
                            if (java.nio.file.Files.isSymbolicLink(f.toPath()) ||
                                    f.exists()) {
                                f.delete();
                            }
                            java.nio.file.Files.createSymbolicLink(f.toPath(),
                                    java.nio.file.Paths.get(link));
                        } catch (Throwable ignored) {}
                    } else if (type == '0' || type == 0 || type == '7') {
                        File parent = f.getParentFile();
                        if (parent != null) parent.mkdirs();
                        try {
                            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                            long left = size;
                            byte[] buf = new byte[65536];
                            while (left > 0) {
                                int n = gz.read(buf, 0, (int) Math.min(buf.length, left));
                                if (n <= 0) break;
                                fo.write(buf, 0, n);
                                left -= n;
                            }
                            fo.close();
                            if ((mode & 0111) != 0) {
                                try { f.setExecutable(true, false); } catch (Throwable ignored) {}
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                if (size > 0) skipFully(gz, (512 - (size % 512)) % 512);
            }
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (gz != null) gz.close(); } catch (Throwable ignored) {}
        }
    }

    /** proot 命令：proot -0 --link2symlink -r <rootfs> -b /dev -b /proc -b /sys -w /root + 追加参数。 */
    private static String[] prootCommand(Context ctx, String... extra) {
        String pr = prootPath(ctx);
        String root = alpineRoot(ctx).getAbsolutePath();
        int base = 15;
        String[] out = new String[base + (extra == null ? 0 : extra.length)];
        int i = 0;
        out[i++] = pr;
        out[i++] = "-0";
        out[i++] = "--link2symlink";
        out[i++] = "-r";
        out[i++] = root;
        out[i++] = "-b";
        out[i++] = "/dev";
        out[i++] = "-b";
        out[i++] = "/proc";
        out[i++] = "-b";
        out[i++] = "/sys";
        out[i++] = "-w";
        out[i++] = "/root";
        // 应用私有目录也挂进去，方便在沙箱里读写文件
        out[i++] = "-b";
        out[i++] = ctx.getFilesDir().getAbsolutePath();
        if (extra != null) {
            for (int k = 0; k < extra.length; k++) out[i++] = extra[k];
        }
        return out;
    }

    private static void deleteTree(File f) {
        try {
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (int i = 0; i < kids.length; i++) deleteTree(kids[i]);
            }
            f.delete();
        } catch (Throwable ignored) {}
    }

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
            String want = f.getAbsolutePath();
            boolean needLink = true;
            try {
                if (link.exists() || java.nio.file.Files.isSymbolicLink(link.toPath())) {
                    // 应用更新后 nativeLibraryDir 路径会变，旧软链就成了悬空链接 —— 要重建
                    java.nio.file.Path tgt = null;
                    try { tgt = java.nio.file.Files.readSymbolicLink(link.toPath()); } catch (Throwable ignored) {}
                    if (tgt != null && want.equals(tgt.toString())) needLink = false;
                }
            } catch (Throwable ignored) {}
            if (needLink) {
                try { link.delete(); } catch (Throwable ignored) {}
                try {
                    java.nio.file.Files.createSymbolicLink(link.toPath(), f.toPath());
                } catch (Throwable t) {
                    try { link.delete(); } catch (Throwable ignored) {}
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
            // 记录上次安装时的 busybox 路径：更新应用后 lib 目录变了，旧软链全部失效，要清掉重装
            File stamp = new File(dir, ".from");
            String have = "";
            try {
                if (stamp.exists()) {
                    have = new String(java.nio.file.Files.readAllBytes(stamp.toPath()), "UTF-8").trim();
                }
            } catch (Throwable ignored) {}
            if (!bb.equals(have) || !new File(dir, "awk").exists() || !new File(dir, "sh").exists()) {
                File[] kids = dir.listFiles();
                if (kids != null) for (int i = 0; i < kids.length; i++) kids[i].delete();
                Process p = new ProcessBuilder(bb, "--install", "-s", dir.getAbsolutePath())
                        .redirectErrorStream(true).start();
                drain(p.getInputStream());
                p.waitFor();
                try {
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(stamp);
                    fo.write(bb.getBytes("UTF-8"));
                    fo.close();
                } catch (Throwable ignored) {}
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
        if (useAlpine(ctx)) {
            try {
                String libDir = ctx.getApplicationInfo().nativeLibraryDir;
                env.put("LD_LIBRARY_PATH", libDir);
                env.put("PROOT_LOADER", libDir + "/libproot-loader.so");
                env.put("PROOT_LOADER_32", libDir + "/libproot-loader32.so");
                File pt = new File(ctx.getCacheDir(), "proot-tmp");
                if (!pt.exists()) pt.mkdirs();
                env.put("PROOT_TMP_DIR", pt.getAbsolutePath());
                env.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
                env.put("HOME", "/root");
                env.put("TMPDIR", "/tmp");
                env.put("TERM", "xterm-256color");
                env.put("LANG", "C.UTF-8");
            } catch (Throwable ignored) {}
            return;
        }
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
        if (useAlpine(ctx)) {
            int n = (extra == null ? 0 : extra.length) + 1;
            String[] tail = new String[n];
            tail[0] = "/bin/sh";
            if (extra != null) System.arraycopy(extra, 0, tail, 1, extra.length);
            return prootCommand(ctx, tail);
        }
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
