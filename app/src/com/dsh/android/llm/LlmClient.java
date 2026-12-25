package com.dsh.android.llm;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.ArrayList;

/**
 * DeepSeek / OpenAI 兼容聊天客户端。
 * 支持 tool-calling 与 SSE 流式输出。
 */
public final class LlmClient {

    public static final class ToolCall {
        public String id;
        public String name;
        public String args;
        public ToolCall(String id, String name, String args) {
            this.id = id; this.name = name; this.args = args;
        }
    }

    public static final class Result {
        public String content = "";
        /** 思考过程全文；模型不支持该字段时为空串。 */
        public String reasoning = "";
        /** 服务端联网工具（deepseek_web_search / deepseek_read_url）的调用记录，多轮对话要原样回传。 */
        public JSONArray serverToolCalls = null;
        /** 服务端搜索的引用标注（url_citation）。 */
        public JSONArray annotations = null;
        public List<ToolCall> toolCalls = new ArrayList<ToolCall>();
        public boolean hasToolCalls() { return !toolCalls.isEmpty(); }
    }

    /** 流式回调：增量文本或工具调用。 */
    public interface StreamSink {
        void onDelta(String delta);                    // 文本增量
        /** 思考过程增量（DeepSeek reasoner 的 reasoning_content）。 */
        void onReasoning(String delta);
        void onToolCallStart(int index, String id, String name); // 工具调用开始
        void onToolCallDelta(int index, String argsDelta);       // 工具参数增量
        /** 服务端联网工具（deepseek_web_search / deepseek_read_url）进度：started=true 开始，false 结束。 */
        default void onServerToolEvent(boolean started, JSONObject call) {}
    }

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int maxTokens;
    /** 推理强度档位（六档之一），决定发给接口的 reasoning_effort。 */
    private String reasoningLevel = com.dsh.android.kernel.C.LEVEL_MEDIUM;

    /** 记录用量需要 Context；为空时统计跳过，不影响对话。 */
    private android.content.Context ctx;

    public LlmClient(android.content.Context ctx, String baseUrl, String apiKey,
                     String model, int maxTokens) {
        this.ctx = ctx;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.maxTokens = maxTokens;
    }

    public String getModel() { return model; }

    /** 设置推理强度档位（六档之一）。 */
    /** 当前应带的 User-Agent（自定义或默认）。 */
    private String ua() {
        return ctx == null ? ("DShAndroid/" + com.dsh.android.kernel.C.VERSION)
                : com.dsh.android.kernel.UserAgent.get(ctx);
    }

    public void setReasoningLevel(String level) {
        this.reasoningLevel = com.dsh.android.kernel.C.normalizeLevel(level);
    }

    /**
     * 验证 API Key 并拉取可用模型列表。
     * 直接打 GET {base}/models —— DeepSeek / OpenAI 兼容服务都支持。
     * 失败时抛异常，message 里带可读原因。
     */
    public static List<String> fetchModels(String baseUrl, String apiKey) throws Exception {
        return fetchModels(baseUrl, apiKey, null);
    }

    public static List<String> fetchModels(String baseUrl, String apiKey,
                                           android.content.Context ctx) throws Exception {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(base + "/models").openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", ctx == null
                    ? ("DShAndroid/" + com.dsh.android.kernel.C.VERSION)
                    : com.dsh.android.kernel.UserAgent.get(ctx));
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);

            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String resp = readAllStatic(is);
            if (ctx != null) {
                com.dsh.android.kernel.AppLog.i(ctx, "模型列表", base + "/models → HTTP " + code
                        + (code >= 400 ? " " + (resp.length() > 300 ? resp.substring(0, 300) : resp) : ""));
            }
            if (code == 401 || code == 403) {
                throw new Exception("API Key 无效或已过期（HTTP " + code + "）");
            }
            if (code >= 400) {
                String msg = resp;
                try {
                    JSONObject e = new JSONObject(resp);
                    JSONObject er = e.optJSONObject("error");
                    if (er != null) msg = er.optString("message", resp);
                } catch (Exception ignored) {}
                throw new Exception("HTTP " + code + ": " + msg);
            }

            List<String> ids = new ArrayList<String>();
            JSONObject o = new JSONObject(resp);
            JSONArray data = o.optJSONArray("data");
            if (data != null) {
                for (int i = 0; i < data.length(); i++) {
                    JSONObject m = data.optJSONObject(i);
                    if (m == null) continue;
                    String id = m.optString("id", "");
                    if (id.length() > 0) ids.add(id);
                }
            }
            // 兼容少数返回 {"models":[...]} 的服务
            if (ids.isEmpty()) {
                JSONArray alt = o.optJSONArray("models");
                if (alt != null) {
                    for (int i = 0; i < alt.length(); i++) {
                        String id = alt.optString(i, "");
                        if (id.length() > 0) ids.add(id);
                    }
                }
            }
            if (ids.isEmpty()) throw new Exception("验证通过，但接口未返回任何模型");
            return ids;
        } catch (java.net.SocketTimeoutException e) {
            throw new Exception("连接超时，请检查网络或 Base URL");
        } catch (java.net.UnknownHostException e) {
            throw new Exception("域名无法解析，请检查 Base URL");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAllStatic(InputStream is) throws Exception {
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line).append('\n');
        br.close();
        return sb.toString();
    }

    /** 非流式 chat（用于需要精确 tool_calls 的场景，保留兼容）。 */
    public Result chat(JSONArray messages, JSONArray tools) throws Exception {
        if ("responses".equals(apiFormat)) {
            JSONObject body = buildResponsesBody(messages, tools, false);
            String json = post("/responses", body.toString());
            return parseNonStreamResponses(json);
        }
        JSONObject body = buildBody(messages, tools, false);
        String json = post("/chat/completions", body.toString());
        return parseNonStream(json);
    }

    /** 非流式 /responses 的解析（output 数组）。 */
    private Result parseNonStreamResponses(String json) throws Exception {
        JSONObject resp = new JSONObject(json);
        Result r = new Result();
        JSONArray out = resp.optJSONArray("output");
        if (out != null) {
            for (int i = 0; i < out.length(); i++) {
                JSONObject item = out.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("type", "");
                if ("message".equals(type)) {
                    JSONArray content = item.optJSONArray("content");
                    if (content != null) {
                        for (int k = 0; k < content.length(); k++) {
                            JSONObject part = content.optJSONObject(k);
                            if (part == null) continue;
                            String t = part.optString("text", "");
                            if (t.length() > 0) r.content += t;
                        }
                    }
                } else if ("function_call".equals(type)) {
                    r.toolCalls.add(new ToolCall(item.optString("call_id", item.optString("id", "")),
                            item.optString("name", ""), item.optString("arguments", "{}")));
                } else if ("reasoning".equals(type)) {
                    JSONArray summary = item.optJSONArray("summary");
                    if (summary != null) {
                        for (int k = 0; k < summary.length(); k++) {
                            JSONObject s = summary.optJSONObject(k);
                            if (s != null) r.reasoning += s.optString("text", "");
                        }
                    }
                }
            }
        }
        if (ctx != null) {
            JSONObject usage = resp.optJSONObject("usage");
            if (usage != null) {
                com.dsh.android.kernel.UsageStats.addUsage(ctx,
                        usage.optLong("input_tokens", 0), usage.optLong("output_tokens", 0));
            }
        }
        return r;
    }

    /** 中断探针：返回 true 时尽快结束本次请求。 */
    public interface Stopper { boolean stopped(); }

    /** 主动中断：调用方据此保留已经收到的半截内容。 */
    public static final class Cancelled extends Exception {
        public Cancelled() { super("interrupted"); }
    }

    /** 当前正在读的流。abort() 直接断开，阻塞中的 readLine 会立刻返回。 */
    private volatile HttpURLConnection active;
    /** 当前响应流：有的机型上 disconnect() 叫不醒阻塞的 readLine，关掉流更可靠。 */
    private volatile java.io.InputStream activeIn;

    /** 断开当前请求（用户在思考过程中暂停或停止）。 */
    public void abort() {
        java.io.InputStream in = activeIn;
        if (in != null) {
            try { in.close(); } catch (Throwable ignored) {}
        }
        HttpURLConnection c = active;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    public Result chatStream(JSONArray messages, JSONArray tools, StreamSink sink) throws Exception {
        return chatStream(messages, tools, sink, null);
    }

    /**
     * 流式 chat：边收边回调，并累积 tool_calls。
     *
     * <p>以前是先把整个响应读完再解析，界面上看到的「流式」其实是最后一次性涌出来的；
     * 而且用户点了暂停也得等服务端把这个响应发完。现在改成逐行读流，
     * 每行前检查 stopper，配合 abort() 断开连接，暂停能立刻生效。
     */
    public Result chatStream(JSONArray messages, JSONArray tools, StreamSink sink, Stopper stopper)
            throws Exception {
        if ("responses".equals(apiFormat)) return chatStreamResponses(messages, tools, sink, stopper);
        JSONObject body = buildBody(messages, tools, true);
        com.dsh.android.kernel.AppLog.i(ctx, "请求", model + " · " + (messages == null ? 0 : messages.length())
                + " 条消息 · " + (tools == null ? 0 : tools.length()) + " 个工具");
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/chat/completions").openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", ua());
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(120000);
        conn.setDoOutput(true);

        try {
            OutputStream os = conn.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.close();

            int code = conn.getResponseCode();
            if (code >= 400) {
                String resp = readAll(conn.getErrorStream());
                String msg = resp;
                try {
                    JSONObject e = new JSONObject(resp);
                    JSONObject er = e.optJSONObject("error");
                    if (er != null) msg = er.optString("message", resp);
                } catch (Exception ignored) {}
                com.dsh.android.kernel.AppLog.i(ctx, "HTTP", code + " " + msg);
                throw new Exception("HTTP " + code + ": " + msg);
            }
            com.dsh.android.kernel.AppLog.i(ctx, "HTTP", "200 开始接收流");

            active = conn;
            Result r = new Result();
            java.io.InputStream in = conn.getInputStream();
            activeIn = in;
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                if (stopper != null && stopper.stopped()) throw new Cancelled();
                if (!line.startsWith("data:")) continue;
                handleEvent(line.substring(5).trim(), r, sink);
            }
            com.dsh.android.kernel.AppLog.i(ctx, "响应", "正文 " + r.content.length() + " 字 · 思考 "
                    + r.reasoning.length() + " 字 · 工具调用 " + r.toolCalls.size() + " 个"
                    + (r.toolCalls.isEmpty() ? "" : "（" + r.toolCalls.get(0).name + "…）"));
            return r;
        } catch (Cancelled c) {
            throw c;
        } catch (java.io.IOException e) {
            // abort() 掐断连接时这里会抛 IO 异常，用户已经要求停下就别报成网络错误
            if (stopper != null && stopper.stopped()) throw new Cancelled();
            throw e;
        } finally {
            active = null;
            try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }


    // ------------------------------------------------------------ Responses API

    /** chat = /chat/completions；responses = /responses（OpenAI Responses API）。 */
    private String apiFormat = "chat";

    public void setApiFormat(String fmt) {
        this.apiFormat = "responses".equalsIgnoreCase(fmt) ? "responses" : "chat";
    }

    public String apiFormat() { return apiFormat; }

    /** 把 Chat Completions 风格的历史转成 Responses API 的 input 数组。 */
    private static JSONArray toResponsesInput(JSONArray messages, StringBuilder sysOut) throws Exception {
        JSONArray input = new JSONArray();
        if (messages == null) return input;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "");
            if ("system".equals(role)) {
                String t = m.optString("content", "");
                if (t.length() > 0) {
                    if (sysOut.length() > 0) sysOut.append("\n\n");
                    sysOut.append(t);
                }
                continue;
            }
            if ("user".equals(role)) {
                Object c = ChatBody.contentOf(m);
                JSONObject it = new JSONObject();
                it.put("role", "user");
                if (c instanceof String) {
                    it.put("content", c);
                } else {
                    JSONArray old = (JSONArray) c;
                    JSONArray nb = new JSONArray();
                    for (int k = 0; k < old.length(); k++) {
                        JSONObject b = old.optJSONObject(k);
                        if (b == null) continue;
                        String bt = b.optString("type", "");
                        if ("text".equals(bt)) {
                            JSONObject n1 = new JSONObject();
                            n1.put("type", "input_text");
                            n1.put("text", b.optString("text", ""));
                            nb.put(n1);
                        } else if ("image_url".equals(bt)) {
                            JSONObject n2 = new JSONObject();
                            n2.put("type", "input_image");
                            JSONObject hu = b.optJSONObject("image_url");
                            n2.put("image_url", hu == null ? "" : hu.optString("url", ""));
                            nb.put(n2);
                        }
                    }
                    it.put("content", nb);
                }
                input.put(it);
            } else if ("assistant".equals(role)) {
                String text = m.optString("content", "");
                if (text.length() > 0) {
                    JSONObject it = new JSONObject();
                    it.put("role", "assistant");
                    it.put("content", text);
                    input.put(it);
                }
                JSONArray tc = m.optJSONArray("tool_calls");
                if (tc != null) {
                    for (int k = 0; k < tc.length(); k++) {
                        JSONObject t = tc.optJSONObject(k);
                        if (t == null) continue;
                        JSONObject fn = t.optJSONObject("function");
                        JSONObject fc = new JSONObject();
                        fc.put("type", "function_call");
                        fc.put("call_id", t.optString("id", ""));
                        fc.put("name", fn == null ? "" : fn.optString("name", ""));
                        fc.put("arguments", fn == null ? "{}" : fn.optString("arguments", "{}"));
                        input.put(fc);
                    }
                }
            } else if ("tool".equals(role)) {
                JSONObject fo = new JSONObject();
                fo.put("type", "function_call_output");
                fo.put("call_id", m.optString("tool_call_id", ""));
                fo.put("output", m.optString("content", ""));
                input.put(fo);
            }
        }
        return input;
    }

    /** 组装 Responses API 请求体。 */
    private JSONObject buildResponsesBody(JSONArray messages, JSONArray tools, boolean stream)
            throws Exception {
        // 与 chat 版本一致：只看开关决定本地 web 工具在不在工具表里
        tools = applyWebSearchSwitch(tools, false);
        StringBuilder sys = new StringBuilder();
        JSONArray input = toResponsesInput(messages, sys);

        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("input", input);
        if (sys.length() > 0) body.put("instructions", sys.toString());
        if (maxTokens > 0) body.put("max_output_tokens", maxTokens);

        String effort = com.dsh.android.kernel.C.reasoningEffortFor(reasoningLevel);
        if (effort != null && effort.length() > 0) {
            JSONObject re = new JSONObject();
            re.put("effort", effort);
            body.put("reasoning", re);
        }

        if (tools != null && tools.length() > 0) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < tools.length(); i++) {
                JSONObject t = tools.optJSONObject(i);
                if (t == null) continue;
                JSONObject fn = t.optJSONObject("function");
                if (fn != null) {
                    JSONObject nt = new JSONObject();
                    nt.put("type", "function");
                    nt.put("name", fn.optString("name", ""));
                    if (fn.has("description")) nt.put("description", fn.optString("description", ""));
                    if (fn.has("parameters")) nt.put("parameters", fn.opt("parameters"));
                    out.put(nt);
                } else {
                    out.put(t);     // 服务端工具（如 deepseek_web_search）原样透传
                }
            }
            if (out.length() > 0) {
                body.put("tools", out);
                body.put("tool_choice", "auto");
            }
        }
        body.put("stream", stream);
        return body;
    }

    /** 走 /responses 的流式请求。事件格式与 chat/completions 完全不同，单独解析。 */
    private Result chatStreamResponses(JSONArray messages, JSONArray tools, StreamSink sink,
                                       Stopper stopper) throws Exception {
        JSONObject body = buildResponsesBody(messages, tools, true);
        com.dsh.android.kernel.AppLog.i(ctx, "请求", "[responses] " + model + " · "
                + (messages == null ? 0 : messages.length()) + " 条消息 · "
                + (tools == null ? 0 : tools.length()) + " 个工具");
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/responses").openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", ua());
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(120000);
        conn.setDoOutput(true);

        try {
            OutputStream os = conn.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.close();

            int code = conn.getResponseCode();
            if (code >= 400) {
                String resp = readAll(conn.getErrorStream());
                String msg = resp;
                try {
                    JSONObject e = new JSONObject(resp);
                    JSONObject er = e.optJSONObject("error");
                    if (er != null) msg = er.optString("message", resp);
                } catch (Exception ignored) {}
                com.dsh.android.kernel.AppLog.i(ctx, "HTTP", code + " " + msg);
                throw new Exception("HTTP " + code + ": " + msg);
            }
            com.dsh.android.kernel.AppLog.i(ctx, "HTTP", "200 开始接收流 (responses)");

            active = conn;
            Result r = new Result();
            java.util.HashMap<Integer, Integer> toolIdx = new java.util.HashMap<Integer, Integer>();
            java.io.InputStream in2 = conn.getInputStream();
            activeIn = in2;
            BufferedReader br = new BufferedReader(new InputStreamReader(in2, "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                if (stopper != null && stopper.stopped()) throw new Cancelled();
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.length() == 0 || "[DONE]".equals(data)) continue;
                JSONObject ev;
                try { ev = new JSONObject(data); } catch (Exception ex) { continue; }
                String type = ev.optString("type", "");

                if ("response.output_text.delta".equals(type)) {
                    String d = ev.optString("delta", "");
                    if (d.length() > 0) {
                        r.content += d;
                        if (sink != null) sink.onDelta(d);
                    }
                } else if (type.startsWith("response.reasoning") && type.endsWith(".delta")) {
                    String d = ev.optString("delta", "");
                    if (d.length() > 0) {
                        r.reasoning += d;
                        if (sink != null) sink.onReasoning(d);
                    }
                } else if ("response.output_item.added".equals(type)) {
                    JSONObject item = ev.optJSONObject("item");
                    if (item != null && "web_search_call".equals(item.optString("type", ""))) {
                        if (sink != null) sink.onServerToolEvent(true, item);
                    }
                    if (item != null && "function_call".equals(item.optString("type", ""))) {
                        int oi = ev.optInt("output_index", 0);
                        String callId = item.optString("call_id", item.optString("id", ""));
                        String nm = item.optString("name", "");
                        String args = item.optString("arguments", "");
                        if (!toolIdx.containsKey(oi)) {
                            int ti = r.toolCalls.size();
                            toolIdx.put(oi, ti);
                            r.toolCalls.add(new ToolCall(callId, nm, args == null ? "" : args));
                            if (sink != null) sink.onToolCallStart(ti, callId, nm);
                        } else {
                            ToolCall tc = r.toolCalls.get(toolIdx.get(oi));
                            if (callId.length() > 0) tc.id = callId;
                            if (nm.length() > 0) tc.name = nm;
                            if (args != null && args.length() > 0) tc.args = args;
                        }
                    }
                } else if ("response.function_call_arguments.delta".equals(type)) {
                    int oi = ev.optInt("output_index", 0);
                    String d = ev.optString("delta", "");
                    Integer ti = toolIdx.get(oi);
                    if (ti != null && d.length() > 0) {
                        r.toolCalls.get(ti).args += d;
                        if (sink != null) sink.onToolCallDelta(ti, d);
                    }
                } else if ("response.function_call_arguments.done".equals(type)) {
                    int oi = ev.optInt("output_index", 0);
                    String args = ev.optString("arguments", "");
                    Integer ti = toolIdx.get(oi);
                    if (ti != null && args.length() > 0) r.toolCalls.get(ti).args = args;
                } else if ("response.output_item.done".equals(type)) {
                    JSONObject item = ev.optJSONObject("item");
                    if (item != null && "web_search_call".equals(item.optString("type", ""))) {
                        if (sink != null) sink.onServerToolEvent(false, item);
                    }
                    if (item != null && "function_call".equals(item.optString("type", ""))) {
                        int oi = ev.optInt("output_index", 0);
                        Integer ti = toolIdx.get(oi);
                        if (ti != null) {
                            ToolCall tc = r.toolCalls.get(ti);
                            String cid = item.optString("call_id", "");
                            if (cid.length() > 0) tc.id = cid;
                            String nm = item.optString("name", "");
                            if (nm.length() > 0) tc.name = nm;
                            String args = item.optString("arguments", "");
                            if (args.length() > 0) tc.args = args;
                        }
                    }
                } else if ("response.completed".equals(type)) {
                    JSONObject resp = ev.optJSONObject("response");
                    if (resp != null && ctx != null) {
                        JSONObject usage = resp.optJSONObject("usage");
                        if (usage != null) {
                            com.dsh.android.kernel.UsageStats.addUsage(ctx,
                                    usage.optLong("input_tokens", 0),
                                    usage.optLong("output_tokens", 0));
                        }
                    }
                } else if ("response.failed".equals(type)) {
                    String msg = "responses 请求失败";
                    JSONObject resp = ev.optJSONObject("response");
                    if (resp != null) {
                        JSONObject er = resp.optJSONObject("error");
                        if (er != null) msg = er.optString("message", msg);
                    }
                    throw new Exception(msg);
                } else if ("error".equals(type)) {
                    throw new Exception(ev.optString("message", "responses 请求失败"));
                }
            }
            com.dsh.android.kernel.AppLog.i(ctx, "响应", "[responses] 正文 " + r.content.length() + " 字 · 思考 "
                    + r.reasoning.length() + " 字 · 工具调用 " + r.toolCalls.size() + " 个"
                    + (r.toolCalls.isEmpty() ? "" : "（" + r.toolCalls.get(0).name + "…）"));
            return r;
        } catch (Cancelled c) {
            throw c;
        } catch (java.io.IOException e) {
            if (stopper != null && stopper.stopped()) throw new Cancelled();
            throw e;
        } finally {
            active = null;
            activeIn = null;
            try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /** 非流式 /responses，仅用于 classify 这类短问答。 */
    private String classifyResponses(String system, String user) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("instructions", system);
        body.put("input", user);
        body.put("max_output_tokens", 32);
        body.put("stream", false);
        java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                new java.net.URL(baseUrl.replaceAll("/+$", "") + "/responses").openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", ua());
            c.setRequestProperty("Authorization", "Bearer " + apiKey);
            java.io.OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.flush();
            os.close();
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            JSONObject resp = new JSONObject(new String(bo.toByteArray(), "UTF-8"));
            if (resp.has("output_text")) return resp.optString("output_text", "");
            JSONArray out = resp.optJSONArray("output");
            if (out == null) return "";
            for (int i = 0; i < out.length(); i++) {
                JSONObject item = out.optJSONObject(i);
                if (item == null) continue;
                if (!"message".equals(item.optString("type", ""))) continue;
                JSONArray content = item.optJSONArray("content");
                if (content == null) continue;
                for (int k = 0; k < content.length(); k++) {
                    JSONObject part = content.optJSONObject(k);
                    if (part == null) continue;
                    String t = part.optString("text", "");
                    if (t.length() > 0) return t;
                }
            }
            return "";
        } finally {
            c.disconnect();
        }
    }
    private JSONObject buildBody(JSONArray messages, JSONArray tools, boolean stream) throws Exception {
        // 不再把本地工具整体换成 DeepSeek 服务端 web 工具（官方要求二者不能同时声明，
        // 换了之后终端/文件/屏幕这些本地工具全没了）。联网搜索改用本地 web__search / web__fetch，
        // 开关只决定这两个工具是否出现在工具表里。
        tools = applyWebSearchSwitch(tools, messages != null);
        return ChatBody.build(model, messages, tools, stream, maxTokens,
                com.dsh.android.kernel.C.reasoningEffortFor(reasoningLevel),
                com.dsh.android.kernel.C.thinkingOff(reasoningLevel));
    }

    /** 「联网搜索」开关：开 → 保留本地 web__search / web__fetch；关 → 从工具表里去掉它们。 */
    private JSONArray applyWebSearchSwitch(JSONArray tools, boolean log) {
        if (ctx == null || tools == null) return tools;
        boolean on = ctx.getSharedPreferences(com.dsh.android.kernel.C.SP_NAME,
                android.content.Context.MODE_PRIVATE).getBoolean("web_search", false);
        if (on) {
            if (log) com.dsh.android.kernel.AppLog.i(ctx, "联网搜索", "已开启（本地 web__search / web__fetch）");
            return tools;
        }
        JSONArray out = new JSONArray();
        int removed = 0;
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            String nm = fn == null ? t.optString("name", "") : fn.optString("name", "");
            String flat = nm.replace("__", ".");
            if ("web.search".equals(flat) || "web.fetch".equals(flat)) { removed++; continue; }
            out.put(t);
        }
        if (log && removed > 0) {
            com.dsh.android.kernel.AppLog.i(ctx, "联网搜索", "未开启，已从工具表移除 " + removed + " 个联网工具");
        }
        return out;
    }

    /**
     * 一次性短问答：给一段 system + user，返回纯文本。
     *
     * <p>用于安全分类这类「只要一个判断」的场景：不流式、不带工具、
     * max_tokens 很小，成本与延迟都可以忽略。
     */
    public String classify(String system, String user) throws Exception {
        if ("responses".equals(apiFormat)) return classifyResponses(system, user);
        org.json.JSONArray msgs = new org.json.JSONArray();
        org.json.JSONObject s1 = new org.json.JSONObject();
        s1.put("role", "system");
        s1.put("content", system);
        msgs.put(s1);
        org.json.JSONObject u = new org.json.JSONObject();
        u.put("role", "user");
        u.put("content", user);
        msgs.put(u);

        org.json.JSONObject body = new org.json.JSONObject();
        body.put("model", model);
        body.put("messages", msgs);
        body.put("max_tokens", 32);
        body.put("stream", false);

        java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                new java.net.URL(baseUrl.replaceAll("/+$", "") + "/chat/completions").openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", ua());
            c.setRequestProperty("Authorization", "Bearer " + apiKey);
            java.io.OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes("UTF-8"));
            os.flush();
            os.close();

            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();

            org.json.JSONObject resp = new org.json.JSONObject(new String(bo.toByteArray(), "UTF-8"));
            org.json.JSONArray choices = resp.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return "";
            org.json.JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            return msg == null ? "" : msg.optString("content", "");
        } finally {
            c.disconnect();
        }
    }

    /** 把响应里的 usage 累加到本地统计；没有就跳过。 */
    private void recordUsage(JSONObject o) {
        if (ctx == null) return;
        JSONObject usage = o.optJSONObject("usage");
        if (usage == null) return;
        com.dsh.android.kernel.UsageStats.addUsage(ctx,
                usage.optLong("prompt_tokens", 0), usage.optLong("completion_tokens", 0));
    }

    private Result parseNonStream(String json) throws Exception {
        JSONObject resp = new JSONObject(json);
        recordUsage(resp);
        JSONArray choices = resp.optJSONArray("choices");
        Result r = new Result();
        if (choices != null && choices.length() > 0) {
            JSONObject first = choices.optJSONObject(0);
            JSONObject msg = first.optJSONObject("message");
            if (msg != null) {
                Object content = msg.opt("content");
                if (content instanceof String) r.content = (String) content;
                else if (content != null) r.content = String.valueOf(content);
                JSONArray tc = msg.optJSONArray("tool_calls");
                if (tc != null) collectToolCalls(tc, r);
            }
        }
        return r;
    }

    /** 处理一条 SSE data 事件，把增量派发给界面并累积到结果里。 */
    private void handleEvent(String data, Result r, StreamSink sink) {
        if (data.length() == 0 || "[DONE]".equals(data)) return;
        JSONObject obj;
        try {
            obj = new JSONObject(data);
        } catch (Exception e) {
            return;
        }
        recordUsage(obj);
        JSONArray choices = obj.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return;
        JSONObject first = choices.optJSONObject(0);
        JSONObject delta = first == null ? null : first.optJSONObject("delta");
        if (delta == null) return;

        // 服务端联网工具进度（Chat Completions 的扩展字段，领在 choice 上）
        JSONObject ste = first.optJSONObject("server_tool_event");
        if (ste != null && ctx != null) {
            String et = ste.optString("type", "");
            JSONObject call = ste.optJSONObject("call");
            if ("call_started".equals(et) && call != null) {
                JSONObject action = call.optJSONObject("action");
                com.dsh.android.kernel.AppLog.i(ctx, "联网搜索",
                        "服务端工具 " + call.optString("type", "") + " "
                                + (action == null ? "" : action.toString()));
                if (sink != null) sink.onServerToolEvent(true, call);
            } else if ("call_completed".equals(et) && call != null) {
                com.dsh.android.kernel.AppLog.i(ctx, "联网搜索",
                        "服务端工具完成 " + call.optString("type", "")
                                + " status=" + call.optString("status", ""));
                if (sink != null) sink.onServerToolEvent(false, call);
            }
        }
        // finish_reason 每个分片都有，JSON null 会被 optString 变成字符串 "null"，必须先用 isNull 判断
        if (!first.isNull("finish_reason")) {
            String fr = first.optString("finish_reason", "");
            if (fr.length() > 0 && !"null".equals(fr) && !"stop".equals(fr) && ctx != null
                    && !"tool_calls".equals(fr) && !"length".equals(fr)) {
                com.dsh.android.kernel.AppLog.i(ctx, "响应", "finish_reason=" + fr);
            }
        }

        // 最后一个 chunk 的 delta 里带完整的 server_tool_calls 与 annotations，要存下来回传
        Object stc = delta.opt("server_tool_calls");
        if (stc instanceof JSONArray) r.serverToolCalls = (JSONArray) stc;
        Object ann = delta.opt("annotations");
        if (ann instanceof JSONArray) r.annotations = (JSONArray) ann;

        // 思考过程（reasoner 专有字段）
        Object rc = delta.opt("reasoning_content");
        if (rc instanceof String && ((String) rc).length() > 0) {
            r.reasoning += (String) rc;
            if (sink != null) sink.onReasoning((String) rc);
        }

        // 文本增量
        Object c = delta.opt("content");
        if (c instanceof String && ((String) c).length() > 0) {
            r.content += (String) c;
            if (sink != null) sink.onDelta((String) c);
        }

        // 工具调用增量
        JSONArray tc = delta.optJSONArray("tool_calls");
        if (tc == null) return;
        for (int i = 0; i < tc.length(); i++) {
            JSONObject t = tc.optJSONObject(i);
            if (t == null) continue;
            int idx = t.optInt("index", 0);
            String id = t.optString("id", null);
            JSONObject fn = t.optJSONObject("function");
            String name = fn == null ? null : fn.optString("name", null);
            String argsDelta = fn == null ? null : fn.optString("arguments", null);

            while (r.toolCalls.size() <= idx) {
                r.toolCalls.add(new ToolCall("", "", ""));
            }
            ToolCall target = r.toolCalls.get(idx);
            if (id != null) target.id = id;
            if (name != null) {
                target.name = name;
                if (sink != null) sink.onToolCallStart(idx, id, name);
            }
            if (argsDelta != null) {
                target.args += argsDelta;
                if (sink != null) sink.onToolCallDelta(idx, argsDelta);
            }
        }
    }

    private void collectToolCalls(JSONArray tc, Result r) {
        for (int i = 0; i < tc.length(); i++) {
            JSONObject t = tc.optJSONObject(i);
            if (t == null) continue;
            String id = t.optString("id", "");
            JSONObject fn = t.optJSONObject("function");
            String name = fn == null ? "" : fn.optString("name", "");
            String args = fn == null ? "{}" : fn.optString("arguments", "{}");
            r.toolCalls.add(new ToolCall(id, name, args));
        }
    }

    private String post(String path, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + path).openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", ua());
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(120000);
        conn.setDoOutput(true);

        OutputStream os = conn.getOutputStream();
        os.write(body.getBytes("UTF-8"));
        os.close();

        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String resp = readAll(is);
        if (code >= 400) {
            // 尝试解析错误信息
            String msg = resp;
            try {
                JSONObject e = new JSONObject(resp);
                JSONObject er = e.optJSONObject("error");
                if (er != null) msg = er.optString("message", resp);
            } catch (Exception ignored) {}
            throw new Exception("HTTP " + code + ": " + msg);
        }
        return resp;
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), "UTF-8");
    }
}
