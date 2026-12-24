package com.dsh.android.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.dsh.android.market.Installer;
import com.dsh.android.market.MarketClient;
import com.dsh.android.plugins.PluginHub;
import com.dsh.android.plugins.PluginManager;

import java.util.ArrayList;
import java.util.List;

/**
 * 插件市场：从 dshmarket.com 的索引里挑插件，一键装到本地插件目录。
 *
 * <p>只展示能真正跑的：界面类（ui / theme）插件依赖前端渲染体系，
 * 本版跑不了，默认直接隐藏，不拿「装了没反应」去骗人。
 */
public final class MarketActivity extends Activity {

    /** 缓存：进过一次就不再重复拉 3MB 索引（已算过 hay / installed）。 */
    private static List<MarketClient.Item> CACHE;
    /** 磁盘缓存文件名：精简后的索引，下次打开直接读它。 */
    private static final String CACHE_FILE = "market_index.json";

    /** 每页条数。一次性渲染几百条会卡主线程，所以分页。 */
    private static final int PAGE_SIZE = 20;
    private int page = 0;
    private String lastQuery = "";

    private final List<MarketClient.Item> all = new ArrayList<MarketClient.Item>();
    private final List<MarketClient.Item> shown = new ArrayList<MarketClient.Item>();

    private LinearLayout listBox;
    private TextView status;
    private EditText search;
    private boolean loading;
    private String loadError;
    private int hiddenCount;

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
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        android.app.ActionBar ab = getActionBar();
        if (ab != null) ab.hide();
        Theme.init(this);
        setContentView(build());
        if (CACHE != null) {
            adopt(CACHE);
        } else {
            loadFromDisk();
        }
    }

    /** 先读磁盘缓存（快），没有再联网拉索引。 */
    private void loadFromDisk() {
        status.setText("正在读取本地缓存…");
        new Thread(new Runnable() {
            public void run() {
                List<MarketClient.Item> list = null;
                try {
                    java.io.File f = new java.io.File(getFilesDir(), CACHE_FILE);
                    if (f.exists() && f.length() > 0) {
                        java.io.InputStream in = new java.io.FileInputStream(f);
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                        in.close();
                        list = MarketClient.fromCompact(new String(bo.toByteArray(), "UTF-8"));
                    }
                } catch (Throwable ignored) {}
                if (list != null && !list.isEmpty()) {
                    final List<MarketClient.Item> fl = list;
                    prepare(fl);
                    runOnUiThread(new Runnable() {
                        public void run() {
                            CACHE = fl;
                            adopt(fl);
                            status.setText("已读取本地缓存 · 点右上角「刷新」重新拉取索引");
                            status.setOnClickListener(new View.OnClickListener() {
                                public void onClick(View v) { load(); }
                            });
                        }
                    });
                } else {
                    runOnUiThread(new Runnable() {
                        public void run() { load(); }
                    });
                }
            }
        }, "market-disk").start();
    }

    /** 后台线程里把「是否已安装」和搜索串算好，主线程只负责建列表。 */
    private void prepare(List<MarketClient.Item> list) {
        Installer inst = installer();
        for (int i = 0; i < list.size(); i++) {
            MarketClient.Item it = list.get(i);
            it.installed = inst != null && inst.isInstalled(it.npm);
            it.hay = (it.npm + " " + it.title + " " + it.description() + " " + it.category)
                    .toLowerCase();
        }
    }

    // ------------------------------------------------------------ 界面

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.bg());
        root.addView(topBar());

        EditText box = new EditText(this);
        box.setHint("搜索插件名、作者或描述");
        box.setTextSize(14);
        box.setSingleLine(true);
        box.setTextColor(Theme.text());
        box.setHintTextColor(Theme.caption());
        box.setBackground(Theme.round(Theme.surface(), Theme.R_XL, this));
        box.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(dp(16), dp(6), dp(16), dp(6));
        box.setLayoutParams(blp);
        box.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                render(s.toString());
            }
        });
        search = box;
        root.addView(box);

        status = new TextView(this);
        status.setTextSize(12);
        status.setTextColor(Theme.caption());
        status.setPadding(dp(20), dp(4), dp(20), dp(6));
        status.setText("正在读取插件索引…");
        root.addView(status);

        ScrollView sv = new ScrollView(this);
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setPadding(dp(16), 0, dp(16), dp(40));
        sv.addView(listBox);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(10), dp(16), dp(10));
        bar.setBackgroundColor(Theme.bg());

        TextView back = new TextView(this);
        back.setText("\u2039");
        back.setTextSize(26);
        back.setTextColor(Theme.text());
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        TextView title = new TextView(this);
        title.setText("插件市场");
        title.setTextSize(17);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Theme.text());
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView refresh = new TextView(this);
        refresh.setText("刷新");
        refresh.setTextSize(13);
        refresh.setTextColor(Theme.link());
        refresh.setPadding(dp(10), dp(8), dp(6), dp(8));
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                page = 0;
                load();
            }
        });
        bar.addView(refresh);
        return bar;
    }

    // ------------------------------------------------------------ 数据

    private void load() {
        if (loading) return;
        loading = true;
        status.setText("正在读取插件索引（约 3MB）…");
        status.setOnClickListener(null);
        new Thread(new Runnable() {
            public void run() {
                List<MarketClient.Item> list = null;
                String err = null;
                try {
                    list = MarketClient.fetch();
                    prepare(list);
                } catch (Throwable t) {
                    err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                }
                if (list != null) {
                    // 存一份精简缓存到磁盘
                    try {
                        String compact = MarketClient.toCompact(list);
                        java.io.File f = new java.io.File(getFilesDir(), CACHE_FILE);
                        java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                        fo.write(compact.getBytes("UTF-8"));
                        fo.close();
                    } catch (Throwable ignored) {}
                }
                final List<MarketClient.Item> fl = list;
                final String fe = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        loading = false;
                        if (fl == null) {
                            loadError = fe;
                            status.setText("读取失败：" + fe + "（点这里重试）");
                            status.setOnClickListener(new View.OnClickListener() {
                                public void onClick(View v) { load(); }
                            });
                            return;
                        }
                        CACHE = fl;
                        adopt(fl);
                    }
                });
            }
        }, "market-load").start();
    }

    private void adopt(List<MarketClient.Item> list) {
        all.clear();
        hiddenCount = 0;
        for (int i = 0; i < list.size(); i++) {
            MarketClient.Item it = list.get(i);
            if ("ui".equals(it.category) || "theme".equals(it.category)) {
                hiddenCount++;
                continue;
            }
            all.add(it);
        }
        render("");
    }

    private void render(String q) {
        if (listBox == null) return;
        listBox.removeAllViews();
        shown.clear();

        String key = q == null ? "" : q.trim().toLowerCase();
        if (!key.equals(lastQuery)) {
            lastQuery = key;
            page = 0;      // 换了搜索词就回到第一页
        }
        for (int i = 0; i < all.size(); i++) {
            MarketClient.Item it = all.get(i);
            if (key.length() > 0) {
                String hay = it.hay != null ? it.hay
                        : (it.npm + " " + it.title + " " + it.description() + " " + it.category)
                            .toLowerCase();
                if (hay.indexOf(key) < 0) continue;
            }
            shown.add(it);
        }

        int pages = Math.max(1, (shown.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page >= pages) page = pages - 1;
        if (page < 0) page = 0;
        int from = page * PAGE_SIZE;
        int to = Math.min(shown.size(), from + PAGE_SIZE);

        status.setText("共 " + shown.size() + " 个可装插件"
                + (hiddenCount > 0 ? "（已隐藏 " + hiddenCount + " 个界面类）" : "")
                + " · 第 " + (page + 1) + "/" + pages + " 页");

        for (int i = from; i < to; i++) {
            listBox.addView(row(shown.get(i)));
        }

        // 分页条
        if (pages > 1) {
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(0, dp(8), 0, dp(16));

            TextView prev = new TextView(this);
            prev.setText("‹ 上一页");
            prev.setTextSize(13);
            prev.setTextColor(page > 0 ? Theme.link() : Theme.caption());
            prev.setPadding(dp(8), dp(8), dp(12), dp(8));
            if (page > 0) prev.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { page--; render(lastQuery); }
            });
            bar.addView(prev);

            TextView mid = new TextView(this);
            mid.setText((page + 1) + " / " + pages);
            mid.setTextSize(12);
            mid.setTextColor(Theme.caption());
            mid.setPadding(dp(8), 0, dp(8), 0);
            bar.addView(mid);

            TextView next = new TextView(this);
            next.setText("下一页 ›");
            next.setTextSize(13);
            next.setTextColor(page < pages - 1 ? Theme.link() : Theme.caption());
            next.setPadding(dp(12), dp(8), dp(8), dp(8));
            if (page < pages - 1) next.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { page++; render(lastQuery); }
            });
            bar.addView(next);

            listBox.addView(bar);
        }
        if (shown.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("没有匹配的插件");
            empty.setTextSize(13);
            empty.setTextColor(Theme.caption());
            empty.setPadding(dp(4), dp(20), dp(4), dp(20));
            listBox.addView(empty);
        }
    }

    private View row(final MarketClient.Item it) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Theme.round(Theme.surface(), Theme.R_XL, this));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(5), 0, dp(5));
        card.setLayoutParams(lp);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(this);
        name.setText(it.title);
        name.setTextSize(14);
        name.setTypeface(null, Typeface.BOLD);
        name.setTextColor(Theme.text());
        head.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView action = new TextView(this);
        action.setTextSize(13);
        action.setPadding(dp(12), dp(6), dp(12), dp(6));
        if (it.installed) {
            action.setText("已安装");
            action.setTextColor(Theme.caption());
        } else {
            action.setText("安装");
            action.setTextColor(Theme.link());
            action.setBackground(Theme.round(Theme.primarySoft(), Theme.R_XL, this));
        }
        head.addView(action);
        card.addView(head);

        TextView meta = new TextView(this);
        meta.setText(it.category + " · " + it.npm + (it.version.length() > 0 ? " · v" + it.version : ""));
        meta.setTextSize(11);
        meta.setTextColor(Theme.caption());
        meta.setPadding(0, dp(3), 0, 0);
        card.addView(meta);

        String d = it.description();
        if (d != null && d.length() > 0) {
            TextView desc = new TextView(this);
            desc.setText(d.length() > 160 ? d.substring(0, 160) + "…" : d);
            desc.setTextSize(12);
            desc.setTextColor(Theme.text2());
            desc.setPadding(0, dp(6), 0, 0);
            card.addView(desc);
        }

        if (!it.installed) {
            action.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    install(it, action);
                }
            });
        }
        return card;
    }

    // ------------------------------------------------------------ 安装

    private void install(final MarketClient.Item it, final TextView action) {
        action.setText("安装中…");
        action.setTextColor(Theme.caption());
        action.setOnClickListener(null);
        toast("开始安装 " + it.npm);

        new Thread(new Runnable() {
            public void run() {
                final Installer.Result r = installer().install(it.npm, it.version);
                // 装完立刻重扫，插件列表与模型工具都跟着更新
                final PluginManager pm = PluginHub.get();
                if (r.ok && pm != null) pm.rescan();
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (r.ok) {
                            it.installed = true;
                            action.setText("已安装");
                            action.setTextColor(Theme.caption());
                            action.setBackground(null);
                            toast("已安装 " + it.npm + "，可在设置 → 插件里查看");
                        } else {
                            action.setText("重试");
                            action.setTextColor(Theme.link());
                            action.setOnClickListener(new View.OnClickListener() {
                                public void onClick(View v) { install(it, action); }
                            });
                            AppDialog.Builder b = new AppDialog.Builder(MarketActivity.this);
                            b.setTitle("安装失败");
                            b.setMessage(r.error == null ? "未知错误" : r.error);
                            b.setPositiveButton("知道了", null);
                            b.show();
                        }
                    }
                });
            }
        }, "market-install").start();
    }

    // ------------------------------------------------------------ 小工具

    private Installer installer() {
        PluginManager pm = PluginHub.get();
        if (pm == null) return null;
        return new Installer(this, pm.store());
    }

    private int dp(float v) { return Theme.dp(this, v); }

    private void toast(String s) { Snack.show(this, s); }
}
