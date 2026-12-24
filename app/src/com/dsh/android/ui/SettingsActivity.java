package com.dsh.android.ui;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.dsh.android.a11y.A11yService;
import com.dsh.android.kernel.C;
import com.dsh.android.kernel.Updater;
import com.dsh.android.llm.LlmClient;
import com.dsh.android.kernel.EventBus;
import com.dsh.android.plugins.PluginHub;
import com.dsh.android.plugins.PluginManager;
import com.dsh.android.plugins.PluginSample;
import com.dsh.android.plugins.PluginStore;
import com.dsh.android.plugins.PluginSpec;
import com.dsh.android.plugins.PluginToolSpec;
import com.dsh.android.tools.ToolRuntime;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/**
 * 设置页。
 *
 * 设计要点：
 * 1. 模型列表不预设，一律从 /models 接口读取；没有 API Key 时不出模型选项。
 * 2. 填完 Key（或改接口地址）立即自动拉取，不需要额外点「验证」。
 * 3. 任何选项改动都只更新对应那一行的文字 + 局部动画，不 recreate() 整页。
 */
public final class SettingsActivity extends Activity implements PluginSection.Host {

    private static final String K_MODELS_CACHE = "models_cache";

    private SharedPreferences sp;
    private static final int REQ_STORAGE = 1001;
    private static final int REQ_IMPORT = 1002;
    private static final int REQ_EXPORT = 1003;
    private static final int REQ_SETTINGS_EXPORT = 1004;
    private static final int REQ_SETTINGS_IMPORT = 1005;
    private boolean pendingDeviceScope = false;
    private LinearLayout scopeShell;

    /** 模型区容器：内容随「有无 Key / 是否读取中」动态重建。 */
    private LinearLayout modelHost;
    private boolean fetching = false;
    private String fetchError = null;

    private PluginSection pluginSection;

    /** 无障碍未开启时的说明位置（跟随连接状态重建）。 */
    private LinearLayout a11yHintHost;

    /** 插件区：内容随扫描结果动态重建。 */
    private PluginManager pluginMgr;
    private LinearLayout pluginHost;

    /** 已绑定到某个配置项的显示行，改值后只刷新这些行。 */
    private final List<BoundRow> bound = new ArrayList<BoundRow>();

    private interface Fmt { String get(); }

    private static final class BoundRow {
        final String key;
        final TextView view;
        final Fmt fmt;
        BoundRow(String key, TextView view, Fmt fmt) {
            this.key = key; this.view = view; this.fmt = fmt;
        }
    }

    // ------------------------------------------------------------ 生命周期

    /**
     * 在 Activity 挂载前把语言与布局方向写进 Configuration。
     *
     * <p>只对具体的 View 调 setLayoutDirection 是不够的：文本方向、系统控件、
     * 资源里的 localizable 值都来自 Configuration 的 Locale。阿拉伯语等 RTL 语言
     * 必须在这里换掉 Locale，系统才会把整个界面镜像过来。
     */
    @Override
    protected void attachBaseContext(android.content.Context base) {
        android.content.res.Configuration cfg =
                new android.content.res.Configuration(base.getResources().getConfiguration());
        com.dsh.android.kernel.Lang.applyTo(cfg, base);
        super.attachBaseContext(base.createConfigurationContext(cfg));
    }

    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FontScale.apply(this);
        // 去掉系统 ActionBar，只保留页面内自绘的返回栏
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        android.app.ActionBar ab = getActionBar();
        if (ab != null) ab.hide();

        Theme.init(this);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Theme.bg()));
        sp = getSharedPreferences(C.SP_NAME, Context.MODE_PRIVATE);
        // 允许调用方指定打开哪一页（聊天页的「管理配置」直接落到接口页）
        int req = getIntent() == null ? -1 : getIntent().getIntExtra("page", -1);
        if (req >= 0) page = req;
        if (savedPage >= 0) {
            page = savedPage;
            savedPage = -1;
        }
        pluginMgr = PluginHub.get();
        pluginSection = new PluginSection(this, this);
        setContentView(build());

        // 已有 Key 但列表为空（比如旧版本升级上来）：进页面静默读一次
        if (keyValue().length() > 0 && cachedModels().isEmpty()) {
            fetchModels(false);
        }
    }

    /** QQ 机器人状态行：页面可见时每秒刷新，正在连接/已就绪能实时看到。 */
    private TextView qqStatusText;
    private final android.os.Handler qqTick = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable qqTickRun = new Runnable() {
        public void run() {
            if (qqStatusText != null) {
                qqStatusText.setText("状态：" + com.dsh.android.kernel.QqConfig.status(SettingsActivity.this));
            }
            qqTick.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onPause() {
        super.onPause();
        qqTick.removeCallbacks(qqTickRun);
    }

    @Override
    protected void onResume() {
        super.onResume();
        qqTick.removeCallbacks(qqTickRun);
        qqTick.postDelayed(qqTickRun, 1000);
        refreshValue("__a11y", false);
        refreshA11yHint();
        // 从系统「显示在其他应用上层」页回来：授权了就补上启动
        if (sp.getBoolean(C.KEY_FLOAT_PENDING, false) && FloatService.canOverlay(this)) {
            sp.edit().putBoolean(C.KEY_FLOAT_PENDING, false)
                    .putBoolean(C.KEY_FLOAT, true).apply();
            FloatService.start(this);
            if (floatToggle != null) floatToggle.setChecked(true);
        }
    }

    private Toggle floatToggle;

    private void openOverlayPermission() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            toast("请在系统设置里允许「显示在其他应用上层」");
        }
    }

    /** 无障碍没开时在开关行下面常驻一段说明，开了就收起来。 */
    private void refreshA11yHint() {
        if (a11yHintHost == null) return;
        a11yHintHost.removeAllViews();

        int st = com.dsh.android.a11y.A11yState.of(this);

        if (st == com.dsh.android.a11y.A11yState.READY) {
            a11yHintHost.addView(divider());
            a11yHintHost.addView(hintRow("无障碍服务已连接，屏幕操作可用。"));
        } else if (st == com.dsh.android.a11y.A11yState.NOT_LISTED) {
            a11yHintHost.addView(divider());
            a11yHintHost.addView(hintRow("系统没有列出本应用的无障碍服务，所以无障碍列表里找不到可以打开的开关。"
                    + "下面几个入口按顺序试，最后一项会生成一份逐项检查结果。"));
        } else if (st == com.dsh.android.a11y.A11yState.ON_NOT_CONNECTED) {
            a11yHintHost.addView(divider());
            a11yHintHost.addView(hintRow("系统里已经打开了这个服务，但当前还没连接上。"
                    + "通常再等一下就好；一直不连的话，把本应用从最近任务里划掉重开一次。"));
        } else {
            a11yHintHost.addView(divider());
            a11yHintHost.addView(hintRow("屏幕操作依赖系统的无障碍服务，需要你在系统设置里开启一次。"
                    + "点上面那一行会直接跳到本应用的开关页。"));
        }

        // 下面这些在所有未连接状态下都提供，顺序＝建议尝试的顺序
        if (st != com.dsh.android.a11y.A11yState.READY) {
            a11yHintHost.addView(actionRow("打开无障碍设置", new View.OnClickListener() {
                public void onClick(View v) {
                    if (!A11yGuide.openSettings(SettingsActivity.this)) {
                        toast("无法打开系统设置，请手动进入 设置 → 无障碍");
                    }
                }
            }));
            a11yHintHost.addView(actionRow("打开应用信息（部分系统需先解除限制）", new View.OnClickListener() {
                public void onClick(View v) {
                    try {
                        startActivity(com.dsh.android.a11y.A11yState.appDetailsIntent(SettingsActivity.this));
                    } catch (Exception e) {
                        toast("无法打开应用信息页");
                    }
                }
            }));
            a11yHintHost.addView(actionRow("尝试用 root 直接开启", new View.OnClickListener() {
                public void onClick(View v) { tryRootEnable(); }
            }));
        }

        a11yHintHost.addView(actionRow("复制无障碍诊断信息", new View.OnClickListener() {
            public void onClick(View v) {
                String d = com.dsh.android.a11y.A11yState.selfTest(SettingsActivity.this)
                        + "\n----\n"
                        + com.dsh.android.a11y.A11yAdmin.diagnostics(SettingsActivity.this);
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("a11y", d));
                toast("已复制，粘贴发给开发者即可定位问题");
            }
        }));
    }

    // ------------------------------------------------------------ 长期记忆

    private void pageMemory(LinearLayout body) {
        final com.dsh.android.kernel.MemoryStore mem =
                new com.dsh.android.kernel.MemoryStore(getFilesDir());

        body.addView(sectionLabel("长期记忆"));
        LinearLayout card = card();
        TextView preview = new TextView(this);
        String cur = mem.read().trim();
        preview.setText(cur.length() == 0 ? "（还没有任何记忆）" : cur);
        preview.setTextSize(13);
        preview.setTextColor(cur.length() == 0 ? Theme.caption() : Theme.text2());
        preview.setPadding(dp(14), dp(12), dp(14), dp(12));
        preview.setMaxLines(12);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(preview);
        card.addView(divider());
        card.addView(actionRow("编辑", new View.OnClickListener() {
            public void onClick(View v) { editMemory(mem, false); }
        }));
        card.addView(divider());
        card.addView(actionRow("清空记忆", Theme.danger(), new View.OnClickListener() {
            public void onClick(View v) {
                new AppDialog.Builder(SettingsActivity.this)
                        .setTitle("清空长期记忆")
                        .setMessage("所有记住的事实都会被删除，无法恢复。")
                        .setPositiveButton("清空", Theme.danger(),
                                new android.content.DialogInterface.OnClickListener() {
                                    public void onClick(android.content.DialogInterface d, int w) {
                                        mem.clear();
                                        fillBody();
                                    }
                                })
                        .setNegativeButton("取消", null)
                        .show();
            }
        }));
        body.addView(card);
        body.addView(hintRow("这份内容会随每次对话一起发给模型。模型可以通过 memory.update 工具"
                + "写入新条目；也可以在这里直接改。有体积上限，超出后会从最早的条目开始丢弃。"));
    }

    /** 编辑记忆：整份文本直接改。 */
    private void editMemory(final com.dsh.android.kernel.MemoryStore mem, boolean unused) {
        final EditText et = new EditText(this);
        et.setText(mem.read());
        et.setTextSize(13);
        et.setTextColor(Theme.text());
        et.setHintTextColor(Theme.caption());
        et.setHint("每行一条，例如：- 2026-11-19 用户偏好深色模式");
        et.setMinLines(6);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        new AppDialog.Builder(this)
                .setTitle("编辑长期记忆")
                .setView(et)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        mem.write(et.getText() == null ? "" : et.getText().toString());
                        toast("已保存");
                        fillBody();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ 定时任务

    private void pageSchedules(LinearLayout body) {
        final com.dsh.android.kernel.ScheduleStore store =
                new com.dsh.android.kernel.ScheduleStore(this);
        final com.dsh.android.kernel.Schedules all = store.load();

        body.addView(sectionLabel("定时任务"));
        LinearLayout card = card();
        if (all.items().isEmpty()) {
            card.addView(hintRow("还没有定时任务。新建后，到点会由系统在后台执行，"
                    + "结果保存为一个名为「定时任务」分组的会话，并推送一条通知。"));
        }
        for (int i = 0; i < all.items().size(); i++) {
            final int idx = i;
            final com.dsh.android.kernel.Schedules.Task t = all.items().get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));

            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            TextView name = new TextView(this);
            name.setText(t.timeText() + "  " + t.repeatText());
            name.setTextSize(14);
            name.setTextColor(t.enabled ? Theme.text() : Theme.caption());
            head.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView toggle = new TextView(this);
            toggle.setText(t.enabled ? "已启用" : "已停用");
            toggle.setTextSize(12);
            toggle.setTextColor(t.enabled ? Theme.accent() : Theme.caption());
            head.addView(toggle);
            row.addView(head);

            TextView prompt = new TextView(this);
            prompt.setText(t.prompt);
            prompt.setTextSize(11);
            prompt.setTextColor(Theme.caption());
            prompt.setMaxLines(2);
            prompt.setEllipsize(TextUtils.TruncateAt.END);
            prompt.setPadding(0, dp(3), 0, 0);
            row.addView(prompt);

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    List<MiniMenu.Item> items = new java.util.ArrayList<MiniMenu.Item>();
                    items.add(MiniMenu.Item.of(t.enabled ? "停用" : "启用", new Runnable() {
                        public void run() {
                            t.enabled = !t.enabled;
                            store.save(all);
                            store.rescheduleAll();
                            fillBody();
                        }
                    }));
                    items.add(MiniMenu.Item.of("立即执行一次", new Runnable() {
                        public void run() {
                            android.content.Intent it =
                                    new android.content.Intent(SettingsActivity.this,
                                            com.dsh.android.service.AutoTaskService.class);
                            it.putExtra("task_id", t.id);
                            if (android.os.Build.VERSION.SDK_INT >= 26) {
                                startForegroundService(it);
                            } else {
                                startService(it);
                            }
                            toast("已触发，稍后查看通知");
                        }
                    }));
                    items.add(MiniMenu.Item.of("删除", new Runnable() {
                        public void run() {
                            store.cancel(t.id);
                            all.remove(idx);
                            store.save(all);
                            store.rescheduleAll();
                            fillBody();
                        }
                    }));
                    MiniMenu.show(SettingsActivity.this, v, t.timeText(), items);
                }
            });
            card.addView(row);
            if (i < all.items().size() - 1) card.addView(divider());
        }
        card.addView(divider());
        card.addView(actionRow("＋ 新建任务", new View.OnClickListener() {
            public void onClick(View v) { editSchedule(store, all); }
        }));
        body.addView(card);
        body.addView(hintRow("使用系统闹钟，不额外申请精确闹钟权限，因此触发时间可能有几分钟误差；"
                + "手机重启后会自动重新登记。"));
    }

    /** 新建任务：提示词 + 时间 + 重复方式。 */
    private void editSchedule(final com.dsh.android.kernel.ScheduleStore store,
                              final com.dsh.android.kernel.Schedules all) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        final EditText etPrompt = fieldInput("", false, "例如：汇总今天的天气和日程");
        final EditText etTime = fieldInput("09:00", false, "HH:mm");
        box.addView(fieldLabel("提示词"));
        box.addView(etPrompt);
        box.addView(fieldLabel("时间（24 小时制，如 09:00）"));
        box.addView(etTime);

        final String[] repeat = {"每天"};
        box.addView(fieldLabel("重复"));
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        final String[] keys = {"每天", "工作日", "一次"};
        for (int i = 0; i < keys.length; i++) {
            final String label = keys[i];
            TextView chip = new TextView(this);
            chip.setText(label);
            chip.setTextSize(12);
            chip.setTextColor(Theme.link());
            chip.setPadding(dp(10), dp(6), dp(10), dp(6));
            chip.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    repeat[0] = label;
                    toast("重复方式：" + label);
                }
            });
            chips.addView(chip);
        }
        box.addView(chips);

        new AppDialog.Builder(this)
                .setTitle("新建定时任务")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String prompt = etPrompt.getText().toString().trim();
                        String time = etTime.getText().toString().trim();
                        if (prompt.length() == 0) {
                            toast("提示词不能为空");
                            return;
                        }
                        int h = 9, m = 0;
                        try {
                            String[] parts = time.split(":");
                            h = Math.max(0, Math.min(23, Integer.parseInt(parts[0].trim())));
                            if (parts.length > 1) m = Math.max(0, Math.min(59, Integer.parseInt(parts[1].trim())));
                        } catch (Throwable t) {
                            toast("时间格式应为 HH:mm");
                            return;
                        }
                        String rep = com.dsh.android.kernel.Schedules.DAILY;
                        if ("工作日".equals(repeat[0])) rep = com.dsh.android.kernel.Schedules.WEEKDAYS;
                        else if ("一次".equals(repeat[0])) rep = com.dsh.android.kernel.Schedules.ONCE;

                        com.dsh.android.kernel.Schedules.Task task =
                                new com.dsh.android.kernel.Schedules.Task("", prompt, h, m, rep);
                        all.add(task);
                        store.save(all);
                        store.rescheduleAll();
                        toast("已保存，到点自动执行");
                        fillBody();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ MCP

    private void pageMcp(LinearLayout body) {
        final org.json.JSONArray servers = com.dsh.android.kernel.McpServers.load(this);

        body.addView(sectionLabel("MCP 服务器"));
        LinearLayout card = card();
        if (servers.length() == 0) {
            card.addView(hintRow("还没有接入 MCP 服务器。接入后，每台服务器会成为一个工具"
                    + "「mcp.名称」，模型可以先用 action=list 查看它的工具，再调用。"));
        }
        for (int i = 0; i < servers.length(); i++) {
            final int idx = i;
            org.json.JSONObject o = servers.optJSONObject(i);
            if (o == null) continue;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            TextView name = new TextView(this);
            name.setText(o.optString("name", "未命名"));
            name.setTextSize(14);
            name.setTextColor(Theme.text());
            row.addView(name);
            TextView sub = new TextView(this);
            sub.setText(o.optString("url", ""));
            sub.setTextSize(11);
            sub.setTextColor(Theme.caption());
            row.addView(sub);
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    List<MiniMenu.Item> items = new java.util.ArrayList<MiniMenu.Item>();
                    items.add(MiniMenu.Item.of("删除", new Runnable() {
                        public void run() {
                            com.dsh.android.kernel.McpServers.remove(SettingsActivity.this, idx);
                            fillBody();
                        }
                    }));
                    MiniMenu.show(SettingsActivity.this, v, null, items);
                }
            });
            card.addView(row);
            if (i < servers.length() - 1) card.addView(divider());
        }
        card.addView(divider());
        card.addView(actionRow("＋ 添加服务器", new View.OnClickListener() {
            public void onClick(View v) { editMcp(); }
        }));
        body.addView(card);
        body.addView(hintRow("只支持 HTTP 型服务器（URL 指向 JSON-RPC 端点）。"
                + "需要令牌时填 Bearer 值。stdio 型服务器在 Android 上无法启动子进程，未支持。"));
    }

    private void editMcp() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));
        final EditText etName = fieldInput("", false, "例如：本机工具");
        final EditText etUrl = fieldInput("", false, "https://example.com/mcp");
        final EditText etToken = fieldInput("", true, "可留空");
        box.addView(fieldLabel("名称"));
        box.addView(etName);
        box.addView(fieldLabel("地址"));
        box.addView(etUrl);
        box.addView(fieldLabel("令牌"));
        box.addView(etToken);

        new AppDialog.Builder(this)
                .setTitle("添加 MCP 服务器")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        String url = etUrl.getText().toString().trim();
                        if (name.length() == 0) {
                            toast("名称不能为空");
                            return;
                        }
                        if (!url.startsWith("http://") && !url.startsWith("https://")) {
                            toast("地址需要以 http:// 或 https:// 开头");
                            return;
                        }
                        com.dsh.android.kernel.McpServers.add(SettingsActivity.this, name, url,
                                etToken.getText().toString().trim());
                        toast("已添加，重开应用后生效");
                        fillBody();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ QQ 机器人

    /**
     * QQ 机器人设置。
     *
     * <p>字段直接铺在页面上，不再藏进二级弹窗：机器人配置是「一次填好几个
     * 值」的场景，弹窗里逐项确认反而更麻烦。
     */
    private void pageQq(LinearLayout body) {
        body.addView(sectionLabel("凭据"));
        LinearLayout cred = card();
        cred.addView(fieldLabel("appId"));
        final EditText etId = fieldInput(com.dsh.android.kernel.QqConfig.appId(this), false, "在 q.qq.com 创建机器人后获得");
        cred.addView(etId);

        cred.addView(fieldLabel("clientSecret（已保存时留空表示不修改）"));
        final EditText etSecret = fieldInput("", true, "只在本机加密保存");
        cred.addView(etSecret);

        cred.addView(divider());
        cred.addView(actionRow("扫码连接（官方绑定流程）", new View.OnClickListener() {
            public void onClick(View v) { startQqBind(); }
        }));
        cred.addView(divider());
        cred.addView(actionRow("保存凭据", new View.OnClickListener() {
            public void onClick(View v) {
                String id = etId.getText().toString().trim();
                String secret = etSecret.getText().toString().trim();
                if (secret.length() == 0) {
                    secret = com.dsh.android.kernel.QqConfig.secret(SettingsActivity.this);
                }
                if (id.length() == 0 || secret.length() == 0) {
                    toast("appId 与 clientSecret 都需要填写");
                    return;
                }
                com.dsh.android.kernel.QqConfig.save(SettingsActivity.this, id, secret);
                toast("已保存（secret 已加密）");
                fillBody();
            }
        }));
        body.addView(cred);

        body.addView(sectionLabel("连接"));
        LinearLayout conn = card();

        // 状态行与启停按钮都留引用：切换时只改文字，不重建整页
        final TextView statusText = new TextView(this);
        qqStatusText = statusText;
        statusText.setText("状态：" + com.dsh.android.kernel.QqConfig.status(this));
        statusText.setTextSize(13);
        statusText.setTextColor(Theme.text2());
        statusText.setPadding(dp(14), dp(12), dp(14), dp(12));
        conn.addView(statusText);
        conn.addView(divider());

        final TextView toggleBtn = new TextView(this);
        toggleBtn.setText(com.dsh.android.kernel.QqConfig.enabled(this) ? "停用机器人" : "启用机器人");
        toggleBtn.setTextSize(14);
        toggleBtn.setTextColor(Theme.link());
        toggleBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        toggleBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toggleQq(!com.dsh.android.kernel.QqConfig.enabled(SettingsActivity.this),
                        toggleBtn, statusText);
            }
        });
        conn.addView(toggleBtn);
        conn.addView(divider());

        conn.addView(actionRow("测试连接", new View.OnClickListener() {
            public void onClick(View v) { testQq(); }
        }));
        conn.addView(divider());
        conn.addView(actionRow("QQ 连接日志", new View.OnClickListener() {
            public void onClick(View v) { gotoPage(19); }
        }));
        body.addView(conn);

        body.addView(sectionLabel("响应范围"));
        LinearLayout scope = card();
        scope.addView(segmentRow("名单模式",
                new HintFn() {
                    public String get() { return "白名单：只响应名单内；黑名单：除名单外都响应"; }
                },
                new ValueIO() {
                    public String get() { return com.dsh.android.kernel.QqConfig.mode(SettingsActivity.this); }
                    public void set(String k) {
                        // 配置是每条消息实时读取的，改完不需要动服务
                        com.dsh.android.kernel.QqConfig.setMode(SettingsActivity.this, k);
                    }
                },
                new String[]{"white", "black", "all"},
                new String[]{"白名单", "黑名单", "全部"}, null));
        scope.addView(divider());
        scope.addView(segmentRow("群聊",
                new HintFn() {
                    public String get() { return "关闭后群里 @ 机器人不会得到回应"; }
                },
                new ValueIO() {
                    public String get() {
                        return com.dsh.android.kernel.QqConfig.allowGroup(SettingsActivity.this) ? "on" : "off";
                    }
                    public void set(String k) {
                        com.dsh.android.kernel.QqConfig.setAllowGroup(SettingsActivity.this, "on".equals(k));
                    }
                },
                new String[]{"on", "off"}, new String[]{"允许", "禁止"}, null));
        scope.addView(divider());
        scope.addView(segmentRow("私聊",
                new HintFn() {
                    public String get() { return "关闭后单聊消息不会得到回应"; }
                },
                new ValueIO() {
                    public String get() {
                        return com.dsh.android.kernel.QqConfig.allowC2c(SettingsActivity.this) ? "on" : "off";
                    }
                    public void set(String k) {
                        com.dsh.android.kernel.QqConfig.setAllowC2c(SettingsActivity.this, "on".equals(k));
                    }
                },
                new String[]{"on", "off"}, new String[]{"允许", "禁止"}, null));
        scope.addView(divider());
        scope.addView(segmentRow("保存聊天记录",
                new HintFn() {
                    public String get() { return "QQ 里的对话是否存进本应用的会话记录"; }
                },
                new ValueIO() {
                    public String get() {
                        return com.dsh.android.kernel.QqConfig.keepHistory(SettingsActivity.this) ? "on" : "off";
                    }
                    public void set(String k) {
                        com.dsh.android.kernel.QqConfig.setKeepHistory(SettingsActivity.this, "on".equals(k));
                    }
                },
                new String[]{"on", "off"}, new String[]{"保留", "不保留"}, null));
        body.addView(scope);

        body.addView(sectionLabel("最近收到的来源"));
        LinearLayout recentCard = card();
        java.util.List<String> recent = com.dsh.android.kernel.QqConfig.recent(this);
        if (recent.isEmpty()) {
            recentCard.addView(hintRow("还没有收到过消息。对方发一条消息后，这里会显示它的 openid。"));
        } else {
            for (int i = 0; i < recent.size(); i++) {
                final String entry = recent.get(i);
                recentCard.addView(actionRow(entry + "  · 点此加入名单", new View.OnClickListener() {
                    public void onClick(View v) {
                        java.util.List<String> cur =
                                com.dsh.android.kernel.QqConfig.whitelist(SettingsActivity.this);
                        String id = entry.substring(entry.indexOf("  ") + 2).trim();
                        if (!cur.contains(id)) cur.add(id);
                        com.dsh.android.kernel.QqConfig.setWhitelist(SettingsActivity.this, cur);
                        toast("已加入名单");
                        fillBody();
                    }
                }));
                if (i < recent.size() - 1) recentCard.addView(divider());
            }
        }
        recentCard.addView(divider());
        recentCard.addView(hintRow("今日已回复 " + com.dsh.android.kernel.QqConfig.todayCount(this)
                + " 条，上限 " + com.dsh.android.kernel.QqConfig.dailyLimitText(this)));

        // 上限可自行设定：填 0 表示不限制
        LinearLayout limitRow = new LinearLayout(this);
        limitRow.setOrientation(LinearLayout.HORIZONTAL);
        limitRow.setGravity(Gravity.CENTER_VERTICAL);
        limitRow.setPadding(dp(14), dp(10), dp(14), dp(10));

        TextView limitLabel = new TextView(this);
        limitLabel.setText("每日回复上限");
        limitLabel.setTextSize(14);
        limitLabel.setTextColor(Theme.text());
        limitRow.addView(limitLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final EditText etLimit = new EditText(this);
        etLimit.setText(String.valueOf(com.dsh.android.kernel.QqConfig.dailyLimit(this)));
        etLimit.setTextSize(13);
        etLimit.setTextColor(Theme.text());
        etLimit.setHintTextColor(Theme.caption());
        etLimit.setHint("0 = 不限制");
        etLimit.setSingleLine(true);
        etLimit.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        etLimit.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
        etLimit.setPadding(dp(10), dp(6), dp(10), dp(6));
        etLimit.setWidth(dp(96));
        limitRow.addView(etLimit);

        TextView limitSave = new TextView(this);
        limitSave.setText("保存");
        limitSave.setTextSize(13);
        limitSave.setTextColor(Theme.link());
        limitSave.setPadding(dp(12), dp(6), dp(2), dp(6));
        limitSave.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n;
                try {
                    n = Integer.parseInt(etLimit.getText().toString().trim());
                } catch (Throwable t) {
                    toast("请填数字，0 表示不限制");
                    return;
                }
                if (n < 0) n = 0;
                com.dsh.android.kernel.QqConfig.setDailyLimit(SettingsActivity.this, n);
                toast(n <= 0 ? "已设为不限制" : "已设为每天 " + n + " 条");
                fillBody();
            }
        });
        limitRow.addView(limitSave);
        recentCard.addView(divider());
        recentCard.addView(limitRow);
        body.addView(recentCard);

        body.addView(sectionLabel("名单"));
        LinearLayout listCard = card();
        StringBuilder cur = new StringBuilder();
        java.util.List<String> list = com.dsh.android.kernel.QqConfig.whitelist(this);
        for (int i = 0; i < list.size(); i++) {
            if (cur.length() > 0) cur.append('\n');
            cur.append(list.get(i));
        }
        final EditText etList = new EditText(this);
        etList.setText(cur.toString());
        etList.setTextSize(13);
        etList.setTextColor(Theme.text());
        etList.setHintTextColor(Theme.caption());
        etList.setHint("群 openid 或用户 openid，一行一个");
        etList.setMinLines(4);
        etList.setGravity(Gravity.TOP | Gravity.START);
        etList.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
        etList.setPadding(dp(12), dp(10), dp(12), dp(10));
        listCard.addView(etList);
        listCard.addView(divider());
        listCard.addView(actionRow("保存名单", new View.OnClickListener() {
            public void onClick(View v) {
                java.util.List<String> out = new java.util.ArrayList<String>();
                String[] parts = etList.getText().toString().split("\n");
                for (int i = 0; i < parts.length; i++) {
                    if (parts[i].trim().length() > 0) out.add(parts[i].trim());
                }
                com.dsh.android.kernel.QqConfig.setWhitelist(SettingsActivity.this, out);
                toast(out.isEmpty() && "white".equals(com.dsh.android.kernel.QqConfig.mode(SettingsActivity.this))
                        ? "白名单为空：当前不会响应任何人" : "已保存 " + out.size() + " 项");
                fillBody();
            }
        }));
        body.addView(listCard);

        body.addView(hintRow("被动回复有 5 分钟窗口，因此机器人会先回「处理中」，"
                + "再把 Agent 的结果作为第二条发出。仅支持官方平台，不使用任何个人号协议。"));
    }

    /** 展示最近收到的原始帧，排查「未连接灵魂」这类问题用。 */
    private void showQqLogs() {
        java.util.List<String> logs = com.dsh.android.kernel.QqConfig.logs(this);
        StringBuilder sb = new StringBuilder();
        if (logs.isEmpty()) {
            sb.append("还没有日志。启用机器人后，握手与事件都会记在这里。");
        } else {
            for (int i = 0; i < logs.size(); i++) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(logs.get(i));
            }
        }
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(sb.toString());
        tv.setTextSize(12);
        tv.setTextColor(Theme.text2());
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(16), dp(12), dp(16), dp(12));

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);

        new AppDialog.Builder(this)
                .setTitle("连接日志")
                .setView(sv)
                .setPositiveButton("清空", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.dsh.android.kernel.QqConfig.clearLogs(SettingsActivity.this);
                        fillBody();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 扫码连接：官方 Agent 接入的三步之一。
     *
     * <p>只填 appId/appSecret 能连上网关、收到 READY，但机器人没有和这个
     * Agent 建立绑定，控制台会显示「服务未连接」且不推送消息。这里走
     * 官方 connector 的 create_bind_task / poll_bind_result 流程完成绑定。
     */
    private void startQqBind() {
        toast("正在创建绑定任务…");
        new Thread(new Runnable() {
            public void run() {
                final com.dsh.android.kernel.QqBind.Task task =
                        com.dsh.android.kernel.QqBind.create();
                if (!task.ok()) {
                    final String err = task.error;
                    runOnUiThread(new Runnable() {
                        public void run() { toast(err); }
                    });
                    return;
                }
                runOnUiThread(new Runnable() {
                    public void run() { showQqBindDialog(task); }
                });
            }
        }, "qq-bind-create").start();
    }

    /** 展示二维码链接，并开始轮询绑定结果。 */
    private void showQqBindDialog(final com.dsh.android.kernel.QqBind.Task task) {
        final android.app.Dialog[] holder = new android.app.Dialog[1];
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(8));

        TextView tip = new TextView(this);
        tip.setText("用手机 QQ 扫描下面链接页面里的二维码；扫码后会自动写入 AppID 与 AppSecret。");
        tip.setTextSize(13);
        tip.setTextColor(Theme.text2());
        tip.setPadding(0, 0, 0, dp(8));
        box.addView(tip);

        TextView url = new TextView(this);
        url.setText(task.url);
        url.setTextSize(11);
        url.setTextColor(Theme.link());
        url.setTextIsSelectable(true);
        url.setPadding(dp(10), dp(10), dp(10), dp(10));
        url.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
        box.addView(url);

        TextView open = new TextView(this);
        open.setText("在浏览器打开");
        open.setTextSize(13);
        open.setTextColor(Theme.link());
        open.setPadding(0, dp(10), 0, dp(4));
        open.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(task.url)));
                } catch (Throwable ignored) {}
            }
        });
        box.addView(open);

        holder[0] = new AppDialog.Builder(this)
                .setTitle("扫码绑定机器人")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();

        final boolean[] gone = {false};
        new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < 150 && !gone[0]; i++) {
                    try { Thread.sleep(2000); } catch (Throwable t) { break; }
                    final com.dsh.android.kernel.QqBind.Result r =
                            com.dsh.android.kernel.QqBind.poll(task);
                    if (r.status == 2 && r.appId.length() > 0 && r.appSecret.length() > 0) {
                        com.dsh.android.kernel.QqConfig.save(SettingsActivity.this,
                                r.appId, r.appSecret);
                        gone[0] = true;
                        runOnUiThread(new Runnable() {
                            public void run() {
                                try { if (holder[0] != null) holder[0].dismiss(); } catch (Throwable ignored) {}
                                toast("绑定成功：AppID " + r.appId);
                                fillBody();
                            }
                        });
                        return;
                    }
                    if (r.status == 3) {
                        gone[0] = true;
                        runOnUiThread(new Runnable() {
                            public void run() { toast("二维码已过期，请重新点扫码连接"); }
                        });
                        return;
                    }
                }
            }
        }, "qq-bind-poll").start();
    }

    /**
     * 完整连接测试：换 token → 取网关 → 真正建立 WebSocket → 等 READY。
     *
     * <p>只测 token 是不够的：token 通过而连接失败，才是「app 说连上了、
     * QQ 说没连上」这种情形的成因。这里把每一步的结果都记进日志。
     */
    private void testQq() {
        final String id = com.dsh.android.kernel.QqConfig.appId(this);
        final String secret = com.dsh.android.kernel.QqConfig.secret(this);
        if (id.length() == 0 || secret.length() == 0) {
            toast("先填写并保存凭据");
            return;
        }
        toast("测试中：换 token → 取网关 → 建连…");
        com.dsh.android.kernel.QqConfig.clearLogs(this);
        new Thread(new Runnable() {
            public void run() {
                StringBuilder sb = new StringBuilder();
                com.dsh.android.kernel.QqSocket sock = null;
                try {
                    com.dsh.android.kernel.QqApi.Token t =
                            com.dsh.android.kernel.QqApi.fetchToken(id, secret);
                    if (!t.ok()) {
                        sb.append("token 失败：").append(t.error);
                        finishTest(sb.toString());
                        return;
                    }
                    sb.append("token 成功\n");
                    com.dsh.android.kernel.QqConfig.log(SettingsActivity.this, "token 成功");

                    String gw = com.dsh.android.kernel.QqApi.gateway(t.value);
                    if (gw.length() == 0) {
                        sb.append("网关获取失败");
                        finishTest(sb.toString());
                        return;
                    }
                    sb.append("网关：").append(gw).append('\n');
                    com.dsh.android.kernel.QqConfig.log(SettingsActivity.this, "网关 " + gw);

                    final boolean[] ready = {false};
                    final StringBuilder close = new StringBuilder();
                    final com.dsh.android.kernel.QqSocket sock2 = new com.dsh.android.kernel.QqSocket();
                    sock = sock2;
                    sock2.connect(gw, new com.dsh.android.kernel.QqSocket.Listener() {
                        public void onOpen() {
                            com.dsh.android.kernel.QqConfig.log(SettingsActivity.this, "WS 握手成功");
                        }
                        public void onText(String text) {
                            com.dsh.android.kernel.QqProtocol.Frame f =
                                    com.dsh.android.kernel.QqProtocol.parseFrame(text);
                            if (f == null) return;
                            com.dsh.android.kernel.QqConfig.log(SettingsActivity.this,
                                    "op=" + f.op + (f.type.length() > 0 ? " t=" + f.type : ""));
                            if (f.op == com.dsh.android.kernel.QqProtocol.OP_HELLO) {
                                try {
                                    sock2.send(com.dsh.android.kernel.QqProtocol.identify(
                                            t.value, com.dsh.android.kernel.QqProtocol.FULL_INTENTS));
                                    com.dsh.android.kernel.QqConfig.log(SettingsActivity.this, "已发送 identify");
                                } catch (Throwable e) {
                                    com.dsh.android.kernel.QqConfig.log(SettingsActivity.this,
                                            "identify 发送失败：" + e.getMessage());
                                }
                            }
                            if ("READY".equals(f.type)) ready[0] = true;
                        }
                        public void onClosed(String reason) {
                            close.append(reason);
                        }
                    });

                    // 最多等 8 秒
                    for (int i = 0; i < 16 && !ready[0]; i++) {
                        Thread.sleep(500);
                    }
                    sb.append(ready[0] ? "✅ READY 收到：连接可用"
                            : "❌ 未收到 READY" + (close.length() > 0 ? "（" + close + "）" : ""));
                } catch (Throwable e) {
                    sb.append("失败：").append(e.getMessage());
                } finally {
                    try { if (sock != null) sock.close(); } catch (Throwable ignored) {}
                }
                finishTest(sb.toString());
            }
        }, "qq-test").start();
    }

    private void finishTest(final String result) {
        com.dsh.android.kernel.QqConfig.setStatus(SettingsActivity.this, result);
        runOnUiThread(new Runnable() {
            public void run() {
                toast(result.replace("\n", " "));
                fillBody();
            }
        });
    }

    /**
     * 启用 / 停用机器人。
     *
     * <p>只更新按钮与状态两行文字，不调用 fillBody：整页重建在视觉上等同于
     * 「应用重载了一遍」，用户会以为是崩溃重启。
     */
    private void toggleQq(boolean on, TextView toggleBtn, TextView statusText) {
        com.dsh.android.kernel.QqConfig.setEnabled(this, on);
        android.content.Intent svc = new android.content.Intent(this,
                com.dsh.android.service.QqBotService.class);
        String result;
        try {
            if (on) {
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                result = "已启用，正在连接…";
            } else {
                stopService(svc);
                result = "已停用";
            }
            com.dsh.android.kernel.QqConfig.setStatus(this, result);
        } catch (Throwable t) {
            result = "操作失败：" + t.getMessage();
        }
        if (toggleBtn != null) {
            toggleBtn.setText(on ? "停用机器人" : "启用机器人");
        }
        if (statusText != null) {
            statusText.setText("状态：" + com.dsh.android.kernel.QqConfig.status(this));
        }
        toast(result);
    }

    // ------------------------------------------------------------ 数据管理

    /**
     * 数据管理：导入、导出、清空。
     *
     * <p>导入按文件内容识别来源（DShAndroid / DeepSeek / ChatGPT / Claude /
     * 通用 JSON、JSONL），认不出就明确报错，不会假装成功。
     */
    private void pageData(LinearLayout body) {
        final com.dsh.android.kernel.SessionStore st =
                new com.dsh.android.kernel.SessionStore(this);

        body.addView(sectionLabel("对话记录"));
        LinearLayout importCard = card();
        importCard.addView(actionRow("导入对话记录", new View.OnClickListener() {
            public void onClick(View v) { pickImport(); }
        }));
        importCard.addView(divider());
        importCard.addView(hintRow("直接选导出的 zip 即可，不用先解压。\n"
                + "已支持：DeepSeek 导出（chat_sessions 内的会话文件）、ChatGPT、"
                + "Claude、本应用的导出包，以及任何「带角色与正文的消息列表」的 JSON。\n"
                + "思考过程会一并保留；工具调用记录与免责声明不会导入。\n"
                + "导入总是新建会话，不会覆盖现有记录。"));
        importCard.addView(divider());
        importCard.addView(actionRow("导出全部对话记录", new View.OnClickListener() {
            public void onClick(View v) { pickExport(); }
        }));
        importCard.addView(divider());
        importCard.addView(hintRow("导出的是一个 json 文件，含所有会话、分支与分组；"
                + "换设备时导入它即可完整搬过去。"));
        body.addView(importCard);

        body.addView(sectionLabel("清空"));
        LinearLayout dangerCard = card();
        dangerCard.addView(actionRow("删除所有历史对话", Theme.danger(), new View.OnClickListener() {
            public void onClick(View v) {
                new AppDialog.Builder(SettingsActivity.this)
                        .setTitle("删除所有历史对话")
                        .setMessage("所有会话、分支和分组都会被删除，无法恢复。"
                                + "建议先导出一份备份。确定吗？")
                        .setPositiveButton("全部删除", Theme.danger(),
                                new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int w) {
                                st.deleteAll();
                                toast("已删除全部历史，并新建了一个空会话");
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        }));
        dangerCard.addView(divider());
        dangerCard.addView(hintRow("只影响本机的会话记录，不影响 API Key、插件与凭据库。"));
        body.addView(dangerCard);

        body.addView(sectionLabel("应用设置备份"));
        LinearLayout backupCard = card();
        backupCard.addView(actionRow("导出应用设置", new View.OnClickListener() {
            public void onClick(View v) { pickSettingsExport(); }
        }));
        backupCard.addView(divider());
        backupCard.addView(actionRow("导入应用设置", new View.OnClickListener() {
            public void onClick(View v) { pickSettingsImport(); }
        }));
        backupCard.addView(divider());
        backupCard.addView(hintRow("备份包含：设置参数、API Key、各套接口配置、QQ 机器人、"
                + "MCP 与定时任务。\n"
                + "注意：为便于跨设备恢复，API Key 与 QQ AppSecret 在备份文件中是明文，"
                + "请妥善保管该文件。导入会覆盖当前同名设置。"));
        body.addView(backupCard);
    }

    private void pickSettingsExport() {
        String name = "dshandroid-settings-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                java.util.Locale.US).format(new java.util.Date()) + ".json";
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(android.content.Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_SETTINGS_EXPORT);
        } catch (Throwable t) {
            toast("没有可用的文件保存位置");
        }
    }

    private void pickSettingsImport() {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(android.content.Intent.EXTRA_MIME_TYPES,
                new String[]{"application/json", "text/plain", "application/octet-stream"});
        try {
            startActivityForResult(i, REQ_SETTINGS_IMPORT);
        } catch (Throwable t) {
            toast("没有可用的文件选择器");
        }
    }

    private void doSettingsExport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                try {
                    org.json.JSONObject all = com.dsh.android.kernel.AppBackup.exportAll(SettingsActivity.this);
                    java.io.OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) throw new Exception("无法写入");
                    os.write(all.toString().getBytes("UTF-8"));
                    os.flush();
                    os.close();
                } catch (Throwable e) { err = e.getMessage(); }
                final String e2 = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (e2 != null) toast("导出失败：" + e2);
                        else toast("已导出应用设置");
                    }
                });
            }
        }, "backup-export").start();
    }

    private void doSettingsImport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                byte[] data = null;
                try { data = readBytes(uri); } catch (Throwable ignored) {}
                String err = (data == null) ? "读不到这个文件"
                        : com.dsh.android.kernel.AppBackup.importAll(SettingsActivity.this,
                                new String(data, java.nio.charset.StandardCharsets.UTF_8));
                // 导入后刷新主题与字号
                final String ferr = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (ferr != null) {
                            toast("导入失败：" + ferr);
                        } else {
                            toast("已导入应用设置");
                            fillBody();
                        }
                    }
                });
            }
        }, "backup-import").start();
    }

    private void pickImport() {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(android.content.Intent.EXTRA_MIME_TYPES,
                new String[]{"application/json", "text/plain", "application/octet-stream",
                        "application/zip", "application/x-zip-compressed", "*/*"});
        try {
            startActivityForResult(i, REQ_IMPORT);
        } catch (Throwable t) {
            toast("没有可用的文件选择器");
        }
    }

    private void pickExport() {
        String name = "dshandroid-chats-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                java.util.Locale.US).format(new java.util.Date()) + ".json";
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(android.content.Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_EXPORT);
        } catch (Throwable t) {
            toast("没有可用的文件保存位置");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (data == null || data.getData() == null) return;
        android.net.Uri uri = data.getData();
        if (req == REQ_IMPORT) doImport(uri);
        else if (req == REQ_EXPORT) doExport(uri);
        else if (req == REQ_SETTINGS_EXPORT) doSettingsExport(uri);
        else if (req == REQ_SETTINGS_IMPORT) doSettingsImport(uri);
        else if (req == REQ_LOG_EXPORT) doLogExport(uri);
    }

    private void doImport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                byte[] data = null;
                try {
                    data = readBytes(uri);
                } catch (Throwable ignored) {}
                if (data == null) {
                    final String msg = "读不到这个文件";
                    runOnUiThread(new Runnable() {
                        public void run() { toast(msg); }
                    });
                    return;
                }
                String error = null;
                int sessionsAdded = 0, messages = 0;
                String format = "";
                try {
                    com.dsh.android.kernel.ChatImport.Result r =
                            com.dsh.android.kernel.ChatImport.parseBytes(data);
                    format = r.format;
                    com.dsh.android.kernel.SessionStore st =
                            new com.dsh.android.kernel.SessionStore(SettingsActivity.this);
                    for (int i = 0; i < r.sessions.size(); i++) {
                        com.dsh.android.kernel.ChatImport.Imported im = r.sessions.get(i);
                        st.importSession(im.title, im.group, im.messages);
                        sessionsAdded++;
                        messages += im.messages.length();
                    }
                } catch (final Throwable t) {
                    error = t.getMessage();
                }
                final String f = format;
                final int sa = sessionsAdded, ms = messages;
                final String err = error;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (err != null) {
                            new AppDialog.Builder(SettingsActivity.this)
                                    .setTitle("导入失败")
                                    .setMessage(err + "\n\n能识别的格式：DeepSeek 导出、ChatGPT 导出、"
                                            + "Claude 导出（zip 直读）、本应用的导出包，以及含 role/content 的 JSON 或 JSONL。")
                                    .setPositiveButton("知道了", null)
                                    .show();
                            return;
                        }
                        new AppDialog.Builder(SettingsActivity.this)
                                .setTitle("导入完成")
                                .setMessage("来源：" + f + "\n会话 " + sa + " 个，消息 " + ms + " 条。"
                                        + "\n\n回到聊天页，打开会话列表就能看到。")
                                .setPositiveButton("知道了", null)
                                .show();
                    }
                });
            }
        }).start();
    }

    private void doExport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                int n = 0;
                try {
                    com.dsh.android.kernel.SessionStore st =
                            new com.dsh.android.kernel.SessionStore(SettingsActivity.this);
                    org.json.JSONObject all = st.exportAll();
                    n = all.optJSONArray("sessions") == null ? 0 : all.optJSONArray("sessions").length();
                    java.io.OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) throw new Exception("无法写入");
                    os.write(all.toString().getBytes("UTF-8"));
                    os.flush();
                    os.close();
                } catch (Throwable t) {
                    err = t.getMessage();
                }
                final String e = err;
                final int count = n;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (e != null) {
                            new AppDialog.Builder(SettingsActivity.this)
                                    .setTitle("导出失败").setMessage(e)
                                    .setPositiveButton("知道了", null).show();
                        } else {
                            toast("已导出 " + count + " 个会话");
                        }
                    }
                });
            }
        }).start();
    }

    private byte[] readBytes(android.net.Uri uri) {
        try {
            java.io.InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 64 * 1024 * 1024) break;   // 64MB 上限，防止选错文件把内存吃光
            }
            in.close();
            return bo.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------ 布局

    /** 0 = 根菜单，其余为子页。 */
    private int page = 0;
    private int savedPage = -1;
    private boolean keyVisible = false;

    /** 外壳只建一次，切页时只换内容，避免整窗重建导致闪一下。 */
    private TextView titleView;
    private LinearLayout bodyBox;

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.bg());
        root.addView(topBar());

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        rootScroll = sv;
        bodyBox = new LinearLayout(this);
        bodyBox.setOrientation(LinearLayout.VERTICAL);
        bodyBox.setPadding(dp(16), dp(4), dp(16), dp(40));
        sv.addView(bodyBox);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        fillBody();
        return root;
    }

    /** 只重建内容区，标题栏与窗口都不动。 */
    private void fillBody() {
        bound.clear();
        if (bodyBox == null) return;
        bodyBox.removeAllViews();
        if (page == 0) pageRoot(bodyBox);
        else if (page == 1) pageApi(bodyBox);
        else if (page == 2) pageFeatures(bodyBox);
        else if (page == 3) pagePlugins(bodyBox);
        else if (page == 4) pageAppearance(bodyBox);
        else if (page == 6) pageLicense(bodyBox);
        else if (page == 7) pageLanguage(bodyBox);
        else if (page == 8) pageVault(bodyBox);
        else if (page == 9) pagePresets(bodyBox);
        else if (page == 10) pageTerminal(bodyBox);
        else if (page == 11) pageBrowser(bodyBox);
        else if (page == 12) pageComputer(bodyBox);
        else if (page == 13) pageData(bodyBox);
        else if (page == 14) pageMemory(bodyBox);
        else if (page == 15) pageSchedules(bodyBox);
        else if (page == 16) pageMcp(bodyBox);
        else if (page == 17) pageQq(bodyBox);
        else if (page == 18) pageRunLog(bodyBox);
        else if (page == 19) pageQqLog(bodyBox);
        else if (page == 20) pageAddProvider(bodyBox);
        else if (page == 21) pageAuthMethod(bodyBox);
        else if (page == 22) pageProviderConfig(bodyBox);
        else if (page == 23) pageFontSize(bodyBox);
        else pageAbout(bodyBox);
    }

    /** 根菜单：顶部三个数值 + 分组入口。 */
    private void pageRoot(LinearLayout body) {
        statsHeader(body);
        body.addView(sectionLabel(Texts.t(this, "settings")));
        LinearLayout c = card();
        c.addView(menuRow(IconView.KEY, Texts.t(this, "endpoint"), Texts.t(this, "sub_endpoint"), 1));
        c.addView(divider());
        c.addView(menuRow(IconView.WRENCH, "功能设置", "悬浮窗、无障碍、上下文记忆", 2));
        c.addView(divider());
        c.addView(menuRow(IconView.PLUGIN, Texts.t(this, "plugins"), Texts.t(this, "sub_plugins"), 3));
        c.addView(divider());
        c.addView(menuRow(IconView.PALETTE, Texts.t(this, "appearance"), Texts.t(this, "sub_appearance"), 4));
        c.addView(divider());
        c.addView(menuRow(IconView.GLOBE, Texts.t(this, "language"), Texts.t(this, "sub_language"), 7));
        c.addView(divider());
        c.addView(menuRow(IconView.LOCK, Texts.t(this, "vault"), "给 AI 用的凭据，不进聊天记录", 8));
        c.addView(divider());
        c.addView(menuRow(IconView.DOC, Texts.t(this, "presets"), "提前交代工作环境与背景", 9));
        c.addView(divider());
        c.addView(menuRow(IconView.TERMINAL, Texts.t(this, "terminal"), "在应用内执行系统命令", 10));
        c.addView(divider());
        c.addView(menuRow(IconView.WINDOW, "内置虚拟机", "实时画面与截图", 12));
        c.addView(divider());
        c.addView(menuRow(IconView.BAG, Texts.t(this, "browser"), "查看 AI 正在访问的页面", 11));
        c.addView(divider());
        c.addView(menuRow(IconView.BOOKMARK, "长期记忆", "AI 跨对话记住的事实，可查看与编辑", 14));
        c.addView(menuRow(IconView.REFRESH, "定时任务", "到点自动执行一条提示词", 15));
        c.addView(menuRow(IconView.PLUGIN, "MCP 服务器", "接入外部工具服务器（HTTP）", 16));
        c.addView(menuRow(IconView.GLOBE, "QQ 机器人", "接入官方 QQ 机器人", 17));
        c.addView(menuRow(IconView.BOOKMARK, "数据管理", "导入 / 导出对话记录、清空历史", 13));
        c.addView(divider());
        c.addView(menuRow(IconView.INFO, Texts.t(this, "about"), Texts.t(this, "sub_about"), 5));
        body.addView(c);
    }

    /** 顶部数值：余额与请求数并排，token 单独一行。 */
    private void statsHeader(LinearLayout body) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(12), 0, 0);
        row.setLayoutParams(rlp);

        LinearLayout left = statCard("账户余额", balanceText(), new View.OnClickListener() {
            public void onClick(View v) { refreshBalance(); }
        });
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        llp.setMargins(0, 0, dp(8), 0);
        row.addView(left, llp);

        LinearLayout right = statCard("API 请求数",
                String.valueOf(com.dsh.android.kernel.UsageStats.requests(this)), null);
        row.addView(right, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(row);

        long total = com.dsh.android.kernel.UsageStats.totalTokens(this);
        long p = com.dsh.android.kernel.UsageStats.promptTokens(this);
        long c = com.dsh.android.kernel.UsageStats.completionTokens(this);
        LinearLayout tok = statCard("累计消耗 token", formatNum(total), null);
        TextView sub = new TextView(this);
        sub.setText("输入 " + formatNum(p) + " · 输出 " + formatNum(c));
        sub.setTextSize(11);
        sub.setTextColor(Theme.caption());
        sub.setPadding(dp(16), 0, dp(16), dp(12));
        tok.addView(sub);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.setMargins(0, dp(8), 0, 0);
        tok.setLayoutParams(tlp);
        body.addView(tok);
    }

    /** 一块数值卡：小标题 + 大数字。 */
    private LinearLayout statCard(String label, String value, View.OnClickListener click) {
        LinearLayout c = card();
        if (click != null) c.setOnClickListener(click);

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextSize(11);
        l.setTextColor(Theme.caption());
        l.setPadding(dp(16), dp(12), dp(16), 0);
        c.addView(l);

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(20);
        v.setTypeface(null, android.graphics.Typeface.BOLD);
        v.setTextColor(Theme.text());
        v.setPadding(dp(16), dp(2), dp(16), dp(12));
        c.addView(v);
        return c;
    }

    private static String formatNum(long n) {
        if (n < 1000) return String.valueOf(n);
        return String.format(java.util.Locale.US, "%,d", n);
    }

    /** 余额：先显示缓存，点一下重新查。 */
    private String balanceText() {
        String cached = sp.getString("balance_cache", "");
        if (cached == null || cached.length() == 0) return "点此查询";
        return cached;
    }

    private void refreshBalance() {
        Snack.show(this, "正在查询余额…");
        new Thread(new Runnable() {
            public void run() {
                final com.dsh.android.kernel.Balance.Info info =
                        com.dsh.android.kernel.Balance.fetch(SettingsActivity.this);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (info.error != null) {
                            Snack.show(SettingsActivity.this, "查询失败：" + info.error);
                            return;
                        }
                        String text = info.amount + " " + info.currency;
                        sp.edit().putString("balance_cache", text).apply();
                        fillBody();
                    }
                });
            }
        }, "balance").start();
    }

    private View menuRow(int icon, final String title, String sub, final int target) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(14), dp(16), dp(14));
        r.setBackground(pressable());

        IconView iv = new IconView(this, icon, 20);
        iv.setColor(Theme.text2());
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(0, 0, dp(14), 0);
        r.addView(iv, ilp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        col.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12);
        s.setTextColor(Theme.caption());
        s.setPadding(0, dp(3), 0, 0);
        col.addView(s);
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = new TextView(this);
        arrow.setText("\u203A");
        arrow.setTextSize(18);
        arrow.setTextColor(Theme.text3());
        r.addView(arrow);

        r.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { gotoPage(target); }
        });
        return r;
    }

    /**
     * 返回键：先回上一级页面，已经在根页面才退出。
     *
     * <p>之前没有接管返回，按一下就直接把整个设置页关掉，
     * 哪怕正停在三层菜单里。
     */
    @Override
    public void onBackPressed() {
        if (!navStack.isEmpty() || page != 0) {
            goBack();
            return;
        }
        super.onBackPressed();
    }

    /** 预设服务商列表：点一个就把名称与地址填好，只需再填 API Key。 */
    private void pickPresetProvider(final com.dsh.android.kernel.SessionStore store,
                                    final com.dsh.android.kernel.Profiles profiles) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(6), dp(14), dp(6));

        for (int i = 0; i < ENDPOINT_PRESETS.length; i++) {
            final String label = ENDPOINT_PRESETS[i][0];
            final String url = ENDPOINT_PRESETS[i][1];
            TextView row = new TextView(this);
            row.setText(label);
            row.setTextSize(14);
            row.setTextColor(Theme.text());
            row.setPadding(dp(6), dp(12), dp(6), dp(12));
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    try { if (presetDialog != null) presetDialog.dismiss(); } catch (Throwable ignored) {}
                    editProfileWithPreset(store, profiles, label, url);
                }
            });
            box.addView(row);
            if (i < ENDPOINT_PRESETS.length - 1) box.addView(divider());
        }

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box);
        presetDialog = new AppDialog.Builder(this)
                .setTitle("选择服务商")
                .setView(sv)
                .setNegativeButton("取消", null)
                .show();
    }

    private android.app.Dialog presetDialog;

    /** 用预设的名称与地址打开编辑弹窗（新增一份配置）。 */
    private void editProfileWithPreset(final com.dsh.android.kernel.SessionStore store,
                                      final com.dsh.android.kernel.Profiles profiles,
                                      final String name, final String baseUrl) {
        final int idx = -1;
        final com.dsh.android.kernel.Profiles.Profile src =
                new com.dsh.android.kernel.Profiles.Profile(name, baseUrl, "", "", "medium");

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        final EditText etName = fieldInput(src.name, false, "配置名称");
        final EditText etBase = fieldInput(src.baseUrl, false, C.DEFAULT_BASE_URL);
        final EditText etKey = fieldInput("", true, "sk-...");
        box.addView(fieldLabel("名称"));
        box.addView(etName);
        box.addView(fieldLabel("接口地址"));
        box.addView(etBase);
        box.addView(fieldLabel("API Key"));
        box.addView(etKey);
        box.addView(hintRow("模型不用在这里填，聊天页的模型弹层会按这套接口读取的列表里直接选。"));

        new AppDialog.Builder(this)
                .setTitle("新增配置 · " + name)
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String n = etName.getText().toString().trim();
                        String b = etBase.getText().toString().trim();
                        String k = etKey.getText().toString().trim();
                        if (n.length() == 0) n = "未命名";
                        if (b.length() == 0) b = C.DEFAULT_BASE_URL;
                        if (profiles.nameTaken(n, idx)) { toast("已有同名配置"); return; }
                        profiles.add(new com.dsh.android.kernel.Profiles.Profile(n, b, k, "", src.level));
                        store.saveProfiles(profiles);
                        toast("已新增配置");
                        fillBody();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 编辑 / 新增一份配置。    /**
     * 编辑 / 新增一份配置。
     *
     * @param idx 已有配置的下标；传 -1 表示新增
     */
    private void editProfile(final com.dsh.android.kernel.SessionStore store,
                             final com.dsh.android.kernel.Profiles profiles, final int idx) {
        final boolean isNew = idx < 0;
        final com.dsh.android.kernel.Profiles.Profile src =
                isNew ? new com.dsh.android.kernel.Profiles.Profile("", C.DEFAULT_BASE_URL, "", "", "medium")
                      : profiles.get(idx).copy();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        final EditText etName = fieldInput(src.name, false, "配置名称，例如「官方」「中转」");
        final EditText etBase = fieldInput(src.baseUrl, false, C.DEFAULT_BASE_URL);
        final EditText etKey = fieldInput(src.apiKey, true, "sk-...");


        box.addView(fieldLabel("名称"));
        box.addView(etName);
        box.addView(fieldLabel("接口地址"));
        box.addView(etBase);

        // 预设地址：点一下填进地址框，仍可继续改
        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        presets.setPadding(0, dp(6), 0, dp(2));
        for (int i = 0; i < ENDPOINT_PRESETS.length; i++) {
            final String label = ENDPOINT_PRESETS[i][0];
            final String url = ENDPOINT_PRESETS[i][1];
            TextView chip = new TextView(this);
            chip.setText(label);
            chip.setTextSize(11);
            chip.setTextColor(Theme.link());
            chip.setPadding(dp(8), dp(5), dp(8), dp(5));
            chip.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    etBase.setText(url);
                    if (etName.getText().toString().trim().length() == 0) etName.setText(label);
                }
            });
            presets.addView(chip);
        }
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(presets);
        box.addView(hs);

        box.addView(fieldLabel("API Key"));
        box.addView(etKey);
        box.addView(hintRow("模型不需要在这里填：聊天页的模型弹层会按这套接口读取的列表里直接选。"));

        new AppDialog.Builder(this)
                .setTitle(isNew ? "新增配置" : "编辑配置")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        String base = etBase.getText().toString().trim();
                        String key = etKey.getText().toString().trim();
                        String model = src.model;   // 上次在该接口用过的模型，换接口时保留
                        if (name.length() == 0) name = "未命名";
                        if (profiles.nameTaken(name, idx)) {
                            toast("已有同名配置");
                            return;
                        }
                        com.dsh.android.kernel.Profiles.Profile p =
                                new com.dsh.android.kernel.Profiles.Profile(
                                        name,
                                        base.length() == 0 ? C.DEFAULT_BASE_URL : base,
                                        key, model == null ? "" : model, src.level);
                        p.format = src.format;
                        if (isNew) profiles.add(p);
                        else profiles.update(idx, p);
                        store.saveProfiles(profiles);
                        toast(isNew ? "已新增配置" : "已保存");
                        fillBody();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private ScrollView rootScroll;
    /** 每个设置页记住滚动位置：从子页返回时回到原处，而不是跳回顶部。 */
    private final int[] scrollByPage = new int[32];

    /** 页面返回栈：子页按返回键回到进入它的那一页，而不是直接回设置首页。 */
    private final java.util.ArrayList<Integer> navStack = new java.util.ArrayList<Integer>();
    private boolean navGoingBack = false;

    /** 回到上一页（或退出设置）。 */
    private void goBack() {
        if (!navStack.isEmpty()) {
            int prev = navStack.remove(navStack.size() - 1);
            navGoingBack = true;
            gotoPage(prev);
            return;
        }
        if (page != 0) {
            navGoingBack = true;
            gotoPage(0);
            return;
        }
        finish();
    }

    /** 清掉返回栈后进入某页（例如保存配置后回接口列表，返回不该再回到表单）。 */
    private void gotoPageReset(int target) {
        navStack.clear();
        navGoingBack = true;
        gotoPage(target);
    }

    private void gotoPage(int target) {
        if (!navGoingBack && page != target) navStack.add(page);
        navGoingBack = false;
        if (rootScroll != null && page >= 0 && page < scrollByPage.length) {
            scrollByPage[page] = rootScroll.getScrollY();
        }
        page = target;
        final int restore = (target >= 0 && target < scrollByPage.length) ? scrollByPage[target] : 0;
        if (titleView != null) titleView.setText(pageTitle());
        fillBody();
        // 等新内容完成布局再滚：post 会在测量之前执行，scrollTo 会被
        // 夹到旧内容的高度（=0），于是每次都回到顶部。用 PreDraw 才可靠。
        if (rootScroll != null) {
            rootScroll.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                        public boolean onPreDraw() {
                            try {
                                rootScroll.getViewTreeObserver().removeOnPreDrawListener(this);
                            } catch (Throwable ignored) {}
                            rootScroll.scrollTo(0, restore);
                            return true;
                        }
                    });
        }
        bodyBox.setAlpha(0f);
        bodyBox.setTranslationX(dp(10));
        bodyBox.animate().alpha(1f).translationX(0).setDuration(170).start();
    }

    // ------------------------------------------------------------ 接口与密钥

    /** 常用接口地址；选中后填进「地址」输入框，仍可继续改。 */
    static final String[][] ENDPOINT_PRESETS = {
            {"DeepSeek 官方", "https://api.deepseek.com"},
            {"OpenAI", "https://api.openai.com/v1"},
            {"Anthropic（OpenAI 兼容）", "https://api.anthropic.com/v1"},
            {"Google Gemini（OpenAI 兼容）", "https://generativelanguage.googleapis.com/v1beta/openai/"},
            {"xAI Grok", "https://api.x.ai/v1"},
            {"Kimi（Moonshot）", "https://api.moonshot.cn/v1"},
            {"智谱 GLM", "https://open.bigmodel.cn/api/paas/v4"},
            {"通义千问（兼容模式）", "https://dashscope.aliyuncs.com/compatible-mode/v1"},
            {"OpenRouter", "https://openrouter.ai/api/v1"},
            {"硅基流动", "https://api.siliconflow.cn/v1"},
            {"本地 Ollama", "http://127.0.0.1:11434/v1"},
    };

    /**
     * 接口与密钥：改成「配置档案」列表。
     *
     * <p>一份档案 = 一组地址 + 密钥 + 模型。常用多套（官方、中转、本地）
     * 时可以并存，点一下就切换，不必反复输入密钥。
     */
    private void pageApi(LinearLayout body) {
        final com.dsh.android.kernel.SessionStore store =
                new com.dsh.android.kernel.SessionStore(this);
        final com.dsh.android.kernel.Profiles profiles = store.profiles();

        body.addView(sectionLabel("配置档案"));
        LinearLayout listCard = card();
        for (int i = 0; i < profiles.items().size(); i++) {
            final int idx = i;
            final com.dsh.android.kernel.Profiles.Profile pf = profiles.items().get(i);
            final boolean activeNow = i == profiles.activeIndex();

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            row.setBackground(pressable());

            LinearLayout titleRow = new LinearLayout(this);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView name = new TextView(this);
            name.setText(pf.name == null || pf.name.length() == 0 ? "未命名" : pf.name);
            name.setTextSize(14);
            name.setTextColor(Theme.text());
            titleRow.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView mark = new TextView(this);
            mark.setText(activeNow ? "使用中" : "切换");
            mark.setTextSize(12);
            mark.setTextColor(activeNow ? Theme.accent() : Theme.link());
            titleRow.addView(mark);
            row.addView(titleRow);

            TextView sub = new TextView(this);
            sub.setText((pf.baseUrl == null || pf.baseUrl.length() == 0 ? "未填地址" : pf.baseUrl)
                    + (pf.model == null || pf.model.length() == 0 ? "" : "  ·  " + pf.model));
            sub.setTextSize(11);
            sub.setTextColor(Theme.caption());
            sub.setPadding(0, dp(3), 0, 0);
            row.addView(sub);

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (activeNow) {
                        openConfigPage(idx);
                        return;
                    }
                    profiles.setActive(idx);
                    store.saveProfiles(profiles);
                    toast("已切换到「" + profiles.active().name + "」");
                    fillBody();
                }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    List<MiniMenu.Item> items = new java.util.ArrayList<MiniMenu.Item>();
                    items.add(MiniMenu.Item.of("编辑", new Runnable() {
                        public void run() { openConfigPage(idx); }
                    }));
                    items.add(MiniMenu.Item.of("删除", new Runnable() {
                        public void run() {
                            String nm = profiles.get(idx) == null ? "" : profiles.get(idx).name;
                            profiles.remove(idx);
                            store.saveProfiles(profiles);
                            toast("已删除「" + nm + "」"
                                    + (profiles.items().isEmpty() ? "，当前没有配置" : ""));
                            fillBody();
                        }
                    }));
                    MiniMenu.show(SettingsActivity.this, v, pf.name, items);
                    return true;
                }
            });
            listCard.addView(row);
            if (i < profiles.items().size() - 1) listCard.addView(divider());
        }
        listCard.addView(divider());
        listCard.addView(actionRow("＋ 添加 AI 服务商", new View.OnClickListener() {
            public void onClick(View v) { gotoPage(20); }
        }));
        body.addView(listCard);
        body.addView(hintRow("每份配置各自保存地址、密钥与模型。聊天页标题下方的模型弹层里也能直接切换。"));

        body.addView(sectionLabel("模型"));
        LinearLayout modelCard = card();
        modelHost = new LinearLayout(this);
        modelHost.setOrientation(LinearLayout.VERTICAL);
        modelCard.addView(modelHost);
        modelCard.addView(divider());
        modelCard.addView(actionRow("重新读取模型列表", new View.OnClickListener() {
            public void onClick(View v) { fetchModels(true); }
        }));
        body.addView(modelCard);
        rebuildModelHost(false);

        body.addView(hintRow("模型与推理强度在聊天页标题下方切换。"));

        body.addView(sectionLabel("网络"));
        LinearLayout netCard = card();
        String uaNow = sp.getString(C.KEY_USER_AGENT, "");
        netCard.addView(actionRow("User-Agent" + (uaNow.trim().length() == 0 ? "（默认）" : "：" + uaNow),
                new View.OnClickListener() {
                    public void onClick(View v) { showUaDialog(); }
                }));
        body.addView(netCard);
        body.addView(hintRow("自定义请求的 User-Agent，留空使用默认 DShAndroid/" + C.VERSION + "。仅作用于对话请求。"));
    }

    /** 自定义 User-Agent 弹窗。 */
    private void showUaDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        final EditText et = fieldInput(sp.getString(C.KEY_USER_AGENT, ""), false,
                "留空使用默认 DShAndroid/" + C.VERSION);
        box.addView(fieldLabel("User-Agent"));
        box.addView(et);
        box.addView(hintRow("发送给模型接口的 User-Agent 头。留空恢复默认。"));

        new AppDialog.Builder(this)
                .setTitle("User-Agent")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        sp.edit().putString(C.KEY_USER_AGENT, v).apply();
                        com.dsh.android.kernel.AppLog.i(SettingsActivity.this, "设置",
                                "User-Agent = " + (v.length() == 0 ? "默认" : v));
                        toast(v.length() == 0 ? "已恢复默认 User-Agent" : "已保存 User-Agent");
                        fillBody();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private TextView fieldLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(11);
        t.setTextColor(Theme.caption());
        t.setPadding(dp(14), dp(12), dp(14), dp(2));
        return t;
    }

    private EditText fieldInput(String value, boolean secret, String hint) {
        EditText et = new EditText(this);
        et.setText(value);
        et.setHint(hint);
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setTextColor(Theme.text());
        et.setHintTextColor(Theme.caption());
        et.setPadding(dp(14), dp(11), dp(14), dp(11));
        et.setBackground(Theme.round(Theme.surface2(), Theme.R_LG, this));
        et.setInputType(InputType.TYPE_CLASS_TEXT
                | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                          : InputType.TYPE_TEXT_VARIATION_URI));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(14), dp(4), dp(14), dp(6));
        et.setLayoutParams(lp);
        return et;
    }


    // ------------------------------------------------------------ 更新

    private TextView updateStatusView;
    /** 检查中标志：避免连点触发多次请求。 */
    private boolean checking = false;

    private void setUpdateStatus(String text) {
        if (updateStatusView != null) updateStatusView.setText(text);
    }

    // ------------------------------------------------------------ 工具能力

    // ------------------------------------------------------------ 功能设置

    /**
     * 功能设置：把「要开/要关的能力」集中在一页。
     *
     * <p>以前这些散在「工具能力」和「悬浮窗」两页里，找一个开关要翻两层。
     * 现在按能力分组：屏幕操作、悬浮窗、上下文记忆，以后新增的能力也加在这里。
     */
    private void pageFeatures(LinearLayout body) {
        // ---- 联网搜索 ----
        body.addView(sectionLabel("联网搜索"));
        LinearLayout webCard = card();
        webCard.addView(switchRow("联网搜索", "开启后模型可用本地 web__search / web__fetch 查资料",
                sp.getBoolean("web_search", false),
                new CompoundCallback() {
                    public void onChanged(boolean checked) {
                        sp.edit().putBoolean("web_search", checked).apply();
                    }
                }));
        body.addView(webCard);
        body.addView(hintRow("开启时，工具表里会带上本地 web__search（搜索）与 web__fetch（读网页）；"
                + "关闭时这两个工具不声明，模型不能联网。终端、文件、屏幕等本地工具不受影响。"));

        // ---- 屏幕操作 ----
        body.addView(sectionLabel("屏幕操作"));
        LinearLayout a11yCard = card();
        a11yCard.addView(switchRow("屏幕操作（无障碍）", "允许 Agent 读取和操作屏幕",
                sp.getBoolean(C.KEY_A11Y_ENABLED, true),
                new CompoundCallback() {
                    public void onChanged(boolean checked) {
                        sp.edit().putBoolean(C.KEY_A11Y_ENABLED, checked).apply();
                    }
                }));
        a11yCard.addView(divider());
        a11yCard.addView(row("开启屏幕操作", "__a11y",
                new Fmt() {
                    public String get() {
                        return com.dsh.android.a11y.A11yState.describe(SettingsActivity.this);
                    }
                },
                new View.OnClickListener() {
                    public void onClick(View v) {
                        int st = com.dsh.android.a11y.A11yState.of(SettingsActivity.this);
                        if (st == com.dsh.android.a11y.A11yState.NOT_LISTED) {
                            // 服务没被系统列出：无障碍页里根本没有这个开关，先去解除受限设置
                            A11yGuide.showDialog(SettingsActivity.this, false);
                            return;
                        }
                        if (!A11yGuide.openSettings(SettingsActivity.this)) {
                            toast("无法打开系统设置，请手动进入 设置 → 无障碍");
                        }
                    }
                }, true));
        a11yHintHost = new LinearLayout(this);
        a11yHintHost.setOrientation(LinearLayout.VERTICAL);
        a11yCard.addView(a11yHintHost);
        body.addView(a11yCard);

        // ---- 悬浮窗 ----
        body.addView(sectionLabel("悬浮窗"));
        LinearLayout floatCard = card();
        final boolean can = FloatService.canOverlay(this);
        floatCard.addView(hintRow(can
                ? "已获得「显示在其他应用上层」权限。"
                : "需要先在系统设置里允许「显示在其他应用上层」，否则气泡不会出现。"));

        floatCard.addView(divider());
        LinearLayout floatRow = new LinearLayout(this);
        floatRow.setOrientation(LinearLayout.HORIZONTAL);
        floatRow.setGravity(Gravity.CENTER_VERTICAL);
        floatRow.setPadding(dp(16), dp(12), dp(16), dp(12));

        LinearLayout floatCol = new LinearLayout(this);
        floatCol.setOrientation(LinearLayout.VERTICAL);
        TextView floatTitle = new TextView(this);
        floatTitle.setText("显示悬浮窗");
        floatTitle.setTextSize(15);
        floatTitle.setTextColor(Theme.text());
        floatCol.addView(floatTitle);
        TextView floatSub = new TextView(this);
        floatSub.setText("任务运行时显示一个贴边胶囊：在干什么、多久、可暂停");
        floatSub.setTextSize(12);
        floatSub.setTextColor(Theme.caption());
        floatSub.setPadding(0, dp(3), 0, 0);
        floatCol.addView(floatSub);
        floatRow.addView(floatCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        floatToggle = new Toggle(this);
        floatToggle.setChecked(sp.getBoolean(C.KEY_FLOAT, false) && can);
        floatToggle.setOnChangeListener(new Toggle.OnChange() {
            public void onChanged(boolean on) {
                if (on) {
                    if (!FloatService.canOverlay(SettingsActivity.this)) {
                        sp.edit().putBoolean(C.KEY_FLOAT_PENDING, true).apply();
                        floatToggle.setChecked(false);
                        openOverlayPermission();
                        return;
                    }
                    sp.edit().putBoolean(C.KEY_FLOAT, true).apply();
                    FloatService.start(SettingsActivity.this);
                } else {
                    sp.edit().putBoolean(C.KEY_FLOAT, false).apply();
                    if (sp.getBoolean(C.KEY_KEEPALIVE, false)) {
                        FloatService.start(SettingsActivity.this, false);
                    } else {
                        FloatService.stop(SettingsActivity.this);
                    }
                }
            }
        });
        floatRow.addView(floatToggle);
        floatCard.addView(floatRow);

        floatCard.addView(divider());
        floatCard.addView(switchRow("后台常驻", "挂一条常驻通知吊住进程，避免系统把无障碍服务一起回收",
                sp.getBoolean(C.KEY_KEEPALIVE, false),
                new CompoundCallback() {
                    public void onChanged(boolean on) {
                        sp.edit().putBoolean(C.KEY_KEEPALIVE, on).apply();
                        if (on) {
                            FloatService.start(SettingsActivity.this, sp.getBoolean(C.KEY_FLOAT, false));
                        } else if (!sp.getBoolean(C.KEY_FLOAT, false)) {
                            FloatService.stop(SettingsActivity.this);
                        }
                    }
                }));

        floatCard.addView(divider());
        floatCard.addView(actionRow("授予悬浮窗权限", new View.OnClickListener() {
            public void onClick(View v) { openOverlayPermission(); }
        }));
        body.addView(floatCard);

        // ---- 上下文记忆 ----
        body.addView(sectionLabel("上下文记忆"));
        LinearLayout memCard = card();
        memCard.addView(switchRow("自动压缩上下文", "接近上限时把较早的对话压成摘要，避免请求被拒",
                sp.getBoolean(C.KEY_AUTO_COMPACT, true),
                new CompoundCallback() {
                    public void onChanged(boolean on) {
                        sp.edit().putBoolean(C.KEY_AUTO_COMPACT, on).apply();
                    }
                }));
        memCard.addView(divider());
        memCard.addView(row("当前会话", "__ctx",
                new Fmt() {
                    public String get() {
                        try {
                            com.dsh.android.kernel.SessionStore st = new com.dsh.android.kernel.SessionStore(SettingsActivity.this);
                            org.json.JSONArray hist = st.loadCurrentHistory();
                            int n = hist.length();
                            int tok = com.dsh.android.llm.HistoryCompactor.estimate(hist);
                            return n + " 条消息 · 约 " + tok + " token";
                        } catch (Throwable t) {
                            return "—";
                        }
                    }
                },
                new View.OnClickListener() {
                    public void onClick(View v) { toast("这是当前会话的上下文占用估算"); }
                }, true));
        memCard.addView(divider());
        memCard.addView(actionRow("立即压缩当前会话", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    com.dsh.android.kernel.SessionStore st =
                            new com.dsh.android.kernel.SessionStore(SettingsActivity.this);
                    org.json.JSONArray hist = st.loadCurrentHistory();
                    com.dsh.android.llm.HistoryCompactor.Report rep =
                            com.dsh.android.llm.HistoryCompactor.fit(hist, 1, 14000);
                    st.saveHistory(st.currentId(), hist);
                    toast(rep.changed
                            ? "已压缩：" + rep.tokensBefore + " → " + rep.tokensAfter + " token"
                            : "当前不需要压缩");
                } catch (Throwable t) {
                    toast("压缩失败：" + t.getMessage());
                }
            }
        }));
        body.addView(memCard);
    }

    // ------------------------------------------------------------ 插件

    private void pagePlugins(LinearLayout body) {
        // ---- 插件 ----
        body.addView(sectionLabel("插件"));
        LinearLayout pluginCard = card();
        pluginCard.addView(hintRow("把 plugin.json 放进下面这个目录，工具就会出现在对话里。"
                + "一个插件一个文件夹，或者直接放单个 .json 文件都可以。"));
        pluginCard.addView(divider());
        pluginCard.addView(actionRow("插件目录 · 点击复制路径", new View.OnClickListener() {
            public void onClick(View v) {
                String p = pluginMgr().store().primaryPath();
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("path", p));
                toast("已复制：" + p);
            }
        }));
        pluginCard.addView(divider());
        pluginCard.addView(actionRow("重新扫描插件", new View.OnClickListener() {
            public void onClick(View v) { rescanPlugins(); }
        }));
        pluginCard.addView(divider());
        pluginCard.addView(actionRow("打开插件市场", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(SettingsActivity.this, MarketActivity.class));
                } catch (Exception e) {
                    toast("无法打开插件市场");
                }
            }
        }));
        pluginCard.addView(divider());
        pluginCard.addView(actionRow("查看插件格式示例", new View.OnClickListener() {
            public void onClick(View v) { showPluginSample(); }
        }));
        pluginHost = new LinearLayout(this);
        pluginHost.setOrientation(LinearLayout.VERTICAL);
        pluginCard.addView(pluginHost);
        body.addView(pluginCard);
        pluginSection.rebuild(false);
        pluginSection.rebuild(false);
    }

    // ------------------------------------------------------------ 外观

    private void pageAppearance(LinearLayout body) {
        // ---- 外观 ----
        body.addView(sectionLabel("外观"));
        LinearLayout uiCard = card();
        uiCard.addView(segmentRow("主题",
                new HintFn() {
                    public String get() { return "跟随系统时随系统深色模式自动切换"; }
                },
                new ValueIO() {
                    public String get() { return Theme.mode(SettingsActivity.this); }
                    public void set(String k) {
                        Theme.setMode(SettingsActivity.this, k);
                        // 主题要重绘所有颜色：等这次点击画完再整体淡入淡出重建
                        SettingsActivity.this.findViewById(android.R.id.content)
                                .post(new Runnable() {
                                    public void run() { applyThemeReveal(); }
                                });
                    }
                },
                new String[]{Theme.MODE_SYSTEM, Theme.MODE_LIGHT, Theme.MODE_DARK},
                new String[]{"跟随系统", "浅色", "深色"}, null));

        // 字体大小：独立页面（实时预览 + 拖动滑块）
        uiCard.addView(divider());
        uiCard.addView(actionRow("字体大小", new View.OnClickListener() {
            public void onClick(View v) { gotoPage(23); }
        }));

        // Android 12+ 才有效：从系统壁纸取色
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            uiCard.addView(divider());
            uiCard.addView(segmentRow("动态取色",
                    new HintFn() {
                        public String get() { return "跟随系统壁纸的强调色（Android 12+）"; }
                    },
                    new ValueIO() {
                        public String get() {
                            return getSharedPreferences("dshandroid", MODE_PRIVATE)
                                    .getBoolean("dynamic_color", true) ? "on" : "off";
                        }
                        public void set(String k) {
                            getSharedPreferences("dshandroid", MODE_PRIVATE).edit()
                                    .putBoolean("dynamic_color", "on".equals(k)).apply();
                            // 只刷新本页配色即可；整页重建会让用户以为应用被重启
                            Theme.init(SettingsActivity.this);
                            fillBody();
                        }
                    },
                    new String[]{"on", "off"},
                    new String[]{"开启", "关闭"}, null));
        }
        body.addView(uiCard);
    }

    private void checkUpdate() {
        if (checking) return;
        checking = true;
        setUpdateStatus("正在检查…");
        Updater.checkAsync(this, new Updater.Callback() {
            public void onResult(Updater.Release r, String error) {
                checking = false;
                setUpdateStatus(error != null ? ("检查失败：" + error)
                        : (r == null ? "已是最新版本" : "有新版本：" + r.version));
                if (error != null) {
                    toast(error);
                } else if (r != null) {
                    showUpdate(r);
                } else {
                    toast("已是最新版本");
                }
            }
        });
    }

    /** 更新提示统一走公共卡片。 */
    private void showUpdate(final Updater.Release r) {
        UpdateSheet.show(this, r);
    }

    private void open(String url) {
        if (url == null || url.length() == 0) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
        } catch (Exception e) {
            toast("没有可用的浏览器");
        }
    }

    // ------------------------------------------------------------ 关于

    /** 显示运行日志：最近 300 行，可复制、可清空。 */
    private void showRunLog() {
        String log = com.dsh.android.kernel.AppLog.tail(this, 300);
        if (log.trim().length() == 0) log = "（暂无运行日志）";
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(log);
        tv.setTextSize(11);
        tv.setTextColor(Theme.text2());
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);

        new AppDialog.Builder(this)
                .setTitle("运行日志")
                .setView(sv)
                .setPositiveButton("清空", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.dsh.android.kernel.AppLog.clear(SettingsActivity.this);
                        toast("已清空运行日志");
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    // ------------------------------------------------------------ 日志页

    private static final int REQ_LOG_EXPORT = 1006;
    private String pendingLogText = "";

    /** 把日志导出成一个文本文件。 */
    private void exportLog(String content, String prefix) {
        pendingLogText = content == null ? "" : content;
        String name = prefix + "-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                java.util.Locale.US).format(new java.util.Date()) + ".txt";
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(android.content.Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_LOG_EXPORT);
        } catch (Throwable t) {
            toast("没有可用的文件保存位置");
        }
    }

    /** 运行日志（独立页面）。 */
    private void pageRunLog(LinearLayout body) {
        String log = com.dsh.android.kernel.AppLog.read(this);
        body.addView(sectionLabel("运行日志"));
        LinearLayout card = card();
        card.addView(actionRow("导出日志", new View.OnClickListener() {
            public void onClick(View v) {
                exportLog(com.dsh.android.kernel.AppLog.read(SettingsActivity.this), "dshandroid-run-log");
            }
        }));
        card.addView(divider());
        card.addView(actionRow("清空日志", Theme.danger(), new View.OnClickListener() {
            public void onClick(View v) {
                com.dsh.android.kernel.AppLog.clear(SettingsActivity.this);
                toast("已清空运行日志");
                fillBody();
            }
        }));
        body.addView(card);

        TextView tv = new TextView(this);
        tv.setText(log.trim().length() == 0 ? "（暂无运行日志）" : log);
        tv.setTextSize(11);
        tv.setTextColor(Theme.text2());
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        body.addView(tv);
    }

    /** QQ 连接日志（独立页面）。 */
    private void pageQqLog(LinearLayout body) {
        java.util.List<String> logs = com.dsh.android.kernel.QqConfig.logs(this);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < logs.size(); i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(logs.get(i));
        }
        body.addView(sectionLabel("QQ 连接日志"));
        LinearLayout card = card();
        card.addView(actionRow("导出日志", new View.OnClickListener() {
            public void onClick(View v) {
                StringBuilder b = new StringBuilder();
                java.util.List<String> l = com.dsh.android.kernel.QqConfig.logs(SettingsActivity.this);
                for (int i = 0; i < l.size(); i++) {
                    if (b.length() > 0) b.append('\n');
                    b.append(l.get(i));
                }
                exportLog(b.toString(), "dshandroid-qq-log");
            }
        }));
        card.addView(divider());
        card.addView(actionRow("清空日志", Theme.danger(), new View.OnClickListener() {
            public void onClick(View v) {
                com.dsh.android.kernel.QqConfig.clearLogs(SettingsActivity.this);
                toast("已清空 QQ 连接日志");
                fillBody();
            }
        }));
        body.addView(card);

        TextView tv = new TextView(this);
        tv.setText(sb.length() == 0 ? "（暂无连接日志）" : sb.toString());
        tv.setTextSize(11);
        tv.setTextColor(Theme.text2());
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        body.addView(tv);
    }

    private void doLogExport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                try {
                    java.io.OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) throw new Exception("无法写入");
                    os.write(pendingLogText.getBytes("UTF-8"));
                    os.flush();
                    os.close();
                } catch (Throwable e) { err = e.getMessage(); }
                final String e2 = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        toast(e2 != null ? "导出失败：" + e2 : "已导出日志");
                    }
                });
            }
        }, "log-export").start();
    }

    // ------------------------------------------------------------ 添加 AI 服务商

    /** id, 名称, 说明, 默认地址, 自动追加 /v1, 图标色, 图标字符, 短名 */
    private static final String[][] AI_PROVIDERS = {
            {"deepseek", "DeepSeek",
                    "DeepSeek 官方 API（deepseek-chat / deepseek-flash）",
                    "https://api.deepseek.com", "1", "#4D6BFE", "D", "DeepSeek"},
            {"openai", "OpenAI / Compatible API",
                    "支持 Codex、DeepSeek、Moonshot、Groq 等兼容厂商",
                    "https://api.openai.com", "1", "#0EA5E9", "O", "OpenAI"},
            {"anthropic", "Anthropic / Compatible API",
                    "支持 Claude 及兼容 Anthropic 协议的服务商",
                    "https://api.anthropic.com", "1", "#D97757", "A", "Anthropic"},
            {"gemini", "Google Gemini",
                    "支持 Gemini 系列及 Google AI Studio",
                    "https://generativelanguage.googleapis.com/v1beta/openai", "0", "#4E8DF5", "G", "Gemini"},
            {"xai", "xAI (Grok)",
                    "支持 Grok 系列模型",
                    "https://api.x.ai", "1", "#111827", "x", "Grok"},
            {"kimi", "Kimi（Moonshot）",
                    "支持 Kimi K2 等 moonshot 系列模型",
                    "https://api.moonshot.cn", "1", "#5B5BD6", "K", "Kimi"},
            {"openrouter", "OpenRouter",
                    "聚合 GPT、Claude、Gemini、Llama 等主流模型",
                    "https://openrouter.ai/api", "1", "#22C55E", "R", "OpenRouter"},
    };


    private String addProvShort = "OpenAI";
    private String addProvHost = "https://api.openai.com";
    private boolean addProvAutoV1 = true;
    private String addProvFormat = "chat";
    /** >=0 表示正在编辑已有配置，-1 表示新增。 */
    private int editIdx = -1;

    /** 编辑已有配置：打开与「添加 AI 服务商」相同的整页配置页。 */
    private void openConfigPage(int idx) {
        com.dsh.android.kernel.SessionStore store =
                new com.dsh.android.kernel.SessionStore(SettingsActivity.this);
        com.dsh.android.kernel.Profiles profiles = store.profiles();
        com.dsh.android.kernel.Profiles.Profile p = profiles.get(idx);
        String host = p.baseUrl == null ? "" : p.baseUrl;
        while (host.endsWith("/")) host = host.substring(0, host.length() - 1);
        boolean v1 = host.endsWith("/v1");
        if (v1) host = host.substring(0, host.length() - 3);
        addProvShort = p.name == null ? "" : p.name;
        addProvHost = host;
        addProvAutoV1 = v1;
        addProvFormat = "responses".equals(p.format) ? "responses" : "chat";
        editIdx = idx;
        gotoPage(22);
    }

    /** 圆角方块里的单字母图标。 */
    private TextView glyphBox(String glyph, String colorHex) {
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setTextSize(15);
        tv.setTextColor(0xFFFFFFFF);
        tv.setGravity(Gravity.CENTER);
        int color = 0xFF0EA5E9;
        try {
            color = (int) (Long.parseLong(colorHex.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable ignored) {}
        tv.setBackground(Theme.round(color, Theme.R_MD, this));
        tv.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(38)));
        return tv;
    }

    /** 服务商行：图标 + 标题 + 说明 + ›。 */
    private View providerRow(String title, String sub, String glyph, String color,
                             View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(12), dp(12));
        row.setBackground(pressable());
        row.setOnClickListener(click);

        row.addView(glyphBox(glyph, color));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        col.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12);
        s.setTextColor(Theme.caption());
        s.setPadding(0, dp(3), 0, 0);
        col.addView(s);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(12);
        row.addView(col, lp);

        TextView chev = new TextView(this);
        chev.setText("›");
        chev.setTextSize(20);
        chev.setTextColor(Theme.caption());
        row.addView(chev);
        return row;
    }

    /** 第 20 页：添加 AI 服务商（选服务商）。 */
    private void pageAddProvider(LinearLayout body) {
        body.addView(sectionLabel("选择 AI 服务商"));
        LinearLayout c = card();
        for (int i = 0; i < AI_PROVIDERS.length; i++) {
            final String[] p = AI_PROVIDERS[i];
            c.addView(providerRow(p[1], p[2], p[6], p[5], new View.OnClickListener() {
                public void onClick(View v) {
                    addProvShort = p[7];
                    addProvHost = p[3];
                    addProvAutoV1 = "1".equals(p[4]);
                    addProvFormat = "chat";
                    editIdx = -1;
                    gotoPage(21);
                }
            }));
            if (i < AI_PROVIDERS.length - 1) c.addView(divider());
        }
        body.addView(c);
        body.addView(hintRow("你可以添加同一服务商的多个实例（例如工作和个人账户）。"
                + "OpenAI 和 Anthropic 也支持兼容的第三方端点——选择匹配的协议后再设置自定义 API Base URL。"));

        LinearLayout c2 = card();
        c2.addView(providerRow("新增配置", "手动填写名称、地址与 API Key，设置与其他服务商相同",
                "＋", "#64748B", new View.OnClickListener() {
                    public void onClick(View v) {
                        addProvShort = "自定义";
                        addProvHost = "";
                        addProvAutoV1 = true;
                        addProvFormat = "chat";
                        editIdx = -1;
                        gotoPage(22);
                    }
                }));
        body.addView(c2);
    }

    /** 第 21 页：选择身份验证方式（API Key / OAuth）。 */
    private void pageAuthMethod(LinearLayout body) {
        body.addView(sectionLabel("选择身份验证方式"));
        LinearLayout c = card();
        c.addView(providerRow("API Key",
                "支持 OpenAI 官方 API 与兼容的第三方端点",
                "⚿", "#64748B", new View.OnClickListener() {
                    public void onClick(View v) { gotoPage(22); }
                }));
        c.addView(divider());
        c.addView(providerRow("OAuth", "使用 " + addProvShort + " 账号登录",
                "◉", "#64748B", new View.OnClickListener() {
                    public void onClick(View v) {
                        toast("OAuth 登录暂未接入，请先用 API Key");
                    }
                }));
        body.addView(c);
        body.addView(hintRow("选择与你账户匹配的身份验证方式。OAuth 通过服务商的网页流程登录；"
                + "API Key 使用账户面板里的密钥。"));
    }

    /** 第 22 页：配置服务商（标识 / 凭证 / 端点 / API FORMAT）。 */
    private void pageProviderConfig(LinearLayout body) {
        // ---- 标识 ----
        body.addView(sectionLabel("标识"));
        LinearLayout c1 = card();
        c1.addView(fieldLabel("标签"));
        final EditText etTag = fieldInput(addProvShort, false, "例如 OpenAI");
        c1.addView(etTag);
        c1.addView(divider());
        c1.addView(hintRow("标签会显示在服务商列表和模型选择器里。"));
        body.addView(c1);

        // ---- 凭证 ----
        body.addView(sectionLabel("凭证"));
        LinearLayout c2 = card();
        c2.addView(fieldLabel("API Key"));
        LinearLayout keyRow = new LinearLayout(this);
        keyRow.setOrientation(LinearLayout.HORIZONTAL);
        keyRow.setGravity(Gravity.CENTER_VERTICAL);
        keyRow.setPadding(dp(14), dp(4), dp(10), dp(6));

        final com.dsh.android.kernel.SessionStore st =
                new com.dsh.android.kernel.SessionStore(SettingsActivity.this);
        final com.dsh.android.kernel.Profiles.Profile pfOld =
                editIdx >= 0 ? st.profiles().get(editIdx) : null;

        final EditText etKey = new EditText(this);
        if (pfOld != null && pfOld.apiKey != null && pfOld.apiKey.length() > 0) {
            etKey.setText(pfOld.apiKey);
        }
        etKey.setHint("sk-...");
        etKey.setTextSize(14);
        etKey.setSingleLine(true);
        etKey.setTextColor(Theme.text());
        etKey.setHintTextColor(Theme.caption());
        etKey.setBackground(Theme.round(Theme.surface2(), Theme.R_LG, this));
        etKey.setPadding(dp(12), dp(11), dp(12), dp(11));
        etKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyRow.addView(etKey, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final EyeIcon eye = new EyeIcon(this);
        eye.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean show = !eye.isOpen();
                eye.setOpen(show);
                etKey.setInputType(InputType.TYPE_CLASS_TEXT
                        | (show ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                                : InputType.TYPE_TEXT_VARIATION_PASSWORD));
                etKey.setSelection(etKey.getText().length());
            }
        });
        keyRow.addView(eye, new LinearLayout.LayoutParams(dp(34), dp(34)));
        c2.addView(keyRow);
        c2.addView(divider());
        c2.addView(hintRow("密钥只保存在本机的配置档案里。"));
        body.addView(c2);

        // ---- 端点 ----
        body.addView(sectionLabel("端点"));
        LinearLayout c3 = card();
        c3.addView(fieldLabel("自定义 API 地址（可选）"));
        final EditText etHost = fieldInput(addProvHost, false, "https://api.example.com");
        c3.addView(etHost);
        c3.addView(divider());

        LinearLayout v1row = new LinearLayout(this);
        v1row.setOrientation(LinearLayout.HORIZONTAL);
        v1row.setGravity(Gravity.CENTER_VERTICAL);
        v1row.setPadding(dp(16), dp(12), dp(14), dp(12));
        LinearLayout v1col = new LinearLayout(this);
        v1col.setOrientation(LinearLayout.VERTICAL);
        TextView v1t = new TextView(this);
        v1t.setText("自动追加 \"/v1\"");
        v1t.setTextSize(15);
        v1t.setTextColor(Theme.text());
        v1col.addView(v1t);
        TextView v1s = new TextView(this);
        v1s.setText("\"/v1\" 会自动追加 —— 只填主机部分即可。");
        v1s.setTextSize(12);
        v1s.setTextColor(Theme.caption());
        v1s.setPadding(0, dp(3), 0, 0);
        v1col.addView(v1s);
        v1row.addView(v1col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final Toggle v1sw = new Toggle(this);
        v1sw.setChecked(addProvAutoV1);
        v1row.addView(v1sw);
        c3.addView(v1row);
        c3.addView(divider());
        c3.addView(hintRow("留空使用默认端点。\"/v1\" 会自动追加 —— 只填主机部分。"));
        body.addView(c3);

        // ---- API FORMAT ----
        body.addView(sectionLabel("API FORMAT"));
        LinearLayout c4 = card();
        c4.addView(fieldLabel("接口格式"));
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(14), dp(6), dp(14), dp(10));

        final boolean isResp = "responses".equals(addProvFormat);
        TextView seg1 = new TextView(this);
        seg1.setText(isResp ? "Chat Completions" : "✓ Chat Completions");
        seg1.setTextSize(13);
        seg1.setTextColor(isResp ? Theme.caption() : Theme.link());
        if (!isResp) seg1.setBackground(Theme.round(Theme.primarySoft(), Theme.R_MD, this));
        seg1.setPadding(dp(12), dp(8), dp(12), dp(8));
        seg1.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!"chat".equals(addProvFormat)) { addProvFormat = "chat"; fillBody(); }
            }
        });
        seg.addView(seg1);

        TextView seg2 = new TextView(this);
        seg2.setText(isResp ? "✓ Responses API" : "Responses API");
        seg2.setTextSize(13);
        seg2.setTextColor(isResp ? Theme.link() : Theme.caption());
        if (isResp) seg2.setBackground(Theme.round(Theme.primarySoft(), Theme.R_MD, this));
        seg2.setPadding(dp(12), dp(8), dp(12), dp(8));
        seg2.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!"responses".equals(addProvFormat)) { addProvFormat = "responses"; fillBody(); }
            }
        });
        seg.addView(seg2);
        c4.addView(seg);
        c4.addView(divider());
        c4.addView(hintRow(isResp
                ? "POST /responses 格式：input / instructions / 流式事件按 OpenAI Responses API 解析。"
                : "标准的 /v1/chat/completions 格式，兼容大多数 OpenAI 兼容服务。"));
        body.addView(c4);

        // ---- 添加按钮 ----
        TextView add = new TextView(this);
        add.setText(editIdx >= 0 ? "保存修改" : "添加 AI 服务商");
        add.setTextSize(15);
        add.setGravity(Gravity.CENTER);
        add.setPadding(dp(16), dp(15), dp(16), dp(15));
        add.setTextColor(Theme.onPrimary());
        add.setBackground(Theme.round(Theme.primary(), Theme.R_XL, this));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(0, dp(16), 0, dp(8));
        add.setLayoutParams(blp);
        add.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String tag = etTag.getText().toString().trim();
                if (tag.length() == 0) tag = addProvShort;
                String host = etHost.getText().toString().trim();
                if (host.length() == 0) host = addProvHost;
                while (host.endsWith("/")) host = host.substring(0, host.length() - 1);
                if (v1sw.isChecked() && !host.endsWith("/v1")) host = host + "/v1";
                String key = etKey.getText().toString().trim();
                if (key.length() == 0) { toast("请先填写 API Key"); return; }

                com.dsh.android.kernel.SessionStore store =
                        new com.dsh.android.kernel.SessionStore(SettingsActivity.this);
                com.dsh.android.kernel.Profiles profiles = store.profiles();
                if (profiles.nameTaken(tag, editIdx)) { toast("已有同名配置"); return; }
                if (editIdx >= 0) {
                    com.dsh.android.kernel.Profiles.Profile old = profiles.get(editIdx);
                    com.dsh.android.kernel.Profiles.Profile np =
                            new com.dsh.android.kernel.Profiles.Profile(tag, host, key,
                                    old.model == null ? "" : old.model, old.level);
                    np.format = "responses".equals(addProvFormat) ? "responses" : "chat";
                    profiles.update(editIdx, np);
                    store.saveProfiles(profiles);
                    com.dsh.android.kernel.AppLog.i(SettingsActivity.this, "配置",
                            "修改配置：" + tag + " → " + host + " · " + np.format);
                    toast("已保存：" + tag);
                } else {
                    com.dsh.android.kernel.Profiles.Profile np =
                            new com.dsh.android.kernel.Profiles.Profile(tag, host, key, "", "medium");
                    np.format = "responses".equals(addProvFormat) ? "responses" : "chat";
                    profiles.add(np);
                    store.saveProfiles(profiles);
                    com.dsh.android.kernel.AppLog.i(SettingsActivity.this, "配置",
                            "添加 AI 服务商：" + tag + " → " + host + " · " + np.format);
                    toast("已添加服务商：" + tag);
                }
                editIdx = -1;
                gotoPageReset(1);
            }
        });
        body.addView(add);
    }

    /** 第 23 页：字体大小 —— 预览区实时随滑块变化，底部「跟随系统」开关 + 拖动滑块。 */
    private void pageFontSize(LinearLayout body) {
        final String cur = FontScale.keyOf(SettingsActivity.this);
        final boolean followSys = "sys".equals(cur);

        // ---- 预览 ----
        LinearLayout pv = new LinearLayout(this);
        pv.setOrientation(LinearLayout.VERTICAL);
        pv.setPadding(dp(2), dp(4), dp(2), dp(14));

        LinearLayout bubbleRow = new LinearLayout(this);
        bubbleRow.setOrientation(LinearLayout.HORIZONTAL);
        bubbleRow.setGravity(Gravity.END);
        final TextView bubble = new TextView(this);
        bubble.setText("预览文字大小");
        bubble.setTextColor(Theme.text());
        bubble.setBackground(Theme.round(Theme.surface2(), 18f, this));
        bubble.setPadding(dp(16), dp(12), dp(16), dp(12));
        bubbleRow.addView(bubble);
        pv.addView(bubbleRow);

        final TextView p1 = new TextView(this);
        p1.setText("你可以拖动滑块来调整字体大小。");
        p1.setTextColor(Theme.text());
        p1.setPadding(0, dp(20), 0, 0);
        pv.addView(p1);

        final TextView p2 = new TextView(this);
        p2.setText("如果在使用过程中存在问题或建议，可到作者的 GitHub 项目页反馈。");
        p2.setTextColor(Theme.text());
        p2.setPadding(0, dp(14), 0, 0);
        pv.addView(p2);
        body.addView(pv);

        // ---- 底部面板 ----
        LinearLayout panel = card();

        LinearLayout sysRow = new LinearLayout(this);
        sysRow.setOrientation(LinearLayout.HORIZONTAL);
        sysRow.setGravity(Gravity.CENTER_VERTICAL);
        sysRow.setPadding(dp(16), dp(13), dp(14), dp(13));
        TextView sysT = new TextView(this);
        sysT.setText("跟随系统");
        sysT.setTextSize(15);
        sysT.setTextColor(Theme.text());
        sysRow.addView(sysT, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final Toggle sysSw = new Toggle(this);
        sysSw.setChecked(followSys);
        sysRow.addView(sysSw);
        panel.addView(sysRow);
        panel.addView(divider());

        // 滑块行：A —— 刻度/滑块 —— A
        LinearLayout sliderRow = new LinearLayout(this);
        sliderRow.setOrientation(LinearLayout.HORIZONTAL);
        sliderRow.setGravity(Gravity.CENTER_VERTICAL);
        sliderRow.setPadding(dp(16), dp(6), dp(16), dp(12));

        TextView aSmall = new TextView(this);
        aSmall.setText("A");
        aSmall.setTextSize(12);
        aSmall.setTextColor(Theme.caption());
        sliderRow.addView(aSmall);

        final android.widget.FrameLayout ff = new android.widget.FrameLayout(this);
        final TextView knobLabel = new TextView(this);
        knobLabel.setTextSize(12);
        knobLabel.setTextColor(Theme.caption());
        knobLabel.setText(FontSlider.labelAt(FontSlider.indexOf(cur)));
        ff.addView(knobLabel);

        final FontSlider fs = new FontSlider(this);
        fs.setIndex(FontSlider.indexOf(cur));
        android.widget.FrameLayout.LayoutParams flp = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = dp(22);
        ff.addView(fs, flp);
        sliderRow.addView(ff, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView aBig = new TextView(this);
        aBig.setText("A");
        aBig.setTextSize(20);
        aBig.setTextColor(Theme.caption());
        sliderRow.addView(aBig);
        panel.addView(sliderRow);
        body.addView(panel);

        // 当前缩放系数：跟随系统时取系统 fontScale
        final float[] curScale = {followSys
                ? android.content.res.Resources.getSystem().getConfiguration().fontScale
                : FontSlider.scaleAt(FontSlider.indexOf(cur))};
        final Runnable applyPreview = new Runnable() {
            public void run() {
                float k = curScale[0];
                bubble.setTextSize(17f * k);
                p1.setTextSize(18f * k);
                p2.setTextSize(18f * k);
            }
        };
        final Runnable placeLabel = new Runnable() {
            public void run() {
                int w = fs.getWidth();
                if (w <= 0) return;
                float inset = 18f * getResources().getDisplayMetrics().density;
                float span = FontSlider.KEYS.length - 1;
                float x = inset + (w - inset * 2) * (fs.index() / span);
                float lx = x - knobLabel.getWidth() / 2f;
                knobLabel.setX(Math.max(0f, Math.min(w - knobLabel.getWidth(), lx)));
            }
        };
        ff.post(placeLabel);
        applyPreview.run();

        sysSw.setOnChangeListener(new Toggle.OnChange() {
            public void onChanged(boolean checked) {
                if (checked) {
                    FontScale.set(SettingsActivity.this, "sys");
                    FontScale.apply(SettingsActivity.this);
                    curScale[0] = android.content.res.Resources.getSystem()
                            .getConfiguration().fontScale;
                } else {
                    String k = FontSlider.keyAt(fs.index());
                    FontScale.set(SettingsActivity.this, k);
                    FontScale.apply(SettingsActivity.this);
                    curScale[0] = FontSlider.scaleAt(fs.index());
                }
                applyPreview.run();
            }
        });

        fs.setOnChangeListener(new FontSlider.OnChange() {
            public void onChanged(int i, String key) {
                if (sysSw.isChecked()) sysSw.setChecked(false);
                FontScale.set(SettingsActivity.this, key);
                FontScale.apply(SettingsActivity.this);
                curScale[0] = FontSlider.scaleAt(i);
                knobLabel.setText(FontSlider.labelAt(i));
                applyPreview.run();
                placeLabel.run();
            }
        });
    }

    private void pageAbout(LinearLayout body) {
        // ---- 版本 ----
        body.addView(sectionLabel("版本"));
        LinearLayout verCard = card();
        verCard.addView(row("当前版本", null, new Fmt() {
            public String get() { return C.VERSION; }
        }, null, false));
        verCard.addView(divider());
        verCard.addView(actionRow("运行日志", new View.OnClickListener() {
            public void onClick(View v) { gotoPage(18); }
        }));
        body.addView(verCard);

        // ---- 更新 ----
        body.addView(sectionLabel("更新"));
        LinearLayout upCard = card();
        updateStatusView = new TextView(this);
        updateStatusView.setTextSize(13);
        updateStatusView.setTextColor(Theme.text());
        updateStatusView.setPadding(dp(16), dp(14), dp(16), dp(14));
        updateStatusView.setText(Updater.lastCheckedText(this));
        upCard.addView(updateStatusView);
        upCard.addView(divider());
        upCard.addView(actionRow("检查更新", new View.OnClickListener() {
            public void onClick(View v) { checkUpdate(); }
        }));
        upCard.addView(divider());
        upCard.addView(switchRow("自动检查更新", "每次打开应用时查一次，每天最多一次",
                Updater.autoEnabled(this), new CompoundCallback() {
                    public void onChanged(boolean checked) {
                        Updater.setAutoEnabled(SettingsActivity.this, checked);
                    }
                }));
        upCard.addView(divider());
        upCard.addView(switchRow("接收 Beta 版本", "开启后，测试版本也会提示更新",
                Updater.betaEnabled(this), new CompoundCallback() {
                    public void onChanged(boolean checked) {
                        Updater.setBetaEnabled(SettingsActivity.this, checked);
                    }
                }));
        body.addView(upCard);

        // ---- 开源 ----
        body.addView(sectionLabel("开源"));
        LinearLayout osCard = card();
        osCard.addView(hintRow("本项目以 MIT 协议开源，构建脚本随源码一起提供，可以自己跑一遍再签名。"));
        osCard.addView(divider());
        osCard.addView(actionRow("源码仓库", new View.OnClickListener() {
            public void onClick(View v) { open(com.dsh.android.kernel.About.REPO); }
        }));
        osCard.addView(divider());
        osCard.addView(actionRow("开源许可", new View.OnClickListener() {
            public void onClick(View v) { gotoPage(6); }
        }));
        body.addView(osCard);

        // ---- 作者 ----
        body.addView(sectionLabel("作者"));
        LinearLayout auCard = card();
        auCard.addView(hintRow("问题反馈与建议请走仓库 issue，能最快被看到。"));
        auCard.addView(divider());
        auCard.addView(actionRow("GitHub", new View.OnClickListener() {
            public void onClick(View v) { open(com.dsh.android.kernel.About.GITHUB); }
        }));
        auCard.addView(divider());
        auCard.addView(actionRow("提交 issue", new View.OnClickListener() {
            public void onClick(View v) { open(com.dsh.android.kernel.About.ISSUES); }
        }));
        body.addView(auCard);
    }

    // ------------------------------------------------------------ 语言

    private void pageLanguage(LinearLayout body) {
        java.util.List<com.dsh.android.kernel.Lang.Item> items = com.dsh.android.kernel.Lang.all();
        String sel = com.dsh.android.kernel.Lang.selected(this);
        String sys = com.dsh.android.kernel.Lang.systemTag(this);

        body.addView(sectionLabel(Texts.t(this, "language")));
        LinearLayout c = card();
        c.addView(langRow(null, Texts.t(this, "lang_follow"), systemLabel(sys),
                sel == null || com.dsh.android.kernel.Lang.SYSTEM.equals(sel)));
        body.addView(c);

        body.addView(sectionLabel(Texts.t(this, "lang_builtin")));
        LinearLayout builtin = card();
        boolean first = true;
        for (int i = 0; i < items.size(); i++) {
            com.dsh.android.kernel.Lang.Item it = items.get(i);
            if (!com.dsh.android.kernel.Lang.isBuiltin(it.code)) continue;
            if (!first) builtin.addView(divider());
            first = false;
            builtin.addView(langRow(it.code, it.display(),
                    it.rtl ? Texts.t(this, "lang_rtl") : "", it.code.equals(sel)));
        }
        body.addView(builtin);

        body.addView(sectionLabel(Texts.t(this, "lang_packs")));
        LinearLayout packs = card();
        boolean firstPack = true;
        for (int i = 0; i < items.size(); i++) {
            final com.dsh.android.kernel.Lang.Item it = items.get(i);
            if (com.dsh.android.kernel.Lang.isBuiltin(it.code)) continue;
            if (!firstPack) packs.addView(divider());
            firstPack = false;

            boolean installed = com.dsh.android.kernel.LangPack.installed(this, it.code);
            String sub = installed
                    ? (it.rtl ? Texts.t(this, "lang_rtl") : "")
                    : Texts.t(this, "lang_download");
            View row = langRow(installed ? it.code : null, it.display(), sub, it.code.equals(sel));
            if (!installed) {
                row.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        downloadPack(it);
                    }
                });
            }
            packs.addView(row);
        }
        body.addView(packs);

        LinearLayout acts = card();
        acts.addView(actionRow("更新已下载的语言包", new View.OnClickListener() {
            public void onClick(View v) {
                Snack.show(SettingsActivity.this, "正在更新语言包…");
                new Thread(new Runnable() {
                    public void run() {
                        final int failed = com.dsh.android.kernel.LangPack.updateInstalled(SettingsActivity.this);
                        runOnUiThread(new Runnable() {
                            public void run() {
                                Snack.show(SettingsActivity.this,
                                        failed == 0 ? "语言包已是最新" : ("有 " + failed + " 个更新失败"));
                                fillBody();
                            }
                        });
                    }
                }, "langpack-update").start();
            }
        }));
        body.addView(acts);

        body.addView(hintRow(Texts.t(this, "lang_note")));
    }

    /** 下载语言包，成功后立即应用。 */
    private void downloadPack(final com.dsh.android.kernel.Lang.Item it) {
        Snack.show(this, Texts.t(this, "lang_downloading") + " " + it.display());
        new Thread(new Runnable() {
            public void run() {
                final String err = com.dsh.android.kernel.LangPack.download(SettingsActivity.this, it.code);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (err != null) {
                            Snack.show(SettingsActivity.this,
                                    Texts.t(SettingsActivity.this, "lang_failed") + "：" + err);
                            return;
                        }
                        com.dsh.android.kernel.Lang.setSelected(SettingsActivity.this, it.code);
                        savedPage = page;
                        recreate();
                    }
                });
            }
        }, "langpack").start();
    }

    private String systemLabel(String tag) {
        com.dsh.android.kernel.Lang.Item it = com.dsh.android.kernel.Lang.byCode(tag);
        return it != null ? it.display() : tag;
    }

    /** 一行语言；code 为 null 表示「跟随系统」。 */
    private View langRow(final String code, String title, String sub, boolean selected) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(12), dp(16), dp(12));
        r.setBackground(pressable());

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(14);
        t.setTextColor(selected ? Theme.link() : Theme.text());
        col.addView(t);
        if (sub != null && sub.length() > 0) {
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextSize(11);
            s.setTextColor(Theme.caption());
            s.setPadding(0, dp(2), 0, 0);
            col.addView(s);
        }
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (selected) {
            TextView check = new TextView(this);
            check.setText("\u2713");
            check.setTextSize(15);
            check.setTextColor(Theme.link());
            r.addView(check);
        }

        r.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                com.dsh.android.kernel.Lang.setSelected(SettingsActivity.this,
                        code == null ? com.dsh.android.kernel.Lang.SYSTEM : code);
                // 必须 recreate：Locale 与布局方向是在 attachBaseContext 里生效的，
                // 只 setContentView 不会重新走那条路径，RTL 语言会看不出变化。
                savedPage = page;
                recreate();
            }
        });
        return r;
    }

    // ------------------------------------------------------------ 记忆库

    private void pageVault(LinearLayout body) {
        java.util.List<com.dsh.android.kernel.Vault.Item> items =
                com.dsh.android.kernel.Vault.list(this);

        body.addView(sectionLabel("记忆库"));
        body.addView(hintRow("这里的值加密保存在本机，AI 只能把值直接填进屏幕输入框，"
                + "不会读到内容，也不会出现在聊天记录里。"));

        LinearLayout c = card();
        c.addView(actionRow("新增条目", new View.OnClickListener() {
            public void onClick(View v) { editVault(null); }
        }));
        body.addView(c);

        if (items.isEmpty()) {
            body.addView(hintRow("还没有条目。可以把常用网站的账号密码放进来。"));
            return;
        }

        LinearLayout list = card();
        for (int i = 0; i < items.size(); i++) {
            final com.dsh.android.kernel.Vault.Item it = items.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(16), dp(12), dp(16), dp(12));
            row.setBackground(pressable());

            TextView name = new TextView(this);
            name.setText(it.name);
            name.setTextSize(15);
            name.setTextColor(Theme.text());
            row.addView(name);

            TextView note = new TextView(this);
            note.setText(it.note == null || it.note.length() == 0 ? "（无说明）" : it.note);
            note.setTextSize(12);
            note.setTextColor(Theme.caption());
            note.setPadding(0, dp(3), 0, 0);
            row.addView(note);

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { editVault(it); }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    confirmDelete(it);
                    return true;
                }
            });

            if (i > 0) list.addView(divider());
            list.addView(row);
        }
        body.addView(list);
    }

    private void editVault(final com.dsh.android.kernel.Vault.Item existing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        final EditText etName = fieldInput(existing == null ? "" : existing.name, false, "名称，例如 GitHub");
        final EditText etNote = fieldInput(existing == null ? "" : existing.note, false, "用途，例如 登录网页版");
        final EditText etValue = fieldInput("", true, existing == null ? "密码或密钥" : "留空表示不修改");

        box.addView(fieldLabel("名称"));
        box.addView(etName);
        box.addView(fieldLabel("用途"));
        box.addView(etNote);
        box.addView(fieldLabel("内容（加密保存）"));
        box.addView(etValue);

        new AppDialog.Builder(this)
                .setTitle(existing == null ? "新增条目" : "编辑条目")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        String note = etNote.getText().toString().trim();
                        String value = etValue.getText().toString();
                        if (name.length() == 0) { Snack.show(SettingsActivity.this, "名称不能为空"); return; }
                        if (existing == null && value.length() == 0) {
                            Snack.show(SettingsActivity.this, "内容不能为空");
                            return;
                        }
                        String finalValue = value;
                        if (value.length() == 0 && existing != null) {
                            String old = com.dsh.android.kernel.Vault.value(SettingsActivity.this, existing.name);
                            finalValue = old == null ? "" : old;
                        }
                        com.dsh.android.kernel.Vault.put(SettingsActivity.this, name, note, finalValue);
                        if (existing != null && !existing.name.equals(name)) {
                            com.dsh.android.kernel.Vault.remove(SettingsActivity.this, existing.name);
                        }
                        fillBody();
                        Snack.show(SettingsActivity.this, "已保存");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDelete(final com.dsh.android.kernel.Vault.Item it) {
        new AppDialog.Builder(this)
                .setTitle("删除条目")
                .setMessage("确定删除「" + it.name + "」？")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.dsh.android.kernel.Vault.remove(SettingsActivity.this, it.name);
                        fillBody();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ 提示词预设

    private void pagePresets(LinearLayout body) {
        java.util.List<com.dsh.android.kernel.Presets.Item> items =
                com.dsh.android.kernel.Presets.all(this);

        body.addView(sectionLabel("提示词预设"));
        body.addView(hintRow("启用中的条目会拼进系统提示词，模型每轮都能看到。"
                + "适合写工作环境、项目约定、回答风格这类不用每次重复交代的事。"));

        LinearLayout c = card();
        c.addView(actionRow("新增预设", new View.OnClickListener() {
            public void onClick(View v) { editPreset(null); }
        }));
        body.addView(c);

        if (items.isEmpty()) {
            body.addView(hintRow("还没有预设。可以写一条比如「我在做一个 Android 项目，用纯 Java」。")); 
            return;
        }

        LinearLayout list = card();
        for (int i = 0; i < items.size(); i++) {
            final com.dsh.android.kernel.Presets.Item it = items.get(i);
            if (i > 0) list.addView(divider());

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(10), dp(12), dp(10));

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView title = new TextView(this);
            title.setText(it.title.length() == 0 ? "（未命名）" : it.title);
            title.setTextSize(15);
            title.setTextColor(it.enabled ? Theme.text() : Theme.caption());
            col.addView(title);

            TextView preview = new TextView(this);
            String text = it.content.replace('\n', ' ');
            preview.setText(text.length() > 48 ? text.substring(0, 48) + "…" : text);
            preview.setTextSize(12);
            preview.setTextColor(Theme.caption());
            preview.setPadding(0, dp(3), 0, 0);
            col.addView(preview);

            col.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { editPreset(it); }
            });
            col.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    confirmDeletePreset(it);
                    return true;
                }
            });
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Toggle sw = new Toggle(this);
            sw.setChecked(it.enabled);
            sw.setOnChangeListener(new Toggle.OnChange() {
                public void onChanged(boolean checked) {
                    com.dsh.android.kernel.Presets.setEnabled(SettingsActivity.this, it.id, checked);
                    fillBody();
                }
            });
            row.addView(sw);

            list.addView(row);
        }
        body.addView(list);
    }

    private void editPreset(final com.dsh.android.kernel.Presets.Item existing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        final EditText etTitle = fieldInput(existing == null ? "" : existing.title, false, "标题，例如 我的工作环境");
        final EditText etContent = fieldInput(existing == null ? "" : existing.content, false, "内容");
        etContent.setSingleLine(false);
        etContent.setMinLines(4);
        etContent.setGravity(Gravity.TOP | Gravity.START);

        box.addView(fieldLabel("标题"));
        box.addView(etTitle);
        box.addView(fieldLabel("内容"));
        box.addView(etContent);

        new AppDialog.Builder(this)
                .setTitle(existing == null ? "新增预设" : "编辑预设")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String title = etTitle.getText().toString().trim();
                        String content = etContent.getText().toString().trim();
                        if (content.length() == 0) {
                            Snack.show(SettingsActivity.this, "内容不能为空");
                            return;
                        }
                        com.dsh.android.kernel.Presets.put(SettingsActivity.this,
                                existing == null ? null : existing.id,
                                title, content, existing == null || existing.enabled);
                        fillBody();
                        Snack.show(SettingsActivity.this, "已保存");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDeletePreset(final com.dsh.android.kernel.Presets.Item it) {
        new AppDialog.Builder(this)
                .setTitle("删除预设")
                .setMessage("确定删除「" + it.title + "」？")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.dsh.android.kernel.Presets.remove(SettingsActivity.this, it.id);
                        fillBody();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ 终端

    private void pageTerminal(LinearLayout body) {
        body.addView(sectionLabel("终端"));
        body.addView(hintRow("在应用内执行系统命令，和 AI 用的 shell.run 是同一套执行器。"
                + "以本应用身份运行：没有 root 就做不了需要 root 的事，也读不到别的应用私有目录。"));

        LinearLayout c = card();
        c.addView(actionRow("打开终端", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(SettingsActivity.this, TerminalActivity.class));
                } catch (Exception e) {
                    Snack.show(SettingsActivity.this, "无法打开终端");
                }
            }
        }));
        body.addView(c);
    }

    // ------------------------------------------------------------ 浏览器

    private void pageBrowser(LinearLayout body) {
        body.addView(sectionLabel("内置浏览器"));
        body.addView(hintRow("AI 访问过的页面会在内置浏览器里渲染，你可以接着看、接着点。"
                + "浏览器与 AI 共用同一份 Cookie，登录状态一致。"));
        LinearLayout c = card();
        c.addView(actionRow("打开浏览器", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(SettingsActivity.this, BrowserActivity.class));
                } catch (Exception e) {
                    Snack.show(SettingsActivity.this, "无法打开浏览器");
                }
            }
        }));
        body.addView(c);
    }

    // ------------------------------------------------------------ 电脑

    private void pageComputer(LinearLayout body) {
        body.addView(sectionLabel("内置虚拟机"));
        body.addView(hintRow("把内置浏览器的渲染画面实时显示出来——AI 在看什么，这里就能看到什么。"
                + "画面来自浏览器自身的绘制结果，不需要录屏权限。"));
        LinearLayout c = card();
        c.addView(actionRow("打开电脑面板", new View.OnClickListener() {
            public void onClick(View v) { ComputerActivity.open(SettingsActivity.this); }
        }));
        body.addView(c);
    }

    // ------------------------------------------------------------ 开源许可

    private void pageLicense(LinearLayout body) {
        body.addView(sectionLabel("MIT License"));
        LinearLayout c = card();
        TextView t = new TextView(this);
        t.setText(LICENSE);
        t.setTextSize(11.5f);
        t.setTextColor(Theme.text2());
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setLineSpacing(dp(3), 1f);
        t.setTextIsSelectable(true);
        t.setPadding(dp(14), dp(14), dp(14), dp(14));
        c.addView(t);
        body.addView(c);

        body.addView(sectionLabel("第三方组件"));
        LinearLayout d = card();
        d.addView(hintRow("org.json —— JSON 解析，仅用于桌面单元测试"));
        d.addView(divider());
        d.addView(hintRow("Android SDK 与系统 WebView —— 由设备系统提供，随系统许可"));
        body.addView(d);

        body.addView(sectionLabel("参考与致谢"));
        LinearLayout r = card();
        r.addView(hintRow("以下项目只参考了设计与算法思路，本仓库不包含它们的源代码。"));
        r.addView(divider());
        TextView a1 = attribution(
                "DeepSeek Harness（MIT）",
                "Agent 循环的并发工具调度上限、请求失败重试、上下文溢出后的压缩重试，"
                        + "按其公开实现（packages/core/agent-loop）的思路用 Java 重写。");
        r.addView(a1);
        r.addView(divider());
        TextView a4 = attribution(
                "Lucide（ISC）",
                "界面图标的路径取自 Lucide，24×24 网格、2px 圆头描边，绘制时按比例缩放。");
        r.addView(a4);
        r.addView(divider());
        TextView a3 = attribution(
                "OpenMinis（GPL-3.0）",
                "内置浏览器的动作划分（navigate / click / type / find / get_text / cookies 等）"
                        + "参考其公开设计，用 Java 对 Android WebView 重新实现；"
                        + "本项目未复制其源代码。若需直接移植其代码，本项目须整体改为 GPL-3.0。");
        r.addView(a3);
        r.addView(divider());
        TextView a2 = attribution(
                "dsh-effort-switcher",
                "推理强度滑块的视觉参数（轨道与滑块尺寸、渐变配色、过渡时长）参考该项目；"
                        + "该项目未附许可证文件。");
        r.addView(a2);
        body.addView(r);
    }

    private TextView attribution(String title, String body) {
        TextView t = new TextView(this);
        t.setText(title + "\n" + body);
        t.setTextSize(12);
        t.setTextColor(Theme.text2());
        t.setLineSpacing(dp(3), 1f);
        t.setPadding(dp(14), dp(12), dp(14), dp(12));
        return t;
    }

    private static final String LICENSE =
            "MIT License\n\n"
            + "Copyright (c) 2026 DShAndroid\n\n"
            + "Permission is hereby granted, free of charge, to any person obtaining a copy\n"
            + "of this software and associated documentation files (the \"Software\"), to deal\n"
            + "in the Software without restriction, including without limitation the rights\n"
            + "to use, copy, modify, merge, publish, distribute, sublicense, and/or sell\n"
            + "copies of the Software, and to permit persons to whom the Software is\n"
            + "furnished to do so, subject to the following conditions:\n\n"
            + "The above copyright notice and this permission notice shall be included in all\n"
            + "copies or substantial portions of the Software.\n\n"
            + "THE SOFTWARE IS PROVIDED \"AS IS\", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR\n"
            + "IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,\n"
            + "FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE\n"
            + "AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER\n"
            + "LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,\n"
            + "OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE\n"
            + "SOFTWARE.\n";

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(10), dp(16), dp(10));
        bar.setBackgroundColor(Theme.bg());

        IconView back = new IconView(this, IconView.BACK, 20);
        back.setColor(Theme.text());
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { goBack(); }
        });
        bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        titleView = new TextView(this);
        titleView.setText(pageTitle());
        titleView.setTextSize(17);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setTextColor(Theme.text());
        bar.addView(titleView);
        return bar;
    }

    private String pageTitle() {
        if (page == 1) return Texts.t(this, "endpoint");
        if (page == 2) return Texts.t(this, "tools");
        if (page == 3) return Texts.t(this, "plugins");
        if (page == 4) return Texts.t(this, "appearance");
        if (page == 5) return Texts.t(this, "about");
        if (page == 6) return Texts.t(this, "license");
        if (page == 7) return Texts.t(this, "language");
        if (page == 8) return "记忆库";
        if (page == 9) return "提示词预设";
        if (page == 10) return "终端";
        if (page == 11) return "浏览器";
        if (page == 12) return "内置虚拟机";
        if (page == 18) return "运行日志";
        if (page == 19) return "QQ 连接日志";
        if (page == 20) return "添加 AI 服务商";
        if (page == 21) return "认证方式";
        if (page == 22) return editIdx >= 0 ? "编辑配置" : "配置 " + addProvShort;
        if (page == 23) return "字体大小";
        return Texts.t(this, "settings");
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(Theme.caption());
        t.setPadding(dp(4), dp(18), dp(4), dp(8));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(Theme.round(Theme.surface(), Theme.R_XL, this));
        return c;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(Theme.border());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.setMargins(dp(16), 0, dp(16), 0);
        v.setLayoutParams(lp);
        return v;
    }

    /**
     * 通用行：标题 + 右侧值。
     * prefKey 非空时把这一行的 value 注册进去，之后 refreshValue(prefKey) 只更新这一行。
     */
    private View row(String title, String prefKey, Fmt fmt,
                     View.OnClickListener click, boolean arrow) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(14), dp(16), dp(14));
        if (click != null) {
            r.setClickable(true);
            r.setBackground(pressable());
            r.setOnClickListener(click);
        }

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        r.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setTextSize(14);
        v.setTextColor(Theme.text3());
        v.setMaxLines(1);
        v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        r.addView(v);

        if (arrow) {
            TextView a = new TextView(this);
            a.setText("\u203A");
            a.setTextSize(16);
            a.setTextColor(Theme.caption());
            a.setPadding(dp(8), 0, 0, 0);
            r.addView(a);
        }

        if (fmt != null) {
            String s = fmt.get();
            v.setText(s == null ? "" : s);
            if (prefKey != null) bound.add(new BoundRow(prefKey, v, fmt));
        }
        return r;
    }

    /** 纯动作行（左对齐，类似列表按钮）。 */
    private View actionRow(String text, View.OnClickListener click) {
        return actionRow(text, Theme.link(), click);
    }

    /** 行文字用指定颜色；危险操作用 Theme.danger() 以示警告。 */
    private View actionRow(String text, int color, View.OnClickListener click) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setTextColor(color);
        t.setPadding(dp(16), dp(14), dp(16), dp(14));
        t.setBackground(pressable());
        t.setOnClickListener(click);
        return t;
    }

    private View switchRow(String title, String sub, boolean checked, final CompoundCallback cb) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(12), dp(16), dp(12));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        col.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12);
        s.setTextColor(Theme.caption());
        s.setPadding(0, dp(3), 0, 0);
        col.addView(s);
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Toggle sw = new Toggle(this);
        sw.setChecked(checked);
        sw.setOnChangeListener(new Toggle.OnChange() {
            public void onChanged(boolean isChecked) {
                cb.onChanged(isChecked);
            }
        });
        r.addView(sw);
        return r;
    }

    private interface CompoundCallback { void onChanged(boolean checked); }

    // ------------------------------------------------------------ 统一分段器

    /** 分段器取值读写。 */
    private interface ValueIO {
        String get();
        void set(String k);
    }

    /** 选择守卫：返回 false 表示本次不生效，UI 自动回滚。 */
    private interface SegmentGuard {
        boolean onPick(String key);
    }

    private interface HintFn { String get(); }

    /**
     * 设置页统一的「标题 + 说明 + 分段器」行。
     * 推理等级、文件作用域、主题都走这里，保证视觉与交互一致：
     * 点一下只重绘这一行，不做整页重建。
     */
    private View segmentRow(String title, final HintFn hintFn,
                            final ValueIO io, final String[] keys, final String[] labels,
                            final SegmentGuard guard) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        col.addView(t);

        final TextView hint = new TextView(this);
        hint.setTextSize(11);
        hint.setTextColor(Theme.text3());
        hint.setPadding(0, dp(4), 0, dp(10));
        hint.setText(hintFn == null ? "" : hintFn.get());
        col.addView(hint);

        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackground(Theme.round(Theme.surface2(), 12f, this));
        int p = dp(3);
        seg.setPadding(p, p, p, p);

        final List<TextView> chips = new ArrayList<TextView>();
        final HintFn hf = hintFn;
        for (int i = 0; i < keys.length; i++) {
            final TextView b = new TextView(this);
            b.setText(labels[i]);
            b.setTag(keys[i]);
            b.setGravity(Gravity.CENTER);
            b.setTextSize(13);
            b.setPadding(0, dp(9), 0, dp(9));
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    String k = (String) v.getTag();
                    String cur = io.get();
                    if (k.equals(cur)) return;
                    if (guard != null && !guard.onPick(k)) {
                        // 守卫拒绝：回滚到当前值，并刷新说明
                        applySegment(chips, keys, io.get());
                        if (hf != null) hint.setText(hf.get());
                        return;
                    }
                    io.set(k);
                    applySegment(chips, keys, k);
                    bump(v);
                    if (hf != null) hint.setText(hf.get());
                }
            });
            chips.add(b);
            seg.addView(b, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        applySegment(chips, keys, io.get());
        col.addView(seg);
        return col;
    }

    private void applySegment(List<TextView> chips, String[] keys, String cur) {
        for (int i = 0; i < chips.size(); i++) {
            TextView b = chips.get(i);
            boolean on = keys[i].equals(cur);
            b.setTextColor(on ? Theme.onPrimary() : Theme.text2());
            b.setBackground(on ? Theme.round(Theme.primary(), 9f, this) : null);
        }
    }

    /** 行按压反馈：按下时轻微加深，松开恢复。 */
    private android.graphics.drawable.StateListDrawable pressable() {
        android.graphics.drawable.StateListDrawable s =
                new android.graphics.drawable.StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed},
                Theme.round(Theme.hoverSolid(), Theme.R_XL, this));
        s.addState(new int[]{}, Theme.round(0x00000000, Theme.R_XL, this));
        return s;
    }

    /** 轻量"按下"反馈。 */
    private void bump(View v) {
        v.setScaleX(0.96f);
        v.setScaleY(0.96f);
        v.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
    }

    // ------------------------------------------------------------ 模型区（接口驱动）

    private void rebuildModelHost(boolean animate) {
        if (modelHost == null) return;
        modelHost.removeAllViews();

        String key = keyValue();
        List<String> models = cachedModels();

        if (key.length() == 0) {
            // 没有 Key：不给任何模型选项，只提示
            modelHost.addView(hintRow("填写 API Key 后自动读取该账号可用的模型"));
        } else if (fetching) {
            modelHost.addView(hintRow("正在读取模型列表\u2026"));
        } else if (!models.isEmpty()) {
            // 没选过模型（或旧值失效）就先落到第一个，保证主界面有值可用
            if (currentModel().length() == 0) {
                sp.edit().putString(C.KEY_MODEL, models.get(0)).apply();
            }
            modelHost.addView(modelDropRow(models));
        } else {
            modelHost.addView(hintRow(fetchError == null
                    ? "尚未读取到模型" : "读取失败：" + fetchError));
        }

        if (animate) {
            modelHost.setAlpha(0f);
            modelHost.setTranslationY(-dp(3));
            modelHost.animate().alpha(1f).translationY(0).setDuration(180).start();
        }
    }

    private View hintRow(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(Theme.text3());
        t.setPadding(dp(16), dp(12), dp(16), dp(14));
        return t;
    }

    /** 模型下拉入口：一行「模型 | 当前值 ⌄」。 */
    private View modelDropRow(final List<String> models) {
        final LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(13), dp(16), dp(13));

        TextView t = new TextView(this);
        t.setText("模型");
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        r.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView val = new TextView(this);
        val.setText(currentModel());
        val.setTextSize(14);
        val.setTextColor(Theme.text());
        val.setMaxLines(1);
        val.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        r.addView(val);

        final TextView caret = new TextView(this);
        caret.setText("\u2304");
        caret.setTextSize(14);
        caret.setTextColor(Theme.caption());
        caret.setPadding(dp(6), 0, 0, 0);
        r.addView(caret);

        r.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showModelDropdown(r, val, caret, models);
            }
        });
        return r;
    }

    /** 下拉浮层：从锚点展开，带 scale + alpha 动画。 */
    private void showModelDropdown(View anchor, final TextView val,
                                   final TextView caret, List<String> models) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Theme.roundOutlined(Theme.panel(), Theme.R_LG, Theme.border(), this));
        panel.setPadding(dp(6), dp(6), dp(6), dp(6));

        // 列表可能很长：外面套一层 ScrollView，超出 320dp 就能滚
        ScrollView scroller = new ScrollView(this);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.addView(panel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final PopupWindow pw = new PopupWindow(this);
        pw.setContentView(scroller);
        pw.setWidth(Math.max(anchor.getWidth(), dp(200)));
        pw.setHeight(Math.min(models.size() * dp(46) + dp(12), dp(320)));
        pw.setBackgroundDrawable(new ColorDrawable(0x00000000));
        pw.setOutsideTouchable(true);
        pw.setFocusable(true);
        if (Build.VERSION.SDK_INT >= 21) pw.setElevation(dp(8));

        final String cur = currentModel();
        for (int i = 0; i < models.size(); i++) {
            final String id = models.get(i);
            boolean on = id.equals(cur);

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(12), dp(12), dp(12), dp(12));
            if (on) item.setBackground(Theme.round(Theme.surface2(), Theme.R_MD, this));

            TextView name = new TextView(this);
            name.setText(id);
            name.setTextSize(13);
            name.setTextColor(on ? Theme.text() : Theme.text2());
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            item.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (on) {
                TextView mk = new TextView(this);
                mk.setText("\u2713");
                mk.setTextSize(13);
                mk.setTextColor(Theme.text());
                mk.setPadding(dp(8), 0, 0, 0);
                item.addView(mk);
            }

            item.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putString(C.KEY_MODEL, id).apply();
                    pw.dismiss();
                    val.setText(id);
                    val.setAlpha(0f);
                    val.animate().alpha(1f).setDuration(160).start();
                    caret.animate().rotation(0f).setDuration(120).start();
                }
            });
            panel.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));
        }

        caret.animate().rotation(180f).setDuration(160).start();
        scroller.setAlpha(0f);
        pw.showAsDropDown(anchor, 0, dp(2));
        scroller.animate().alpha(1f).setDuration(150).start();

        pw.setOnDismissListener(new PopupWindow.OnDismissListener() {
            public void onDismiss() {
                caret.animate().rotation(0f).setDuration(120).start();
            }
        });
    }

    /** 从配置接口读取模型列表（后台线程）。 */
    private void fetchModels(final boolean byUser) {
        final String key = keyValue();
        if (key.length() == 0) {
            if (byUser) toast("请先填写 API Key");
            rebuildModelHost(true);
            return;
        }
        if (fetching) return;

        fetching = true;
        fetchError = null;
        rebuildModelHost(true);

        final String base = sp.getString(C.KEY_BASE_URL, C.DEFAULT_BASE_URL);
        new Thread(new Runnable() {
            public void run() {
                List<String> got = null;
                String err = null;
                try {
                    got = LlmClient.fetchModels(base, key, SettingsActivity.this);
                } catch (Exception e) {
                    err = e.getMessage();
                    if (err == null || err.length() == 0) err = e.toString();
                }
                final List<String> fm = got;
                final String fe = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        fetching = false;
                        if (isFinishing()) return;
                        if (fm != null && fm.size() > 0) {
                            saveModels(fm);
                            String cur = currentModel();
                            if (!fm.contains(cur)) {
                                sp.edit().putString(C.KEY_MODEL, fm.get(0)).apply();
                            }
                            fetchError = null;
                            if (byUser) toast("读取到 " + fm.size() + " 个模型");
                        } else {
                            fetchError = fe == null ? "接口没有返回模型" : fe;
                            if (byUser) toast("读取失败");
                        }
                        rebuildModelHost(true);
                        refreshValue("__a11y", false);
                    }
                });
            }
        }).start();
    }

    private List<String> cachedModels() {
        List<String> list = new ArrayList<String>();
        String cached = sp.getString(K_MODELS_CACHE, "");
        if (cached == null || cached.length() == 0) return list;
        try {
            JSONArray arr = new JSONArray(cached);
            for (int i = 0; i < arr.length(); i++) {
                String id = arr.optString(i, "");
                if (id != null && id.length() > 0) list.add(id);
            }
        } catch (Exception ignored) {}
        return list;
    }

    private void saveModels(List<String> models) {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < models.size(); i++) arr.put(models.get(i));
        sp.edit().putString(K_MODELS_CACHE, arr.toString()).apply();
    }

    /** 当前模型名（无则空串，界面自己兜底）。 */
    private String currentModel() {
        String m = sp.getString(C.KEY_MODEL, "");
        return m == null ? "" : m;
    }

    private String keyValue() {
        try {
            String kk = new com.dsh.android.kernel.SessionStore(this).activeKey();
            if (kk != null && kk.length() > 0) return kk;
        } catch (Throwable ignored) {}
        String k = com.dsh.android.kernel.SecureStore.readKey(sp);
        return k == null ? "" : k.trim();
    }

    // ------------------------------------------------------------ 局部刷新

    /** 只重绘与某个配置项绑定的行，可带轻微上浮淡入。 */
    private void refreshValue(String key, boolean animate) {
        for (int i = 0; i < bound.size(); i++) {
            BoundRow r = bound.get(i);
            if (r.key == null || !r.key.equals(key)) continue;
            String s = r.fmt.get();
            r.view.setText(s == null ? "" : s);
            if (animate) {
                r.view.setAlpha(0f);
                r.view.setTranslationY(-dp(4));
                r.view.animate().alpha(1f).translationY(0).setDuration(180).start();
            }
        }
    }

    // ------------------------------------------------------------ 交互

    // ------------------------------------------------------------ 文件作用域

    /**
     * 作用域行：外壳固定，内部内容可原地重建。
     * 这样权限结果回来后只重绘这一块，不会整页闪。
     */
    private View scopeRow() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        scopeShell = shell;
        fillScope(shell);
        return shell;
    }

    private void fillScope(LinearLayout shell) {
        shell.addView(segmentRow("文件作用域",
                new HintFn() { public String get() { return scopeHintText(); } },
                new ValueIO() {
                    public String get() { return sp.getString(C.KEY_FS_SCOPE, C.SCOPE_WORKSPACE); }
                    public void set(String k) {
                        sp.edit().putString(C.KEY_FS_SCOPE, k).apply();
                    }
                },
                new String[]{C.SCOPE_WORKSPACE, C.SCOPE_DEVICE},
                new String[]{"工作区", "全局"},
                new SegmentGuard() {
                    public boolean onPick(String k) {
                        if (C.SCOPE_DEVICE.equals(k) && !hasStorage()) {
                            // 先拿权限，授权后再真正切换（见 onRequestPermissionsResult）
                            pendingDeviceScope = true;
                            requestStorage();
                            return false;
                        }
                        return true;
                    }
                }));
    }

    private void rebuildScopeRow() {
        if (scopeShell == null) return;
        scopeShell.removeAllViews();
        fillScope(scopeShell);
        scopeShell.setAlpha(0f);
        scopeShell.animate().alpha(1f).setDuration(160).start();
    }

    private String scopeHintText() {
        if (C.SCOPE_DEVICE.equals(sp.getString(C.KEY_FS_SCOPE, C.SCOPE_WORKSPACE))) {
            return hasStorage()
                    ? "可读写整个设备：/sdcard、/storage 及系统路径"
                    : "未获得存储权限，实际仍只能读写工作区";
        }
        return "仅限应用私有目录 workspace，越界路径会被直接拒绝";
    }

    private boolean hasStorage() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED
            && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_STORAGE) return;
        boolean ok = res != null && res.length > 0;
        if (res != null) {
            for (int i = 0; i < res.length; i++) {
                if (res[i] != android.content.pm.PackageManager.PERMISSION_GRANTED) ok = false;
            }
        }
        if (ok && pendingDeviceScope) {
            pendingDeviceScope = false;
            sp.edit().putString(C.KEY_FS_SCOPE, C.SCOPE_DEVICE).apply();
            toast("已切换到全局模式");
            rebuildScopeRow();
        } else {
            pendingDeviceScope = false;
            sp.edit().putString(C.KEY_FS_SCOPE, C.SCOPE_WORKSPACE).apply();
            if (!ok) toast("未获得存储权限，已保持工作区模式");
            rebuildScopeRow();
        }
    }

    /** 换主题需要重绘全部颜色：用淡出→重建→淡入遮盖，避免白闪。 */
    /**
     * 切换主题时用圆形扩散过渡：先截下当前画面，重建新主题后再把旧画面从左上角
     * 收成一个圆（半径由整屏收到 0），视觉上新主题就是从那个角呈半圆扩散开的。
     */
    /**
     * 切换主题：重建界面，并用一层遮罩做「从左上角收拢」的过渡。
     *
     * <p>遮罩优先用旧界面的截图，看起来是旧画面被收走；
     * 截屏失败（硬件加速视图上可能发生）时退回纯色遮罩——动画照旧，绝不因此不切换。
     */
    private void applyThemeReveal() {
        final View content = findViewById(android.R.id.content);
        int w = content == null ? 0 : content.getWidth();
        int h = content == null ? 0 : content.getHeight();

        final int oldBg = Theme.bg();
        android.graphics.Bitmap shot = null;
        if (w > 0 && h > 0) {
            try {
                shot = android.graphics.Bitmap.createBitmap(w, h,
                        android.graphics.Bitmap.Config.ARGB_8888);
                content.draw(new android.graphics.Canvas(shot));
            } catch (Throwable t) {
                shot = null;
            }
        }

        Theme.init(this);
        setContentView(build());

        final android.view.ViewGroup host = findViewById(android.R.id.content);
        if (host == null) return;

        final View overlay;
        if (shot != null) {
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setImageBitmap(shot);
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
            overlay = iv;
        } else {
            View v = new View(this);
            v.setBackgroundColor(oldBg);
            overlay = v;
        }
        host.addView(overlay, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        host.post(new Runnable() {
            public void run() {
                int w2 = host.getWidth();
                int h2 = host.getHeight();
                if (w2 <= 0 || h2 <= 0) {
                    try { host.removeView(overlay); } catch (Throwable ignored) {}
                    return;
                }
                float maxR = (float) Math.hypot(w2, h2);
                try {
                    android.animation.Animator a = android.view.ViewAnimationUtils
                            .createCircularReveal(overlay, 0, 0, maxR, 0f);
                    a.setDuration(420);
                    a.setInterpolator(new android.view.animation.DecelerateInterpolator());
                    a.addListener(new android.animation.AnimatorListenerAdapter() {
                        public void onAnimationEnd(android.animation.Animator anim) {
                            try { host.removeView(overlay); } catch (Throwable ignored) {}
                        }
                    });
                    a.start();
                } catch (Throwable t) {
                    // 动画本身不可用时也别留一块遮罩挡住界面
                    try { host.removeView(overlay); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void editText(final String label, final String key,
                          final String hint, final boolean numeric) {
        final EditText et = new EditText(this);
        et.setText(sp.getString(key, ""));
        et.setHint(hint);
        et.setTextColor(Theme.text());
        et.setHintTextColor(Theme.caption());
        et.setSingleLine(true);
        if (numeric) et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);

        new AppDialog.Builder(this)
                .setTitle(label)
                .setView(et)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        if (v.length() == 0) sp.edit().remove(key).apply();
                        else sp.edit().putString(key, v).apply();

                        boolean refetch = C.KEY_API_KEY.equals(key) || C.KEY_BASE_URL.equals(key);
                        if (refetch) {
                            // Key / 地址变了，旧模型列表作废
                            sp.edit().remove(K_MODELS_CACHE).apply();
                            fetchError = null;
                            refreshValue(key, true);
                            rebuildModelHost(true);
                            fetchModels(true);   // 填完立即读取，带结果提示
                        } else {
                            refreshValue(key, true);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void requestStorage() {
        if (Build.VERSION.SDK_INT < 23) return;
        if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        requestPermissions(new String[]{
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        }, REQ_STORAGE);
    }

    // ------------------------------------------------------------ 工具


    private static String maskKey(String k) {
        if (k == null || k.length() == 0) return "未设置";
        if (k.length() <= 8) return "\u2022\u2022\u2022\u2022";
        return k.substring(0, 4) + "\u2022\u2022\u2022\u2022" + k.substring(k.length() - 4);
    }

    public int dp(float v) { return Theme.dp(this, v); }

    // ------------------------------------------------------------ 检查更新

    /** 检查更新行的右侧文案：检查中 → 本次结果 → 上次检查时间。 */

    private void openUrl(String url) {
        if (url == null || url.length() == 0) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
        } catch (Exception e) {
            toast("没有可用的浏览器");
        }
    }

    /** 本次运行期间的检查结果文案。 */
    private String lastResult = null;

    public void toast(String s) { Snack.show(this, s); }

    /** 在后台线程尝试用 root 开启，回来刷新界面。 */
    private void tryRootEnable() {
        toast("正在尝试…");
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                String err;
                if (!com.dsh.android.a11y.A11yAdmin.hasRoot()) {
                    err = "设备没有 root，这条路走不通。请用系统设置或 ADB 打开。";
                } else {
                    err = com.dsh.android.a11y.A11yAdmin.enableWithRoot(app);
                }
                final String fe = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        refreshValue("__a11y", true);
                        refreshA11yHint();
                        toast(fe == null ? "已尝试开启，请回到应用看看状态" : fe);
                    }
                });
            }
        }, "a11y-root").start();
    }

    // ------------------------------------------------------------ 插件区

    /** 拿插件管理器：正常情况下主界面已装好，异常情况自己兜一个。 */
    public PluginManager pluginMgr() {
        if (pluginMgr == null) {
            pluginMgr = PluginHub.get();
            if (pluginMgr == null) {
                // 极端情况（直接从设置页冷启动等）：自己建一套，至少能看能改
                pluginMgr = new PluginManager(this, new EventBus(), new ToolRuntime(this));
                pluginMgr.reload();
            }
        }
        return pluginMgr;
    }

    public LinearLayout pluginHost() { return pluginHost; }

    public void rebuildPlugins(boolean animate) {
        if (pluginSection != null) pluginSection.rebuild(animate);
    }

    private void rescanPlugins() {
        PluginManager.Reload r = pluginMgr().rescan();
        rebuildPlugins(false);
        StringBuilder sb = new StringBuilder();
        sb.append("已加载 ").append(r.enabledCount).append(" 个插件 · ")
          .append(r.toolCount).append(" 个工具");
        if (r.newCount > 0) sb.append("（新发现 ").append(r.newCount).append(" 个）");
        if (!r.errors.isEmpty()) sb.append(" · ").append(r.errors.size()).append(" 个有问题");
        toast(sb.toString());
    }

    private void showPluginSample() {
        pluginSection.showSample();
    }
}
