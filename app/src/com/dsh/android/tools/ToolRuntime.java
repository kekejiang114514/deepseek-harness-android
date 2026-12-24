package com.dsh.android.tools;

import android.content.Context;
import android.content.SharedPreferences;

import com.dsh.android.a11y.A11yService;
import com.dsh.android.kernel.C;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工具运行时：注册表 + 执行器 + JSON Schema 生成。
 *
 * 作用域规则（文件类工具）：
 *   - 受限模式（workspace）：只能访问 App 私有工作区目录。
 *   - 全局模式（device）：可访问整个设备文件系统（受系统权限限制）。
 * 无障碍类工具受「无障碍开关」总控，随时可关闭。
 */
public final class ToolRuntime {
    private final Map<String, ToolDef> registry = new HashMap<String, ToolDef>();

    /**
     * 对外（模型 API）的工具名映射。
     * OpenAI/DeepSeek 要求 function name 匹配 ^[a-zA-Z0-9_-]+$，
     * 点号非法会直接 400，所以 a11y.tap -> a11y__tap。
     */
    private final Map<String, String> publicNames = new HashMap<String, String>();
    private final Map<String, List<String>> pluginTools = new HashMap<String, List<String>>();
    private final Context ctx;
    private final SharedPreferences prefs;

    public ToolRuntime(Context ctx) {
        this.ctx = ctx;
        this.prefs = ctx.getSharedPreferences(C.SP_NAME, Context.MODE_PRIVATE);
        registerAskTool();
        registerVaultTools();
        registerMemoryTools();
        registerMcpTools();
        registerBrowserTools();
        registerShellTool();
    }

    // ---------- 作用域 ----------

    public File workspaceDir() {
        File f = new File(ctx.getFilesDir(), "workspace");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public boolean isDeviceScope() {
        return C.SCOPE_DEVICE.equals(prefs.getString(C.KEY_FS_SCOPE, C.SCOPE_WORKSPACE));
    }

    public void setDeviceScope(boolean device) {
        prefs.edit().putString(C.KEY_FS_SCOPE,
                device ? C.SCOPE_DEVICE : C.SCOPE_WORKSPACE).apply();
    }

    /** 全局模式需要的存储权限（Android 6+ 运行时授权）。 */
    private boolean hasStoragePermission() {
        if (android.os.Build.VERSION.SDK_INT < 23) return true;
        return ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    public boolean isA11yEnabled() {
        return prefs.getBoolean(C.KEY_A11Y_ENABLED, true);
    }

    public void setA11yEnabled(boolean on) {
        prefs.edit().putBoolean(C.KEY_A11Y_ENABLED, on).apply();
    }

    /** 把用户给的路径解析成实际 File，并强制作用域边界。 */
    private File resolve(String p) throws Exception {
        if (p == null) p = "";
        p = p.trim();
        if (p.length() == 0) p = ".";
        if (p.startsWith("~/")) p = p.substring(2);

        if (isDeviceScope()) {
            File f = p.startsWith("/") ? new File(p) : new File("/sdcard", p);
            // 全局模式下若没拿到存储权限，明确报错而不是静默返回空目录
            String ap = f.getAbsolutePath();
            if ((ap.startsWith("/sdcard") || ap.startsWith("/storage"))
                    && !hasStoragePermission()) {
                throw new SecurityException(
                    "全局模式尚未获得存储权限。请到设置 → 工具能力 → 文件作用域重新选择「全局」并允许授权。");
            }
            return f;
        }
        File base = workspaceDir();
        File f = p.startsWith("/") ? new File(p) : new File(base, p);
        String basePath = base.getCanonicalPath();
        String path = f.getCanonicalPath();
        if (!path.equals(basePath) && !path.startsWith(basePath + File.separator)) {
            throw new SecurityException(
                "受限模式：路径超出工作区（" + basePath + "）。如需访问整个设备，请切换到「全局」模式。");
        }
        return f;
    }

    // ---------- 注册 ----------

    /**
     * 注册内置工具：让 AI 能给用户出选择题。
     *
     * <p>工具线程会阻塞等用户点选，所以 Agent 会「停下来等你」，
     * 你选完它拿到结果再继续往下做。
     */
    private void registerAskTool() {
        JSONObject params = new JSONObject();
        try {
            params.put("type", "object");
            JSONObject props = new JSONObject();

            JSONObject q = new JSONObject();
            q.put("type", "string");
            q.put("description", "要问用户的问题，一句话说清（可带简短背景）");
            props.put("question", q);

            JSONObject opt = new JSONObject();
            opt.put("type", "array");
            opt.put("description", "选项列表，2-6 个。每个选项写清做法和主要代价，让用户一眼能选");
            JSONObject item = new JSONObject();
            item.put("type", "string");
            opt.put("items", item);
            props.put("options", opt);

            JSONObject multi = new JSONObject();
            multi.put("type", "boolean");
            multi.put("description", "是否允许多选，默认 false（单选）");
            props.put("multi", multi);

            params.put("properties", props);
            params.put("required", new org.json.JSONArray().put("question").put("options"));
        } catch (Exception ignored) {}

        registry.put("ui.ask", new ToolDef("ui.ask",
                "向用户提出选择题。当有多个可行方案、需要用户拍板，或缺少只有用户才知道的信息时使用。"
                        + "调用前先用一两句话说明情况（可选配一两行简述各方案的差别），"
                        + "这段文字会显示在选项卡片上方；然后立刻调用本工具。"
                        + "调用后不要在本轮再输出别的结论，等用户点完拿到 selected 再继续。",
                params, new ToolExecutor() {
            public String execute(JSONObject args) throws Exception {
                String question = args.optString("question", "");
                org.json.JSONArray arr = args.optJSONArray("options");
                if (arr == null || arr.length() == 0) {
                    return "{\"ok\":false,\"error\":\"options 不能为空\"}";
                }
                String[] options = new String[arr.length()];
                for (int i = 0; i < arr.length(); i++) options[i] = arr.optString(i, "");

                boolean multi = args.optBoolean("multi", false);
                String picked = com.dsh.android.ui.AskBridge.ask(question, options, multi, 300);

                JSONObject out = new JSONObject();
                if (picked == null) {
                    out.put("ok", false);
                    out.put("error", "用户未在时限内选择（可能点了停止或超时）");
                    out.put("hint", "不要重复提问。若无必要，请按最稳妥的方案继续，并说明你的假设。");
                } else if (picked.length() == 0) {
                    out.put("ok", false);
                    out.put("error", "用户取消或跳过");
                } else {
                    out.put("ok", true);
                    out.put("selected", picked);
                }
                return out.toString();
            }
        }));
    }

    /** 命令执行：给模型一个能看设备状态的入口。 */
    private void registerShellTool() {
        JSONObject params = new JSONObject();
        try {
            JSONObject cmd = new JSONObject();
            cmd.put("type", "string");
            cmd.put("description", "要执行的 shell 命令，例如 ls /sdcard 或 getprop ro.product.model");
            JSONObject timeout = new JSONObject();
            timeout.put("type", "integer");
            timeout.put("description", "超时毫秒，默认 20000，上限 120000");
            JSONObject props = new JSONObject();
            props.put("command", cmd);
            props.put("timeoutMs", timeout);
            params.put("type", "object");
            params.put("properties", props);
            params.put("required", new JSONArray().put("command"));
        } catch (Exception ignored) {}

        registry.put("shell.run", new ToolDef("shell.run",
                "在终端里执行一条命令并返回输出。终端使用 busybox（ash + wget/tar/unzip/awk/sed/grep/vi 等），"
                        + "以本应用身份运行，没有 root 就做不了需要 root 的事。",
                params, new ToolExecutor() {
            public String execute(JSONObject args) throws Exception {
                String cmd = args.optString("command", "");
                int timeout = args.optInt("timeoutMs", 20000);
                ShellEngine.Result r = ShellEngine.run(ctx, cmd, timeout);
                JSONObject o = new JSONObject();
                o.put("ok", r.error == null && !r.timeout && r.exit == 0);
                if (r.error != null) o.put("error", r.error);
                if (r.timeout) o.put("error", "命令超时，已终止");
                o.put("exit", r.exit);
                if (r.out.length() > 0) o.put("stdout", r.out);
                if (r.err.length() > 0) o.put("stderr", r.err);
                return o.toString();
            }
        }));
    }

    /** 内置浏览器：真 WebView 打开页面并取正文，能处理需要 JS 渲染的站点。 */
    private void registerBrowserTools() {
        JSONObject readParams = new JSONObject();
        JSONObject jsParams = new JSONObject();
        try {
            JSONObject u = new JSONObject();
            u.put("type", "string");
            u.put("description", "完整网址，以 http:// 或 https:// 开头");
            JSONObject props = new JSONObject();
            props.put("url", u);
            readParams.put("type", "object");
            readParams.put("properties", props);
            readParams.put("required", new JSONArray().put("url"));

            JSONObject code = new JSONObject();
            code.put("type", "string");
            code.put("description", "在页面里执行的 JS 代码，返回值会转成 JSON 交给你");
            JSONObject props2 = new JSONObject();
            props2.put("url", u);
            props2.put("script", code);
            jsParams.put("type", "object");
            jsParams.put("properties", props2);
            jsParams.put("required", new JSONArray().put("url").put("script"));
        } catch (Exception ignored) {}

        registry.put("browser.read", new ToolDef("browser.read",
                "用内置浏览器打开网页并返回标题与正文。比 web.fetch 慢，但会执行页面脚本、"
                        + "携带 Cookie，单页应用和需要登录的站点也能读到内容。",
                readParams, new ToolExecutor() {
            public String execute(JSONObject args) throws Exception {
                String url = args.optString("url", "");
                if (!url.startsWith("http")) return err("url 必须是 http/https");
                BrowserEngine.Page p = BrowserEngine.read(ctx, url);
                JSONObject o = new JSONObject();
                o.put("ok", p.error == null);
                if (p.error != null) o.put("error", p.error);
                o.put("url", p.url);
                o.put("title", p.title);
                o.put("text", p.text);
                return o.toString();
            }
        }));

        registry.put("browser.js", new ToolDef("browser.js",
                "用内置浏览器打开页面并执行一段 JavaScript，返回值以 JSON 交给你。"
                        + "适合点按钮、读某个元素、翻页这类 web.fetch 做不到的操作。",
                jsParams, new ToolExecutor() {
            public String execute(JSONObject args) throws Exception {
                String url = args.optString("url", "");
                String script = args.optString("script", "");
                if (!url.startsWith("http")) return err("url 必须是 http/https");
                if (script.length() == 0) return err("script 不能为空");
                return BrowserEngine.eval(ctx, url, script);
            }
        }));
        // 页面操作类（参考 OpenMinis 的浏览器动作集，保留 WebView 能稳妥做到的几项）
        String[][] acts = {
                {"browser.click", "click", "点击页面上第一个匹配 selector 的元素。"},
                {"browser.type", "type", "把文本填入匹配 selector 的输入框，并触发 input/change 事件。"},
                {"browser.find", "find", "查找匹配 selector 的元素，返回数量与前若干条的文本。"},
                {"browser.info", "info", "读取当前页面的标题、地址、链接数与正文长度。"},
        };
        for (int i = 0; i < acts.length; i++) {
            final String action = acts[i][1];
            JSONObject p = new JSONObject();
            try {
                JSONObject props = new JSONObject();
                JSONObject urlP = new JSONObject();
                urlP.put("type", "string");
                urlP.put("description", "网址");
                props.put("url", urlP);
                if (!"info".equals(action)) {
                    JSONObject sel = new JSONObject();
                    sel.put("type", "string");
                    sel.put("description", "CSS 选择器");
                    props.put("selector", sel);
                }
                if ("type".equals(action)) {
                    JSONObject t = new JSONObject();
                    t.put("type", "string");
                    t.put("description", "要输入的文本");
                    props.put("text", t);
                }
                p.put("type", "object");
                p.put("properties", props);
                JSONArray req = new JSONArray().put("url");
                if (!"info".equals(action)) req.put("selector");
                if ("type".equals(action)) req.put("text");
                p.put("required", req);
            } catch (Exception ignored) {}

            registry.put(acts[i][0], new ToolDef(acts[i][0], acts[i][2], p, new ToolExecutor() {
                public String execute(JSONObject args) throws Exception {
                    String url = args.optString("url", "");
                    if (!url.startsWith("http")) return err("url 必须是 http/https");
                    return BrowserEngine.act(ctx, url, action, args);
                }
            }));
        }

        JSONObject ckParams = new JSONObject();
        try {
            JSONObject u = new JSONObject();
            u.put("type", "string");
            u.put("description", "网址");
            JSONObject props = new JSONObject();
            props.put("url", u);
            ckParams.put("type", "object");
            ckParams.put("properties", props);
            ckParams.put("required", new JSONArray().put("url"));
        } catch (Exception ignored) {}

        registry.put("browser.screenshot", new ToolDef("browser.screenshot",
                "用内置浏览器渲染页面并截图，返回 PNG 路径与尺寸。截的是浏览器渲染结果，"
                        + "不是手机屏幕，因此不需要录屏权限。",
                ckParams, new ToolExecutor() {
            public String execute(JSONObject args) {
                String url = args.optString("url", "");
                if (!url.startsWith("http")) return err("url 必须是 http/https");
                return BrowserEngine.screenshot(ctx, url);
            }
        }));

        registry.put("browser.cookies", new ToolDef("browser.cookies",
                "读取内置浏览器在该站点上的 Cookie。用于需要登录态的场景，"
                        + "注意不要把敏感值原样贴进回答。",
                ckParams, new ToolExecutor() {
            public String execute(JSONObject args) {
                String url = args.optString("url", "");
                if (!url.startsWith("http")) return err("url 必须是 http/https");
                return BrowserEngine.cookies(ctx, url);
            }
        }));
    }


    /** 记忆库工具：只暴露名称与用途，值只在执行动作时解密使用。 */
    /**
     * MCP 服务器。
     *
     * <p>每台服务器注册一个代理工具 {@code mcp.<名字>}，参数是
     * {@code {action:"list"}} 或 {@code {action:"call", tool, arguments}}。
     * 不在启动时联网拉工具清单——那会让冷启动被网络拖住；
     * 需要时由模型先 list 再 call。
     */
    private void registerMcpTools() {
        org.json.JSONArray servers = com.dsh.android.kernel.McpServers.load(ctx);
        for (int i = 0; i < servers.length(); i++) {
            final org.json.JSONObject cfg = servers.optJSONObject(i);
            if (cfg == null) continue;
            final String name = cfg.optString("name", "");
            final String url = cfg.optString("url", "");
            final String token = cfg.optString("token", "");
            if (name.length() == 0 || url.length() == 0) continue;

            JSONObject params = new JSONObject();
            try {
                JSONObject props = new JSONObject();
                JSONObject action = new JSONObject();
                action.put("type", "string");
                action.put("description", "list 查看该服务器提供的工具，call 调用其中一个");
                props.put("action", action);
                JSONObject tool = new JSONObject();
                tool.put("type", "string");
                tool.put("description", "action=call 时要调用的工具名");
                props.put("tool", tool);
                JSONObject args = new JSONObject();
                args.put("type", "object");
                args.put("description", "工具的入参（JSON 对象）");
                props.put("arguments", args);
                params.put("type", "object");
                params.put("properties", props);
                params.put("required", new JSONArray().put("action"));
            } catch (Exception ignored) {}

            registry.put("mcp." + name, new ToolDef("mcp." + name,
                    "调用 MCP 服务器「" + name + "」。先 action=list 查看有哪些工具，"
                            + "再 action=call 并给出 tool 与 arguments。",
                    params, new ToolExecutor() {
                public String execute(JSONObject args) {
                    com.dsh.android.kernel.McpClient client =
                            new com.dsh.android.kernel.McpClient(url, token);
                    if (!client.usable()) return "MCP 地址无效：" + url;
                    String action = args.optString("action", "list");
                    try {
                        if ("list".equals(action)) {
                            JSONArray tools = client.listTools();
                            StringBuilder sb = new StringBuilder();
                            for (int k = 0; k < tools.length(); k++) {
                                org.json.JSONObject t = tools.optJSONObject(k);
                                if (t == null) continue;
                                if (sb.length() > 0) sb.append('\n');
                                sb.append("- ").append(t.optString("name", "?"));
                                String desc = t.optString("description", "");
                                if (desc.length() > 0) sb.append("：").append(desc);
                            }
                            return sb.length() == 0 ? "该服务器没有提供工具" : sb.toString();
                        }
                        String tool = args.optString("tool", "");
                        if (tool.length() == 0) return "action=call 需要 tool";
                        return client.callTool(tool, args.optJSONObject("arguments"));
                    } catch (Throwable t) {
                        return "MCP 调用失败：" + t.getMessage();
                    }
                }
            }));
        }
    }

    /** 长期记忆：写一条、读全部。 */
    private void registerMemoryTools() {
        JSONObject params = new JSONObject();
        try {
            JSONObject props = new JSONObject();
            JSONObject text = new JSONObject();
            text.put("type", "string");
            text.put("description", "要长期记住的一条事实，一句话说清");
            props.put("text", text);
            params.put("type", "object");
            params.put("properties", props);
            params.put("required", new JSONArray().put("text"));
        } catch (Exception ignored) {}

        registry.put("memory.update", new ToolDef("memory.update",
                "把一条事实写入长期记忆（memory.md），之后每个对话都会看到它。"
                        + "只在用户明确要求记住、或确认是需要跨对话保留的稳定事实时使用；"
                        + "不要写入临时的、一次性的内容。",
                params, new ToolExecutor() {
            public String execute(JSONObject args) {
                String text = args.optString("text", "").trim();
                if (text.length() == 0) return "没有提供内容";
                com.dsh.android.kernel.MemoryStore m =
                        new com.dsh.android.kernel.MemoryStore(ctx.getFilesDir());
                m.append(text);
                return "已记住：" + text;
            }
        }));

        JSONObject empty = new JSONObject();
        try {
            empty.put("type", "object");
            empty.put("properties", new JSONObject());
        } catch (Exception ignored) {}
        registry.put("memory.read", new ToolDef("memory.read",
                "读取长期记忆的全部内容。",
                empty, new ToolExecutor() {
            public String execute(JSONObject args) {
                String all = new com.dsh.android.kernel.MemoryStore(ctx.getFilesDir()).read();
                return all.trim().length() == 0 ? "（长期记忆为空）" : all.trim();
            }
        }));
    }

    private void registerVaultTools() {
        JSONObject listParams = new JSONObject();
        JSONObject fillParams = new JSONObject();
        try {
            listParams.put("type", "object");
            listParams.put("properties", new JSONObject());

            JSONObject props = new JSONObject();
            JSONObject name = new JSONObject();
            name.put("type", "string");
            name.put("description", "记忆库条目名称");
            props.put("name", name);
            JSONObject idx = new JSONObject();
            idx.put("type", "integer");
            idx.put("description", "要填入的输入框索引（来自 a11y.dump）");
            props.put("index", idx);
            fillParams.put("type", "object");
            fillParams.put("properties", props);
            fillParams.put("required", new JSONArray().put("name").put("index"));
        } catch (Exception ignored) {}

        registry.put("vault.list", new ToolDef("vault.list",
                "列出记忆库里保存的凭据名称与用途。返回值永远不含密码本身，"
                        + "需要使用时调用 vault.fill 直接填入输入框。",
                listParams, new ToolExecutor() {
            public String execute(JSONObject args) {
                java.util.List<com.dsh.android.kernel.Vault.Item> items =
                        com.dsh.android.kernel.Vault.list(ctx);
                JSONArray arr = new JSONArray();
                for (int i = 0; i < items.size(); i++) {
                    JSONObject o = new JSONObject();
                    try {
                        o.put("name", items.get(i).name);
                        o.put("note", items.get(i).note);
                    } catch (Exception ignored) {}
                    arr.put(o);
                }
                JSONObject out = new JSONObject();
                try {
                    out.put("ok", true);
                    out.put("entries", arr);
                    out.put("hint", "值不可读取。需要填写时用 vault.fill(name, index) 直接写入输入框。");
                } catch (Exception ignored) {}
                return out.toString();
            }
        }));

        registry.put("vault.fill", new ToolDef("vault.fill",
                "把记忆库里的一条凭据直接填入当前屏幕的输入框。值不会出现在对话里。"
                        + "先用 a11y.dump 找到目标输入框的索引。",
                fillParams, new ToolExecutor() {
            public String execute(JSONObject args) throws Exception {
                String name = args.optString("name", "");
                int index = args.optInt("index", -1);
                if (name.length() == 0 || index < 0) {
                    return "{\"ok\":false,\"error\":\"需要 name 与 index\"}";
                }
                if (!isA11yEnabled()) return "{\"ok\":false,\"error\":\"无障碍操作已关闭\"}";
                if (!A11yService.isReady()) {
                    com.dsh.android.ui.A11yGuide.requestPrompt();
                    return "{\"ok\":false,\"need_a11y\":true,\"error\":\"无障碍服务未开启\"}";
                }
                String value = com.dsh.android.kernel.Vault.value(ctx, name);
                if (value == null) {
                    JSONObject o = new JSONObject();
                    o.put("ok", false);
                    o.put("error", "记忆库里没有名为 " + name + " 的条目");
                    return o.toString();
                }
                String res = A11yService.get().setText(index, value);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("filled", name);
                o.put("result", res);
                o.put("hint", "已填入，未回显内容。");
                return o.toString();
            }
        }));
    }

    /**
     * 注册插件声明的工具（走内置执行器，靠 type 字段分发）。
     * 返回冲突信息：非空表示整批都没注册，调用方应把这个插件标记为加载失败。
     * 之所以整批回滚，是因为半个插件在线上比没有插件更难排查。
     */
    public List<String> registerFromPlugin(String pluginId, JSONArray declarations) {
        List<JSONObject> valid = new ArrayList<JSONObject>();
        List<String> conflicts = new ArrayList<String>();
        for (int i = 0; i < declarations.length(); i++) {
            JSONObject d = declarations.optJSONObject(i);
            if (d == null) continue;
            String name = d.optString("name", "");
            if (name.length() == 0) {
                conflicts.add("第 " + (i + 1) + " 个工具缺少 name");
                continue;
            }
            String owner = ownerOf(name);
            if (owner != null && !owner.equals(pluginId)) {
                conflicts.add(name + "（已被 " + owner + " 占用）");
                continue;
            }
            valid.add(d);
        }
        if (!conflicts.isEmpty()) return conflicts;

        List<String> names = new ArrayList<String>();
        for (int i = 0; i < valid.size(); i++) {
            JSONObject d = valid.get(i);
            String name = d.optString("name");
            String type = d.optString("type", "a11y");
            String desc = d.optString("description", name);
            JSONObject params = d.optJSONObject("parameters");
            if (params == null) params = new JSONObject();

            registry.put(name, new ToolDef(name, desc, params, buildExecutor(type)));
            names.add(name);
        }
        pluginTools.put(pluginId, names);
        return conflicts;
    }

    /** 直接注册一个已有执行器的工具（声明式 HTTP 插件用）。返回 false 表示重名被拒。 */
    public boolean registerTool(String pluginId, String name, String description,
                                JSONObject params, ToolExecutor exec) {
        String owner = ownerOf(name);
        if (owner != null && !owner.equals(pluginId)) return false;
        registry.put(name, new ToolDef(name, description,
                params == null ? new JSONObject() : params, exec));
        List<String> names = pluginTools.get(pluginId);
        if (names == null) {
            names = new ArrayList<String>();
            pluginTools.put(pluginId, names);
        }
        if (!names.contains(name)) names.add(name);
        return true;
    }

    /** 这个工具名当前属于哪个插件（内置工具返回 null）。 */
    public String ownerOf(String toolName) {
        for (Map.Entry<String, List<String>> e : pluginTools.entrySet()) {
            if (e.getValue().contains(toolName)) return e.getKey();
        }
        return null;
    }

    /** 已注册的工具总数（界面展示用）。 */
    public int toolCount() {
        return registry.size();
    }

    public void unregisterPlugin(String pluginId) {
        List<String> names = pluginTools.remove(pluginId);
        if (names != null) {
            for (String n : names) registry.remove(n);
        }
    }

    private ToolExecutor buildExecutor(final String type) {
        return new ToolExecutor() {
            public String execute(JSONObject args) throws Exception {
                if (type.startsWith("fs.")) return execFs(type, args);
                if (type.startsWith("a11y")) return execA11y(type, args);
                if ("http".equals(type)) return execHttp(args);
                if ("notify".equals(type)) return execNotify(args);
                if ("app.open".equals(type)) return execOpenApp(args);
                if (type.startsWith("web.")) return execWeb(type, args);
                return "{\"ok\":false,\"error\":\"unhandled type " + type + "\"}";
            }
        };
    }

    // ---------- 文件工具 ----------

    private String execFs(String type, JSONObject a) {
        try {
            if ("fs.list".equals(type)) {
                File dir = resolve(a.optString("path", "."));
                if (!dir.exists()) return err("路径不存在: " + dir.getAbsolutePath());
                if (!dir.isDirectory()) return err("不是目录: " + dir.getAbsolutePath());
                File[] fs = dir.listFiles();
                JSONArray arr = new JSONArray();
                if (fs != null) {
                    for (int i = 0; i < fs.length && i < 500; i++) {
                        File f = fs[i];
                        JSONObject o = new JSONObject();
                        o.put("name", f.getName());
                        o.put("path", f.getAbsolutePath());
                        o.put("dir", f.isDirectory());
                        o.put("size", f.length());
                        arr.put(o);
                    }
                }
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("base", dir.getAbsolutePath());
                out.put("scope", isDeviceScope() ? "device" : "workspace");
                out.put("entries", arr);
                return out.toString();
            }

            if ("fs.read".equals(type)) {
                File f = resolve(a.optString("path", ""));
                if (!f.exists() || !f.isFile()) return err("文件不存在: " + f.getAbsolutePath());
                long max = 256 * 1024;
                if (f.length() > max) return err("文件过大(" + f.length() + "字节)，上限 256KB");
                byte[] data = readFile(f);
                String text = new String(data, "UTF-8");
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("path", f.getAbsolutePath());
                out.put("size", f.length());
                out.put("content", text);
                return out.toString();
            }

            if ("fs.write".equals(type)) {
                File f = resolve(a.optString("path", ""));
                String content = a.optString("content", "");
                boolean append = a.optBoolean("append", false);
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                FileOutputStream fos = new FileOutputStream(f, append);
                fos.write(content.getBytes("UTF-8"));
                fos.close();
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("path", f.getAbsolutePath());
                out.put("bytes", content.getBytes("UTF-8").length);
                return out.toString();
            }

            if ("fs.mkdir".equals(type)) {
                File f = resolve(a.optString("path", ""));
                boolean ok = f.exists() || f.mkdirs();
                return "{\"ok\":" + ok + ",\"path\":\"" + escJson(f.getAbsolutePath()) + "\"}";
            }

            if ("fs.delete".equals(type)) {
                File f = resolve(a.optString("path", ""));
                if (!f.exists()) return err("不存在: " + f.getAbsolutePath());
                boolean ok = deleteRec(f);
                return "{\"ok\":" + ok + ",\"path\":\"" + escJson(f.getAbsolutePath()) + "\"}";
            }

            if ("fs.info".equals(type)) {
                File f = resolve(a.optString("path", "."));
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("path", f.getAbsolutePath());
                out.put("exists", f.exists());
                out.put("dir", f.isDirectory());
                out.put("size", f.length());
                out.put("readable", f.canRead());
                out.put("writable", f.canWrite());
                out.put("scope", isDeviceScope() ? "device" : "workspace");
                return out.toString();
            }

            return err("未知文件操作: " + type);
        } catch (SecurityException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            return err(String.valueOf(e.getMessage()));
        }
    }

    private static boolean deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        return f.delete();
    }

    private static byte[] readFile(File f) throws Exception {
        FileInputStream fis = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
        fis.close();
        return bos.toByteArray();
    }

    // ---------- 无障碍工具 ----------

    private String execA11y(String type, JSONObject a) {
        if (!isA11yEnabled()) {
            return "{\"ok\":false,\"error\":\"无障碍操作已在设置中关闭\"}";
        }
        if (!A11yService.isReady()) {
            // 无障碍不能由应用自行授权：借这次调用弹出一次引导（内部有冷却），
            // 同时把原因写清楚，避免模型以为是自己参数错了反复重试。
            com.dsh.android.ui.A11yGuide.requestPrompt();
            try {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("need_a11y", true);
                o.put("error", "无障碍服务还没开启，屏幕操作暂时不可用");
                o.put("hint", "这不是调用参数的问题。Android 规定无障碍服务必须由用户在系统设置里手动打开，"
                        + "应用无法自行申请。请让用户在设置页点「去开启」，或手动进入"
                        + " 设置 → 无障碍 → 已下载的服务 → DShAndroid 无障碍 打开开关。"
                        + "在用户开启之前不要反复重试屏幕工具，改用其它方式回答。");
                return o.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"need_a11y\":true,\"error\":\"无障碍服务未开启\"}";
            }
        }
        A11yService svc = A11yService.get();

        if (C.A11Y_DUMP.equals(type)) return "{\"ok\":true,\"pkg\":\"" + escJson(svc.foregroundPackage()) + "\",\"nodes\":" + svc.dump() + "}";
        if ("a11y.screen".equals(type)) {
            String outline = svc.outline(a.optInt("limit", 80));
            if (outline.length() == 0) return "{\"ok\":false,\"error\":\"当前窗口没有可读节点\"}";
            return "{\"ok\":true,\"app\":" + svc.appInfo() + ",\"outline\":\"" + escJson(outline) + "\"}";
        }
        if ("a11y.app".equals(type)) {
            String info = svc.appInfo();
            if (info.length() == 0) return "{\"ok\":false,\"error\":\"没有前台窗口\"}";
            return "{\"ok\":true,\"app\":" + info + "}";
        }
        if ("a11y.wait".equals(type)) {
            String q = a.optString("text", "");
            if (q.length() == 0) return err("need text");
            int idx = svc.waitForText(q, a.optInt("timeout_ms", 5000));
            if (idx < 0) return "{\"ok\":false,\"error\":\"超时未出现\",\"query\":\"" + escJson(q) + "\"}";
            return "{\"ok\":true,\"index\":" + idx + "}";
        }
        if (C.A11Y_CLICK.equals(type)) {
            int idx = a.optInt("index", -1);
            if (idx < 0) return err("need index");
            return svc.clickByIndex(idx);
        }
        if ("a11y.longclick".equals(type)) {
            int idx = a.optInt("index", -1);
            if (idx < 0) return err("need index");
            return svc.longClickByIndex(idx);
        }
        if ("a11y.doubleclick".equals(type)) {
            int idx = a.optInt("index", -1);
            if (idx < 0) return err("need index");
            return svc.doubleClickByIndex(idx);
        }
        if ("a11y.tap".equals(type)) {
            return svc.tap(a.optInt("x", 0), a.optInt("y", 0));
        }
        if ("a11y.longpress".equals(type)) {
            return svc.longPress(a.optInt("x", 0), a.optInt("y", 0));
        }
        if ("a11y.swipe".equals(type)) {
            return svc.swipe(a.optInt("x1", 0), a.optInt("y1", 0),
                             a.optInt("x2", 0), a.optInt("y2", 0), a.optInt("duration", 300));
        }
        if ("a11y.pinch".equals(type)) {
            return svc.pinch((float) a.optDouble("scale", 1.0), a.optInt("duration", 400));
        }
        if ("a11y.findtext".equals(type)) {
            String q = a.optString("text", "");
            int idx = svc.findTextIndex(q);
            if (idx < 0) return "{\"ok\":false,\"error\":\"未找到包含该文字的节点\",\"query\":\"" + escJson(q) + "\"}";
            return "{\"ok\":true,\"index\":" + idx + "}";
        }
        if (C.A11Y_SCROLL.equals(type)) {
            int idx = a.optInt("index", -1);
            String dir = a.optString("direction", "forward");
            if (idx >= 0) return svc.scrollNode(idx, dir);
            return svc.scroll(dir);
        }
        if (C.A11Y_TEXT.equals(type)) {
            int idx = a.optInt("index", -1);
            if (idx < 0) return err("need index");
            return svc.setText(idx, a.optString("text", ""));
        }
        if ("a11y.cleartext".equals(type)) {
            int idx = a.optInt("index", -1);
            if (idx < 0) return err("need index");
            return svc.clearText(idx);
        }
        if ("a11y.enter".equals(type)) {
            int idx = a.optInt("index", -1);
            if (idx < 0) return err("need index");
            return svc.pressEnter(idx);
        }
        if (C.A11Y_BACK.equals(type)) return svc.performGlobalBack() ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"back failed\"}";
        if (C.A11Y_HOME.equals(type)) return svc.performGlobalHome() ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"home failed\"}";
        if ("a11y.recents".equals(type)) return svc.performGlobalRecents() ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"recents failed\"}";
        if ("a11y.notifications".equals(type)) return svc.performGlobalNotifications() ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"notifications failed\"}";
        return err("未知无障碍动作: " + type);
    }

    // ---------- 其它 ----------

    private String execOpenApp(JSONObject a) {
        String pkg = a.optString("package", "");
        if (pkg.length() == 0) return err("need package");
        try {
            android.content.Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) return err("未安装或无法启动: " + pkg);
            // 后台起 Activity 在 Android 10+ 受限、14 上更严；
            // 直接拉起失败就退化成一条通知，由用户点开
            boolean started = com.dsh.android.kernel.SafeStart.startOrNotify(
                    ctx, i, "打开应用：" + pkg);
            return started ? "{\"ok\":true}"
                    : "{\"ok\":false,\"note\":\"已推送通知，需要用户点开\"}";
        } catch (Exception e) {
            return err(String.valueOf(e.getMessage()));
        }
    }

    // ---------- 联网工具 ----------

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";

    private String execWeb(String type, JSONObject a) throws Exception {
        if ("web.search".equals(type)) {
            String q = a.optString("query", "").trim();
            if (q.length() == 0) return err("query 不能为空");
            int count = a.optInt("count", 6);
            if (count < 1) count = 1;
            if (count > 10) count = 10;

            String html = httpGetText("https://cn.bing.com/search?q="
                    + java.net.URLEncoder.encode(q, "UTF-8") + "&count=" + count);
            if (html == null) return err("搜索请求失败，请检查网络");

            JSONArray results = new JSONArray();
            String[] blocks = html.split("<li class=\"b_algo\"");
            for (int i = 1; i < blocks.length && results.length() < count; i++) {
                String b = blocks[i];
                String url = "";
                String title = "";
                Matcher mh = Pattern.compile(
                        "<h2[^>]*>(.*?)</h2>", Pattern.DOTALL).matcher(b);
                if (mh.find()) title = stripTags(mh.group(1));

                Matcher ma = Pattern.compile(
                        "<div class=\"b_algoheader\">\\s*<a[^>]*href=\"([^\"]+)\"",
                        Pattern.DOTALL).matcher(b);
                if (ma.find()) {
                    url = unescapeHtml(ma.group(1));
                } else {
                    Matcher m2 = Pattern.compile(
                            "<a[^>]*href=\"(https?://[^\"]+)\"[^>]*><h2",
                            Pattern.DOTALL).matcher(b);
                    if (m2.find()) url = unescapeHtml(m2.group(1));
                }

                String snippet = "";
                Matcher ms = Pattern.compile(
                        "<p class=\"b_lineclamp[0-9]*\"[^>]*>(.*?)</p>",
                        Pattern.DOTALL).matcher(b);
                if (ms.find()) snippet = stripTags(ms.group(1));

                if (title.length() == 0) continue;
                JSONObject o = new JSONObject();
                o.put("title", title);
                if (url.length() > 0) o.put("url", url);
                o.put("snippet", snippet);
                results.put(o);
            }

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("query", q);
            out.put("engine", "bing");
            out.put("count", results.length());
            out.put("results", results);
            return out.toString();
        }

        if ("web.fetch".equals(type)) {
            String url = a.optString("url", "").trim();
            if (url.length() == 0) return err("url 不能为空");
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return err("url 必须以 http:// 或 https:// 开头");
            }
            String html = httpGetText(url);
            if (html == null) return err("抓取失败，请检查网址或网络");
            String text = htmlToText(html);
            if (text.length() > 8000) text = text.substring(0, 8000) + "\n…（已截断）";
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("url", url);
            out.put("text", text);
            return out.toString();
        }

        return err("unknown web tool: " + type);
    }

    /** 发起 GET 请求并整段读取为文本。 */
    private String httpGetText(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 400) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            String charset = conn.getContentType();
            boolean utf8 = charset == null || charset.toLowerCase().indexOf("utf-8") >= 0;
            return new String(bos.toByteArray(), utf8 ? "UTF-8" : "GBK");
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String stripTags(String s) {
        if (s == null) return "";
        String t = s.replaceAll("<[^>]+>", "");
        return unescapeHtml(t).replaceAll("\\s+", " ").trim();
    }

    /** HTML 正文提取：去掉脚本样式，保留段落换行。 */
    private static String htmlToText(String html) {
        String s = html;
        s = s.replaceAll("(?is)<script.*?</script>", " ");
        s = s.replaceAll("(?is)<style.*?</style>", " ");
        s = s.replaceAll("(?is)<head.*?</head>", " ");
        s = s.replaceAll("(?is)<!--.*?-->", " ");
        s = s.replaceAll("(?i)<br\\s*/?>", "\n");
        s = s.replaceAll("(?i)</(p|div|li|h[1-6]|tr)>", "\n");
        s = s.replaceAll("<[^>]+>", " ");
        s = unescapeHtml(s);
        s = s.replaceAll("[ \\t\\x0B\\f\\r]+", " ");
        s = s.replaceAll("\\n\\s*\\n+", "\n");
        return s.trim();
    }

    private static String unescapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
                .replace("&nbsp;", " ").replace("&#183;", "·")
                .replace("&middot;", "·").replace("&hellip;", "…");
    }

    private String execHttp(JSONObject a) throws Exception {
        String url = a.optString("url");
        String method = a.optString("method", "GET");
        String body = a.optString("body", null);
        if (url == null || url.length() == 0) return err("need url");

        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        if (body != null && !"GET".equalsIgnoreCase(method)) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String resp = is == null ? "" : readAll(is);
        JSONObject out = new JSONObject();
        out.put("ok", code < 400);
        out.put("status", code);
        out.put("body", resp);
        return out.toString();
    }

    private String execNotify(JSONObject a) {
        String title = a.optString("title", "DShAndroid");
        String text = a.optString("text", "");
        try {
            android.app.Notification.Builder b;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                b = new android.app.Notification.Builder(ctx, "dsh")
                        .setSmallIcon(android.R.drawable.ic_dialog_info);
            } else {
                b = new android.app.Notification.Builder(ctx)
                        .setSmallIcon(android.R.drawable.ic_dialog_info);
            }
            b.setContentTitle(title).setContentText(text).setAutoCancel(true);
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify((int) (System.currentTimeMillis() & 0xffff), b.build());
            return "{\"ok\":true}";
        } catch (Exception e) {
            return err(String.valueOf(e.getMessage()));
        }
    }

    private static String err(String m) {
        return "{\"ok\":false,\"error\":\"" + escJson(m) + "\"}";
    }

    static String escJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(' ');
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), "UTF-8");
    }

    /** 生成所有已注册工具的 JSON Schema（OpenAI tools 格式）。 */
    public JSONArray schemas() throws Exception {
        JSONArray arr = new JSONArray();
        for (Map.Entry<String, ToolDef> e : registry.entrySet()) {
            ToolDef d = e.getValue();
            JSONObject o = new JSONObject();
            o.put("type", "function");
            JSONObject fn = new JSONObject();
            fn.put("name", safeName(d.name));
            fn.put("description", d.description);
            fn.put("parameters", d.parameters);
            o.put("function", fn);
            arr.put(o);
        }
        return arr;
    }

    /** 执行一次工具调用。 */
    /**
     * 把一次工具调用翻译成一句人话，喂给悬浮窗。
     *
     * <p>悬浮窗只有一行字的位置，「browser.read」这种名字说明不了什么；
     * 显示成「浏览 zhihu.com」「点击 .submit」「命令 ls -la」才有意义。
     */
    private static String describe(String name, String argsJson) {
        JSONObject a;
        try {
            a = argsJson == null || argsJson.length() == 0
                    ? new JSONObject() : new JSONObject(argsJson);
        } catch (Exception e) {
            a = new JSONObject();
        }
        try {
            if (name.startsWith("browser.")) {
                String url = a.optString("url", "");
                String host = hostOf(url);
                if (name.equals("browser.read") || name.equals("browser.js")) {
                    return host.length() > 0 ? "浏览 " + host : "浏览网页";
                }
                if (name.equals("browser.click")) return "点击 " + clip(a.optString("selector", "元素"), 14);
                if (name.equals("browser.type")) return "输入 " + clip(a.optString("text", ""), 14);
                if (name.equals("browser.find")) return "查找 " + clip(a.optString("selector", ""), 14);
                if (name.equals("browser.info")) return "读取页面信息";
                if (name.equals("browser.screenshot")) return "截图";
                if (name.equals("browser.cookies")) return "查看 Cookie";
                return "浏览器";
            }
            if (name.startsWith("web.")) {
                String host = hostOf(a.optString("url", ""));
                return host.length() > 0 ? "联网 " + host : "联网请求";
            }
            if (name.startsWith("a11y.")) {
                String t = name.substring(5);
                if (t.equals("dump") || t.equals("screen")) return "读取屏幕";
                if (t.equals("click")) return "点击屏幕";
                if (t.equals("settext")) return "输入文字";
                if (t.equals("scroll")) return "滚动屏幕";
                if (t.equals("wait")) return "等待界面";
                if (t.equals("app")) return "识别应用";
                return "屏幕操作";
            }
            if (name.startsWith("shell")) {
                String cmd = a.optString("command", a.optString("cmd", ""));
                return cmd.length() > 0 ? "命令 " + clip(cmd, 18) : "执行命令";
            }
            if (name.equals("ask")) return "等待选择";
        } catch (Throwable ignored) {}
        return name;
    }

    private static String hostOf(String url) {
        if (url == null || url.length() == 0) return "";
        try {
            String u = url;
            int p = u.indexOf("://");
            if (p >= 0) u = u.substring(p + 3);
            int slash = u.indexOf('/');
            if (slash >= 0) u = u.substring(0, slash);
            if (u.startsWith("www.")) u = u.substring(4);
            return u;
        } catch (Throwable t) {
            return "";
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String v = s.replace('\n', ' ').trim();
        return v.length() > max ? v.substring(0, max) + "…" : v;
    }

    /** 把 a11y.tap 转成 API 允许的 a11y__tap。 */
    private String safeName(String internal) {
        String pub = internal.replace(".", "__");
        publicNames.put(pub, internal);
        return pub;
    }

    /** 把模型返回的 a11y__tap 还原成内部名。 */
    private String internalName(String fromModel) {
        String internal = publicNames.get(fromModel);
        if (internal != null) return internal;
        // 映射表未命中时做一次反推（兼容重启后直接调用）
        return fromModel.replace("__", ".");
    }

    public String call(String name, String argsJson) {
        name = internalName(name);
        ToolDef def = registry.get(name);
        if (def == null) return err("unknown tool: " + name);
        // 悬浮窗靠这里知道「现在在跑哪个工具、在浏览什么」
        com.dsh.android.kernel.RunStatus.toolStart(name, describe(name, argsJson));
        boolean ok = true;
        try {
            JSONObject args = argsJson == null || argsJson.length() == 0
                    ? new JSONObject() : new JSONObject(argsJson);
            String out = def.executor.execute(args);
            ok = out == null || !out.contains("\"ok\":false");
            // 浏览类工具返回里通常带标题：把「浏览 zhihu.com」补成实际页面名
            if (ok && name.startsWith("browser.") && out != null) {
                try {
                    JSONObject o = new JSONObject(out);
                    String title = o.optString("title", "");
                    if (title.length() > 0) {
                        com.dsh.android.kernel.RunStatus.updateDetail("浏览 " + clip(title, 16));
                    }
                } catch (Throwable ignored) {}
            }
            return out;
        } catch (Exception e) {
            ok = false;
            return err(String.valueOf(e.getMessage()));
        } finally {
            com.dsh.android.kernel.RunStatus.toolEnd(name, ok);
        }
    }
}
