package com.dsh.android.llm;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Agent 循环：用户输入 → LLM（流式）→ 工具调用 → 结果回填 → 再 LLM，直到模型不再调用工具。
 * 对应 DSH 的 tool-calling orchestration。
 */
public final class AgentLoop {

    public interface Sink {
        void onDelta(String delta);                 // 流式文本增量
        void onToolCall(String name, String args);  // 开始调用工具
        void onToolResult(String name, String result); // 工具结果
        void onError(String msg);

        /** 思考过程增量（reasoning_content），模型不支持时不会触发。 */
        default void onReasoning(String delta) {}

        /** 上下文被压缩时回调，用于在界面上提示用户。 */
        default void onCompact(HistoryCompactor.Report r) {}

        /** 用户中途暂停：半截内容已保存，界面应给出「继续」入口。 */
        default void onPaused() {}

        /** 服务端联网工具（搜网页 / 读网页）的开始与结束，用于界面上的胶囊。 */
        default void onServerTool(boolean started, JSONObject call) {}
    }

    /** 触发压缩的阈值（估算 token）。留足余量给系统提示词和本轮输出。 */
    private static final int CTX_SOFT = 24000;
    /** 压缩目标：宁可多删一点，避免连续几轮都触发压缩。 */
    private static final int CTX_TARGET = 14000;
    /** 请求被服务端以「超出上下文」拒绝后的紧急目标。 */
    private static final int CTX_EMERGENCY = 6000;

    private final LlmClient client;
    private final com.dsh.android.tools.ToolRuntime tools;
    private String systemPrompt;
    private volatile boolean cancelled = false;
    /** 这次中断是「暂停」而不是「停止」：保留半截内容，允许接着写。 */
    private volatile boolean paused = false;

    public AgentLoop(LlmClient client, com.dsh.android.tools.ToolRuntime tools, String systemPrompt) {
        this.client = client;
        this.tools = tools;
        this.systemPrompt = systemPrompt;
    }

    /** 只读工具并发执行用。数量不大，固定 4 个线程足够。 */
    private static final java.util.concurrent.ExecutorService POOL =
            java.util.concurrent.Executors.newFixedThreadPool(4);

    /**
     * 这个工具是否只读：只读才能并行，涉及写入/删除/等待用户的必须串行。
     * 判据是工具名前缀，插件工具默认按不安全处理。
     */
    private static boolean isReadOnlyTool(String name) {
        if (name == null) return false;
        String n = name.replace("__", ".");
        if (n.equals("ui.ask")) return false;
        if (n.startsWith("fs.write") || n.startsWith("fs.delete") || n.startsWith("fs.mkdir")) return false;
        if (n.startsWith("a11y.click") || n.startsWith("a11y.tap") || n.startsWith("a11y.swipe")
                || n.startsWith("a11y.longpress") || n.startsWith("a11y.longclick")
                || n.startsWith("a11y.doubleclick") || n.startsWith("a11y.settext")
                || n.startsWith("a11y.cleartext") || n.startsWith("a11y.scroll")
                || n.startsWith("a11y.enter") || n.startsWith("a11y.back")
                || n.startsWith("a11y.home") || n.startsWith("a11y.recents")) return false;
        if (n.startsWith("app.open") || n.startsWith("notify")) return false;
        if (n.startsWith("fs.") || n.startsWith("web.") || n.startsWith("a11y.dump")
                || n.startsWith("a11y.findtext")) return true;
        return false;
    }

    /** 请求中断当前回合（彻底停止，不提供继续）。 */
    public void cancel() {
        paused = false;
        cancelled = true;
        client.abort();
    }

    /** 暂停当前回合：保留已收到的半截内容，之后可以接着写。 */
    public void pause() {
        paused = true;
        cancelled = true;
        client.abort();
    }

    public boolean isPaused() { return paused; }

    public boolean isCancelled() { return cancelled; }

    /** 更新系统提示词（作用域/无障碍状态变化时调用）。 */
    public void setSystemPrompt(String prompt) { this.systemPrompt = prompt; }

    /**
     * 运行一轮 agent 循环（流式）。
     * history 是完整对话历史（不含本轮 user），会被原地追加。
     */
    public void run(JSONArray history, String userMessage, Sink sink) {
        run(history, userMessage, sink, false);
    }

    /**
     * @param hidden 这条 user 消息只是给模型的提示（比如「接着写」），不在界面上显示
     */
    public void run(JSONArray history, String userMessage, Sink sink, boolean hidden) {
        run(history, userMessage, sink, hidden, false);
    }

    /**
     * @param skipUser true 表示不追加 user 消息，直接在现有历史末尾继续生成。
     *                 重新生成某条回答时用这个：提问已经在历史里了，
     *                 再追加一次会变成「同一个问题问两遍」。
     */
    public void run(JSONArray history, String userMessage, Sink sink, boolean hidden, boolean skipUser) {
        run(history, userMessage, sink, hidden, skipUser, null);
    }

    /**
     * @param images 本次用户消息附带的图片（base64 或 data URL）；null 表示纯文本
     */
    public void run(JSONArray history, String userMessage, Sink sink,
                    boolean hidden, boolean skipUser, JSONArray images) {
        try {
            cancelled = false;
            paused = false;
            ensureSystem(history);
            if (!skipUser) {
                JSONObject u = new JSONObject();
                u.put("role", "user");
                u.put("content", userMessage);
                if (hidden) u.put("hidden", true);
                if (images != null && images.length() > 0) u.put("images", images);
                history.put(u);
            }

            JSONArray toolSchemas = tools.schemas();

            // 同一工具 + 同一参数、且返回一模一样，说明原地打转。
            // 命中时在工具结果末尾点明，比让模型自己发现要有效得多。
            java.util.Map<String, String> seenCalls = new java.util.HashMap<String, String>();
            // 不是轮数上限，是「原地打转」保险：同一调用连续这么多次返回完全一样的结果，
            // 说明模型卡住了，再转下去只是烧 token。
            int stallCount = 0;
            String lastKey = null;

            // 不设轮数上限：复杂的多步任务（读屏→定位→点击→复查）本来就没法预估步数。
            // 防止原地打转靠下面的「相同调用 + 相同结果」检测，以及用户随时可点停止。
            emit("turn/start", null);
            while (true) {
                // 暂停发生在两步之间：没有半截内容可存，但界面照样要拿到「继续」入口
                if (cancelled) { stopWithPartial(history, null, null, sink); return; }
                final boolean[] gotToolCall = {false};
                final StringBuilder textBuf = new StringBuilder();
                final StringBuilder reasonBuf = new StringBuilder();

                // 每步请求前压一次：工具结果是最容易把上下文撑爆的地方，
                // 一步步累积下来，到这一步才发现发不出去就晚了
                compact(history, CTX_SOFT, CTX_TARGET, sink);

                LlmClient.Result r;
                try {
                    r = requestWithRetry(history, toolSchemas, sink,
                        new LlmClient.StreamSink() {
                            public void onDelta(String delta) {
                                textBuf.append(delta);
                                sink.onDelta(delta);
                            }
                            public void onReasoning(String delta) {
                                // 思考过程是逐块流出来的，必须转发给界面，否则只存不显。
                                // 这里同时攒一份，暂停时半截的思考过程才存得下来
                                reasonBuf.append(delta);
                                sink.onReasoning(delta);
                            }
                            public void onToolCallStart(int index, String id, String name) {
                                gotToolCall[0] = true;
                            }
                            public void onToolCallDelta(int index, String argsDelta) {
                                // 参数增量：不打断文本流，累积在 r.toolCalls 中
                            }
                            public void onServerToolEvent(boolean started, JSONObject call) {
                                sink.onServerTool(started, call);
                            }
                        });
                } catch (LlmClient.Cancelled c) {
                    // 暂停/停止发生在流的中途：已经流出来的内容不能丢
                    stopWithPartial(history, textBuf.toString(), reasonBuf.toString(), sink);
                    return;
                }

                if (r.hasToolCalls()) {
                    appendAssistantToolCalls(history, r);

                    // 同一步里模型可能一次要调多个工具。只读的那几个可以并发跑，
                    // 但结果必须按模型给出的顺序回写，否则 tool_call_id 会对不上。
                    final int count = r.toolCalls.size();
                    final String[] results = new String[count];
                    if (count > 1) {
                        java.util.List<java.util.concurrent.Future<?>> futures =
                                new java.util.ArrayList<java.util.concurrent.Future<?>>();
                        for (int i = 0; i < count; i++) {
                            final int idx = i;
                            final LlmClient.ToolCall c = r.toolCalls.get(i);
                            if (!isReadOnlyTool(c.name)) continue;
                            futures.add(POOL.submit(new Runnable() {
                                public void run() {
                                    results[idx] = tools.call(c.name, c.args);
                                }
                            }));
                        }
                        for (int i = 0; i < futures.size(); i++) {
                            try {
                                futures.get(i).get();
                            } catch (Exception ignored) {}
                        }
                    }

                    for (int i = 0; i < count; i++) {
                        LlmClient.ToolCall tc = r.toolCalls.get(i);
                        sink.onToolCall(tc.name, tc.args);
                        emitArgs("tool/call", tc.name, tc.args);
                        String result = results[i];
                        if (result == null) result = tools.call(tc.name, tc.args);
                        sink.onToolResult(tc.name, result);
                        emitResult("tool/result", tc.name, result);

                        String key = tc.name + "\u0000" + tc.args;
                        String prev = seenCalls.put(key, result);
                        if (prev != null && prev.equals(result)) {
                            stallCount = key.equals(lastKey) ? stallCount + 1 : 1;
                            lastKey = key;
                            result = result + "\n\n（这与上一次完全相同的调用结果一致，说明没有进展。"
                                    + "请换参数、换工具，或者直接结束本轮。）";
                        } else {
                            stallCount = 0;
                            lastKey = null;
                        }

                        JSONObject tr = new JSONObject();
                        tr.put("role", "tool");
                        tr.put("tool_call_id", tc.id);
                        tr.put("content", result);
                        history.put(tr);
                    }
                    if (stallCount >= 6) {
                        String em = "同一个工具连续 " + stallCount + " 次返回完全相同的结果，"
                                + "判断为卡住了，已停下。可以换个说法让我重试。";
                        appendNotice(history, em);
                        sink.onError(em);
                        return;
                    }
                    continue;
                }

                if (cancelled) {
                    String partial = textBuf.length() > 0 ? textBuf.toString()
                            : (r.content == null ? "" : r.content);
                    String reason = reasonBuf.length() > 0 ? reasonBuf.toString()
                            : (r.reasoning == null ? "" : r.reasoning);
                    stopWithPartial(history, partial, reason, sink);
                    return;
                }

                if (r.content != null && r.content.length() > 0) {
                    emitContent("message", r.content);
                    JSONObject a = new JSONObject();
                    a.put("role", "assistant");
                    a.put("content", r.content);
                    if (r.reasoning != null && r.reasoning.length() > 0) {
                        a.put("reasoning", r.reasoning);
                    }
                    if (r.serverToolCalls != null) a.put("server_tool_calls", r.serverToolCalls);
                    if (r.annotations != null) a.put("annotations", r.annotations);
                    history.put(a);
                } else if (r.reasoning != null && r.reasoning.length() > 0) {
                    // 只有思考、没有正文：也存下来，重绘后还能看到思考过程
                    JSONObject a = new JSONObject();
                    a.put("role", "assistant");
                    a.put("content", "");
                    a.put("reasoning", r.reasoning);
                    history.put(a);
                } else {
                    appendNotice(history, "模型没有返回任何内容（可能是余额/额度用尽、被内容拦截，或接口异常）");
                }
                return;
            }
        } catch (Exception e) {
            String em = "错误: " + e.getMessage();
            appendNotice(history, em);
            sink.onError(em);
        }
    }

    /** 把界面上的提示（报错 / 空回复）写进历史：role=notice 不会发给模型，重开 app 也看得到。 */
    private static void appendNotice(JSONArray history, String text) {
        try {
            JSONObject n = new JSONObject();
            n.put("role", "notice");
            n.put("content", text == null ? "" : text);
            history.put(n);
        } catch (Exception ignored) {}
    }

    /** 交给 LlmClient 的中断探针：读流的每一行前都会问一次。 */
    private LlmClient.Stopper stopProbe() {
        return new LlmClient.Stopper() {
            public boolean stopped() { return cancelled; }
        };
    }

    /**
     * 中途停下：把已经收到的半截内容写进历史。
     *
     * <p>暂停时打上 interrupted 标记，界面据此显示「继续」；停止则不标记——
     * 停止意味着这段回答作废，不该再让人接着写。
     */
    private void stopWithPartial(JSONArray history, String content, String reasoning, Sink sink) {
        boolean hasText = (content != null && content.length() > 0)
                || (reasoning != null && reasoning.length() > 0);
        if (!hasText && paused && history.length() > 0) {
            // 没有正文也没有思考（比如刚调完工具就被暂停）：给最近的 assistant 打上 interrupted，
            // 界面重绘 / 重启后才会显示「继续思考」胶囊
            boolean marked = false;
            for (int i = history.length() - 1; i >= 0; i--) {
                JSONObject m = history.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "");
                if ("user".equals(role)) break;
                if ("assistant".equals(role)) {
                    try { m.put("interrupted", true); } catch (Exception ignored) {}
                    marked = true;
                    break;
                }
            }
            if (!marked) {
                // 一个字都还没收到就暂停了：补一条空的 interrupted 占位，界面据此显示「继续思考」
                try {
                    JSONObject a = new JSONObject();
                    a.put("role", "assistant");
                    a.put("content", "");
                    a.put("interrupted", true);
                    history.put(a);
                } catch (Exception ignored) {}
            }
        }
        if (hasText) {
            try {
                JSONObject a = new JSONObject();
                a.put("role", "assistant");
                a.put("content", content == null ? "" : content);
                if (reasoning != null && reasoning.length() > 0) a.put("reasoning", reasoning);
                if (paused) a.put("interrupted", true);
                history.put(a);
            } catch (Exception ignored) {}
        }
        if (paused) sink.onPaused();
        else sink.onError("已停止");
    }

    // ------------------------------------------------------------ 插件事件

    /** 把 agent 循环的时机暴露给 JS 插件（ctx.on 订阅）。 */
    private static void emit(String event, JSONObject payload) {
        try {
            com.dsh.android.plugins.js.JsHost.emitAsync(event, payload);
        } catch (Throwable ignored) {}
    }

    private static void emitArgs(String event, String name, String args) {
        try {
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("args", args == null ? "{}" : args);
            emit(event, o);
        } catch (Throwable ignored) {}
    }

    private static void emitResult(String event, String name, String result) {
        try {
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("result", result == null ? "" : result);
            emit(event, o);
        } catch (Throwable ignored) {}
    }

    private static void emitContent(String event, String content) {
        try {
            JSONObject o = new JSONObject();
            o.put("content", content);
            emit(event, o);
        } catch (Throwable ignored) {}
    }

    /** 往历史里插一条给模型的提示（不进界面）。 */
    private void note(JSONArray history, String text) {
        try {
            JSONObject o = new JSONObject();
            o.put("role", "system");
            o.put("content", text);
            history.put(o);
        } catch (Exception ignored) {}
    }

    /** 是否允许主动压缩（关掉后仍会在「上下文过长」被拒时应急压缩一次）。 */
    private volatile boolean autoCompact = true;

    public void setAutoCompact(boolean on) { autoCompact = on; }

    /** 超预算就压缩，并把结果告诉界面。 */
    /** 压缩日志落在应用私有目录；目录为空时不写（无界面运行也要能记）。 */
    private java.io.File logDir;

    public void setLogDir(java.io.File dir) {
        this.logDir = dir;
    }

    private void logCompaction(String reason, HistoryCompactor.Report rep) {
        if (logDir == null || rep == null) return;
        try {
            new com.dsh.android.kernel.CompactionLog(logDir)
                    .write(reason, rep.tokensBefore, rep.tokensAfter,
                            rep.foldedTurns, rep.slimmedMessages, rep.overflow);
        } catch (Throwable ignored) {}
    }

    private void compact(JSONArray history, int soft, int target, Sink sink) {
        if (!autoCompact) return;
        try {
            HistoryCompactor.Report rep = HistoryCompactor.fit(history, soft, target);
            if (rep.changed) {
                logCompaction("soft-threshold", rep);
                sink.onCompact(rep);
            }
        } catch (Throwable ignored) {
            // 压缩本身失败不能影响这次请求，宁可原样发出去
        }
    }

    /** 请求被拒且原因是上下文过长时，激进压缩后重试一次。 */
    private LlmClient.Result requestWithRetry(JSONArray history, JSONArray toolSchemas,
                                              Sink sink, LlmClient.StreamSink streamSink)
            throws Exception {
        int attempt = 0;
        while (true) {
            try {
                return client.chatStream(history, toolSchemas, streamSink, stopProbe());
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();

                // 上下文超长：压到极限再试一次，与 DSH 的 request-error 处理同思路
                if (isContextOverflow(msg)) {
                    HistoryCompactor.Report rep = HistoryCompactor.fit(history, 1, CTX_EMERGENCY);
                    if (!rep.changed) throw e;
                    logCompaction("context-overflow", rep);
                    sink.onCompact(rep);
                    return client.chatStream(history, toolSchemas, streamSink, stopProbe());
                }

                // 网络/限流类错误：指数退避重试，最多三次
                if (isRetryable(msg) && attempt < 2) {
                    long wait = 800L << attempt;    // 800ms → 1600ms
                    attempt++;
                    try {
                        Thread.sleep(wait);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                    continue;
                }
                throw e;
            }
        }
    }

    /** 网络抖动、限流、服务端 5xx 这类可以退了再试。 */
    private static boolean isRetryable(String msg) {
        String m = msg == null ? "" : msg.toLowerCase();
        if (m.contains("timeout") || m.contains("timed out")) return true;
        if (m.contains("connection") || m.contains("reset by peer")) return true;
        if (m.contains("429") || m.contains("too many requests") || m.contains("rate limit")) return true;
        if (m.contains("502") || m.contains("503") || m.contains("504")) return true;
        if (m.contains("temporarily") || m.contains("overloaded")) return true;
        return false;
    }

    /**
     * 判断错误是不是「上下文超长」。
     *
     * <p>各家服务端措辞不一：DeepSeek 的 `context length exceeded`、
     * OpenAI 的 `maximum context length`、还有 `too many tokens`、
     * `prompt is too long` 等，都归到这一类。
     */
    private static boolean isContextOverflow(String msg) {
        String m = msg.toLowerCase();
        if (m.contains("context") && (m.contains("length") || m.contains("exceed")
                || m.contains("too long") || m.contains("maximum"))) return true;
        if (m.contains("too many tokens") || m.contains("token limit")) return true;
        if (m.contains("prompt is too long") || m.contains("request too large")) return true;
        if (m.contains("maximum context") || m.contains("context_length_exceeded")) return true;
        return false;
    }

    private void ensureSystem(JSONArray history) throws Exception {
        if (history.length() > 0) {
            JSONObject first = history.optJSONObject(0);
            if (first != null && "system".equals(first.optString("role"))) {
                // 作用域/无障碍开关变化时刷新提示词
                first.put("content", systemPrompt);
                return;
            }
        }
        JSONObject s = new JSONObject();
        s.put("role", "system");
        s.put("content", systemPrompt);
        JSONArray shifted = new JSONArray();
        shifted.put(s);
        for (int i = 0; i < history.length(); i++) shifted.put(history.opt(i));
        while (history.length() > 0) history.remove(0);
        for (int i = 0; i < shifted.length(); i++) history.put(shifted.opt(i));
    }

    private void appendAssistantToolCalls(JSONArray history, LlmClient.Result r) throws Exception {
        JSONObject a = new JSONObject();
        a.put("role", "assistant");
        a.put("content", r.content == null ? "" : r.content);
        JSONArray tcArr = new JSONArray();
        for (LlmClient.ToolCall tc : r.toolCalls) {
            JSONObject t = new JSONObject();
            t.put("id", tc.id);
            t.put("type", "function");
            JSONObject fn = new JSONObject();
            fn.put("name", tc.name);
            fn.put("arguments", tc.args);
            t.put("function", fn);
            tcArr.put(t);
        }
        a.put("tool_calls", tcArr);
        history.put(a);
    }
}
