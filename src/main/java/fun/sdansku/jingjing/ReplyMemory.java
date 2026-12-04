package fun.sdansku.jingjing;

import android.content.Context;
import android.util.Log;


import java.util.LinkedHashSet;
import java.util.List;

/** 按会话作用域召回和写入长期记忆，维护向量与周期总结。 */
final class ReplyMemory {
    /** 记忆写入使用的应用环境。 */
    final Context context /* 应用环境，用于本地存储与素材读取 */;
    /** 初始化当前应用的记忆组件。 */
    ReplyMemory(Context context /* 应用环境，用于本地存储与素材读取 */) { this.context = context; }
    private static final String TAG = BridgeServer.TAG;
    private static final int MAX_RECALL_CHARS = 1200;
    private static final int MAX_RECALL_LINES = 5;
    private static final int MAX_KEYWORDS = 12;
    private static final int SUMMARY_EVERY = 10;
    /** 向量召回的余弦阈值：低于它就算「不像」，避免把无关记忆塞进上下文。 */
    private static final double VECTOR_MIN_SCORE = 0.42;
    /** 后台补算向量的并发度：单线程够了，别和回复抢 CPU。 */
    private static final java.util.concurrent.ExecutorService VECTORIZER =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    /** 每次补算多少条，避免一次几十个请求。 */
    private static final int VECTOR_BACKFILL_BATCH = 3;
    private static final String RECALL_HEAD = "[相关记忆]\n";
    private static final String RECALL_TAIL = "[/相关记忆]\n\n";
    /** 响应模型发起的记忆/知识库检索工具调用，返回可直接读的文本。 */
    static String runLocalLookup(MemoryStore memory /* 当前会话长期记忆存储 */, String scope /* 账号与会话作用域 */, String toolName /* 模型请求的工具名 */, String query /* 记忆检索关键词 */) {
        String q = query == null ? "" : query.trim();
        if ("search_memory".equals(toolName)) {
            List<String> hits /* 当前范围内召回的资料 */;
            if (q.isEmpty()) {
                hits = memory.recent(scope, 6);
            } else {
                String[] words /* 用于记忆召回的关键词 */ = keywords(q);
                hits = words.length == 0 ? memory.recent(scope, 4) : memory.search(scope, words, 8);
            }
            Log.i(TAG, "tool_mem n=" + hits.size());
            if (hits.isEmpty()) return "未找到相关历史记忆。";
            StringBuilder sb /* 待组装文本缓冲 */ = new StringBuilder();
            for (String h : hits) {
                String line /* 当前待拼接文本行 */ = oneLine(h, 240);
                if (sb.length() + line.length() + 2 > 1500) break;
                sb.append("- ").append(line).append('\n');
            }
            return sb.toString().trim();
        }
        if ("search_kb".equals(toolName)) {
            KnowledgeStore kb /* 本地知识召回块 */ = new KnowledgeStore(memory);
            List<KnowledgeStore.Entry> hits /* 当前范围内召回的资料 */ =
                    q.isEmpty() ? kb.list(6, scope) : kb.search(q, 5, scope);
            Log.i(TAG, "tool_kb n=" + hits.size());
            if (hits.isEmpty()) return "知识库未命中相关条目。";
            StringBuilder sb /* 待组装文本缓冲 */ = new StringBuilder();
            for (KnowledgeStore.Entry e : hits) {
                String line /* 当前待拼接文本行 */ = "来源：" + KnowledgeSearch.sourceLabel(e) + " | 问："
                        + oneLine(e.question, 100) + " | 答：" + oneLine(e.answer, 260);
                if (sb.length() + line.length() + 2 > 1500) break;
                sb.append("- ").append(line).append('\n');
            }
            return sb.toString().trim();
        }
        return "";
    }

    /** 按会话作用域召回长期记忆：优先向量相似，未配向量或调用失败时退回关键词。 */
    static String recall(MemoryStore memory /* 当前会话长期记忆存储 */, String scope /* 账号与会话作用域 */, String question /* 原始用户请求正文 */,
                                 ConfigVault.Snapshot config /* 本轮绑定的模型配置 */) {
        String facts /* 具体事实独立块（仅私聊注入，群聊不注入他人印象） */ = factsBlock(memory, scope);
        try {
            // 先试向量召回（配了 embedding 模型才算）：语义相近的旧记忆能命中，
            // 不用非得「同词」。失败或没配就退回关键词，行为与旧版一致。
            List<String> hits /* 当前范围内召回的资料 */ = null;
            String vecModel = config == null ? "" : config.embeddingModel;
            if (!vecModel.isEmpty() && scope != null) {
                String embedBase = config.embeddingEndpoint.isEmpty()
                        ? config.endpoint : config.embeddingEndpoint;
                float[] qv = EmbeddingClient.embed(embedBase, config.apiKey, vecModel, question);
                if (qv != null) {
                    hits = memory.searchVector(scope, qv, vecModel, MAX_RECALL_LINES, VECTOR_MIN_SCORE);
                    Log.i(TAG, "mem_vec n=" + (hits == null ? 0 : hits.size()));
                }
            }
            if (hits == null || hits.isEmpty()) {
                String[] words /* 用于记忆召回的关键词 */ = keywords(question);
                if (words.length == 0) {
                    Log.i(TAG, "mem_recall n=0");
                    return facts + question;
                }
                hits = memory.search(scope, words, MAX_RECALL_LINES);
            }
            if (hits.isEmpty()) {
                Log.i(TAG, "mem_recall n=0");
                return facts + question;
            }
            StringBuilder block = new StringBuilder(RECALL_HEAD);
            int used = 0;
            for (String hit : hits) {
                String line /* 当前待拼接文本行 */ = oneLine(hit, 240);
                if (line.isEmpty()) continue;
                if (block.length() + line.length() + 1 + RECALL_TAIL.length() > MAX_RECALL_CHARS) break;
                block.append(line).append('\n');
                used++;
            }
            if (used == 0) {
                Log.i(TAG, "mem_recall n=0");
                return facts + question;
            }
            Log.i(TAG, "mem_recall n=" + used);
            block.append(RECALL_TAIL);
            return facts + block.append(question).toString();
        } catch (RuntimeException e) {
            Log.i(TAG, "mem_recall n=0");
            return facts + question;
        }
    }

    /** 把一轮问答写进会话记忆并异步补向量；返回本轮是否已满十轮、需要触发总结。 */
    boolean saveTurn(MemoryStore memory /* 当前会话长期记忆存储 */, String scope /* 账号与会话作用域 */, String question /* 原始用户请求正文 */, String answer /* 模型完整回答正文 */,
                             ConfigVault.Snapshot config /* 本轮绑定的模型配置 */) {
        try {
            String content /* 待保存或校验的内容 */ = "用户: " + question + "\n鲸鲸: " + answer;
            long id /* 当前操作或消息关联标识 */ = memory.addMemo(scope, MemoryStore.KIND_TURN, content);
            Log.i(TAG, "mem_save");
            vectorizeAsync(scope, id, content, config);
            return memory.countTurns(scope) % SUMMARY_EVERY == 0;
        } catch (RuntimeException e) {
            Log.i(TAG, "mem_save fail");
            return false;
        }
    }

    /**
     * 后台给这条记忆补向量。回复链路不等它 —— embedding 慢或挂了都不能让用户多等，
     * 下一次召回时用不上就用关键词兜底。
     */
    void vectorizeAsync(final String scope /* 账号与会话作用域 */, final long id /* 当前操作或消息关联标识 */, final String content /* 待保存或校验的内容 */,
                                final ConfigVault.Snapshot config /* 本轮绑定的模型配置 */) {
        if (config == null || config.embeddingModel.isEmpty() || scope == null || id <= 0) return;
        final String endpoint /* 模型接口地址 */ = config.embeddingEndpoint.isEmpty()
                ? config.endpoint : config.embeddingEndpoint;
        final String key /* 当前作用域或配置键 */ = config.apiKey;
        final String model /* 向量模型名称 */ = config.embeddingModel;
        try {
            VECTORIZER.execute(new Runnable() {
                @Override public void run() {
                    MemoryStore store /* 当前会话历史存储 */ = null;
                    try {
                        float[] vec /* 当前向量结果 */ = EmbeddingClient.embed(endpoint, key, model, content);
                        if (vec == null) return;
                        store = new MemoryStore(context);
                        store.setVector(id, vec, model);
                        Log.i(TAG, "mem_vec_save dim=" + vec.length);
                        backfillVectors(store, scope, endpoint, key, model);
                    } catch (Throwable ignored) {
                    } finally {
                        if (store != null) {
                            try {
                                store.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    /** 顺手把最近几条还没向量的老记忆补上，让历史也能被语义召回。 */
    static void backfillVectors(MemoryStore store /* 当前会话历史存储 */, String scope /* 账号与会话作用域 */, String endpoint /* 模型接口地址 */,
                                        String key /* 当前作用域或配置键 */, String model /* 向量模型名称 */) {
        try {
            List<String[]> pending /* 尚未向量化的记忆集合 */ = store.unvectorized(scope, VECTOR_BACKFILL_BATCH);
            for (String[] row /* 当前待处理记忆行 */ : pending) {
                if (row == null || row.length < 2) continue;
                long pid /* 历史记忆主键 */;
                try {
                    pid = Long.parseLong(row[0]);
                } catch (NumberFormatException e) {
                    continue;
                }
                float[] vec /* 当前向量结果 */ = EmbeddingClient.embed(endpoint, key, model, row[1]);
                if (vec == null) return;
                store.setVector(pid, vec, model);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 把最近若干轮对话压缩成一条长期摘要，只留稳定事实与约定，不复述原话。 */
    static void writeSummary(MemoryStore memory /* 当前会话长期记忆存储 */, String scope /* 账号与会话作用域 */, ConfigVault.Snapshot config /* 本轮绑定的模型配置 */) {
        try {
            List<String> turns /* 待总结的最近对话 */ = memory.recentTurns(scope, SUMMARY_EVERY);
            if (turns.isEmpty()) return;
            StringBuilder prompt /* 总结请求文本 */ = new StringBuilder(
                    "把下面最近的对话压缩成不超过 200 字的中文长期记忆，只保留稳定事实、偏好与约定，不要复述原话：\n");
            for (int i /* 当前遍历位置 */ = turns.size() - 1; i >= 0; i--) {
                prompt.append("- ").append(oneLine(turns.get(i), 300)).append('\n');
            }
            String text /* 待处理正文 */ = prompt.length() > 8000 ? prompt.substring(0, 8000) : prompt.toString();
            ModelClient.ReplyResult res /* 模型总结返回 */ = ModelClient.replyWithUsage(
                    config.endpoint, config.apiKey, config.model, config.persona, null, text);
            InboxStore.recordExtraTokens(res);
            memory.addMemo(scope, MemoryStore.KIND_SUMMARY, res.text);
            Log.i(TAG, "mem_summary ok");
        } catch (Exception e) {
            Log.i(TAG, "mem_summary fail");
        }
    }

    /** 从正文里抽出用于关键词检索的词元集合，过滤单字与噪声。 */
    static String[] keywords(String text /* 待处理正文 */) {
        LinkedHashSet<String> out /* 收集后的查询结果 */ = new LinkedHashSet<>();
        if (text == null) return new String[0];
        StringBuilder clean = new StringBuilder(text.length());
        for (int i /* 当前遍历位置 */ = 0; i < text.length() && clean.length() < 400; i++) {
            char ch = text.charAt(i);
            clean.append(Character.isLetterOrDigit(ch) ? ch : ' ');
        }
        for (String token /* 当前关键词片段 */ : clean.toString().split("\\s+")) {
            if (out.size() >= MAX_KEYWORDS) break;
            if (token.length() < 2) continue;
            if (token.length() <= 4) {
                out.add(token);
                continue;
            }
            for (int i /* 当前遍历位置 */ = 0; i + 3 <= token.length() && out.size() < MAX_KEYWORDS; i++) {
                out.add(token.substring(i, i + 3));
            }
        }
        return out.toArray(new String[0]);
    }
    /** 把多行正文压成单行并按字符上限截断，供日志与面板展示。 */
    static String oneLine(String text /* 待处理正文 */, int cap /* 输出字符上限 */) {
        if (text == null) return "";
        String line /* 当前待拼接文本行 */ = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (line.length() <= cap) return line;
        int end = cap;
        if (Character.isHighSurrogate(line.charAt(end - 1)) && Character.isLowSurrogate(line.charAt(end))) end--;
        return line.substring(0, end);
    }

    /** 具体事实块：只私聊注入；群聊不注入他人印象（与 BG 的隐私修复一致）。 */
    static String factsBlock(MemoryStore memory /* 当前会话长期记忆存储 */, String scope /* 账号与会话作用域 */) {
        if (scope == null || scope.endsWith("@chatroom")) return "";
        try {
            List<String> facts = memory.recentFacts(scope, 4); // 最多 4 条，避免占满上下文
            if (facts.isEmpty()) return "";
            StringBuilder sb = new StringBuilder("[你记得的具体事实]\n");
            for (String f : facts) sb.append("- ").append(oneLine(f, 160)).append('\n');
            sb.append("[/记得的事实]\n\n");
            return sb.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** 记一条具体事实（模型主动调用 remember_fact 时走这里）：写 fact 并异步补向量。 */
    boolean saveFact(MemoryStore memory /* 当前会话长期记忆存储 */, String scope /* 账号与会话作用域 */,
                     String content /* 事实正文 */, String source /* 来源 */, ConfigVault.Snapshot config /* 本轮绑定的模型配置 */) {
        try {
            long id = memory.addFact(scope, content, source);
            Log.i(TAG, "fact_save");
            vectorizeAsync(scope, id, content, config);
            return id > 0;
        } catch (RuntimeException e) {
            Log.i(TAG, "fact_save fail");
            return false;
        }
    }

}
