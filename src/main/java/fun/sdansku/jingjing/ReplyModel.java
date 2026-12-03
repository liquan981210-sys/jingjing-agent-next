package fun.sdansku.jingjing;

import android.util.Log;



/** 执行主模型、有限重试与备用模型，保留已有副作用不重放约束。 */
final class ReplyModel {
    /** 日志标签。 */
    static final String TAG = BridgeServer.TAG;
    /** 执行主备模型；流式已发生副作用时禁止重放。 */
    static boolean generate(ReplyTurn task /* 当前回复任务，携带原始身份及阶段状态 */) throws Exception {
            task.answer = null;
            task.usedModel = task.config.model;
            task.usedSrc = "primary";
            task.stream.start();
            final ModelHttp.StreamSink streamSink /* SSE增量计时回调 */ = task.stream.enabled() ? task.stream::delta : null;
            try {
                task.usedResult = ModelClient.replyWithUsage(task.config.endpoint, task.config.apiKey, task.config.model,
                        task.effectivePersona, task.history, task.input, task.imageData, task.toolCtx, task.ambient, streamSink);
                task.answer = task.usedResult.text;
                Log.i(TAG, "llm_ok src=primary tok=" + task.usedResult.totalTokens
                        + " pt=" + task.usedResult.promptTokens + " ct=" + task.usedResult.completionTokens
                        + " steps=" + task.usedResult.steps + " tools=" + task.usedResult.toolCalls);
            } catch (Exception primaryError /* 主模型调用异常 */) {
                // 偶发网络/网关抖动不该吞掉整条回复：主模型快速重试一次再考虑备用
                String pErr /* 主模型失败摘要 */ = primaryError.getClass().getSimpleName()
                        + (primaryError.getMessage() == null ? "" : (": " + primaryError.getMessage()));
                // 本轮已经有副作用工具真的落地（发图/表情/拍/@/撤回/生图/技能），
                // 再跑一次模型会把同一件事重做一遍（重复发图、重复拍、重复撤回）。
                // 这条回复宁可失败，也不制造重复副作用；纯读工具不影响，照常重试。
                if (task.sideEffectFired.get()) {
                    Log.i(TAG, "failover_skip_sideeffect stage=primary_retry reason=" + pErr);
                    InboxStore.markFailed(task.inboxId, task.talker, "主模型失败（本轮已产生工具副作用，不重试）",
                            "首次：" + pErr + "\n本轮已有副作用工具执行，跳过重试与备用模型",
                            task.config.model, "primary", System.currentTimeMillis() - task.genStartMs, null);
                    task.host.status("模型调用失败 · 本轮已有工具操作，未重试");
                    return false;
                }
                Log.i(TAG, "llm_retry reason=" + pErr);
                try {
                    Thread.sleep(400L);
                    task.usedSrc = "primary_retry";
                    task.usedResult = ModelClient.replyWithUsage(task.config.endpoint, task.config.apiKey, task.config.model,
                            task.effectivePersona, task.history, task.input, task.imageData, task.toolCtx, task.ambient);
                    task.answer = task.usedResult.text;
                    Log.i(TAG, "llm_ok src=primary(retry) tok=" + task.usedResult.totalTokens
                            + " pt=" + task.usedResult.promptTokens + " ct=" + task.usedResult.completionTokens
                            + " steps=" + task.usedResult.steps + " tools=" + task.usedResult.toolCalls);
                } catch (Exception retryError /* 主模型重试异常 */) {
                    String rErr /* 重试失败摘要 */ = retryError.getClass().getSimpleName()
                            + (retryError.getMessage() == null ? "" : (": " + retryError.getMessage()));
                    Log.i(TAG, "llm_retry fail " + rErr);
                    // 同一条防线：重试那一轮也可能已经把副作用做完了，这时切备用同样会重做。
                    if (task.sideEffectFired.get()) {
                        Log.i(TAG, "failover_skip_sideeffect stage=backup reason=" + rErr);
                        InboxStore.markFailed(task.inboxId, task.talker, "主模型失败（本轮已产生工具副作用，不切备用）",
                                "首次：" + pErr + "\n重试：" + rErr + "\n本轮已有副作用工具执行，跳过备用模型",
                                task.config.model, "primary", System.currentTimeMillis() - task.genStartMs, null);
                        task.host.status("模型调用失败 · 本轮已有工具操作，未切备用");
                        return false;
                    }
                    if (!task.backupReady) {
                        Log.i(TAG, "llm_fail both reason=" + rErr);
                        InboxStore.markFailed(task.inboxId, task.talker, "主模型失败（无备用）",
                                "首次：" + pErr + "\n重试：" + rErr,
                                task.config.model, "primary", System.currentTimeMillis() - task.genStartMs, null);
                        task.host.status("模型调用失败 · 未配置备用模型");
                        return false;
                    }
                    Log.i(TAG, "llm_fallback reason=" + rErr);
                    try {
                        task.usedModel = task.backup.model;
                        task.usedSrc = "backup";
                        task.usedResult = ModelClient.replyWithUsage(task.backup.endpoint, task.backup.apiKey, task.backup.model,
                                task.effectivePersona, task.history, task.input, task.imageData, task.toolCtx, task.ambient);
                        task.answer = task.usedResult.text;
                        Log.i(TAG, "llm_ok src=backup tok=" + task.usedResult.totalTokens
                                + " pt=" + task.usedResult.promptTokens + " ct=" + task.usedResult.completionTokens
                                + " steps=" + task.usedResult.steps + " tools=" + task.usedResult.toolCalls);
                    } catch (Exception backupError /* 备用模型调用异常 */) {
                        String bErr /* 备用失败摘要 */ = backupError.getClass().getSimpleName()
                                + (backupError.getMessage() == null ? "" : (": " + backupError.getMessage()));
                        Log.i(TAG, "llm_fail both backup reason=" + bErr);
                        InboxStore.markFailed(task.inboxId, task.talker, "主备模型均失败",
                                "主模型：" + rErr + "\n备用(" + task.backup.model + ")：" + bErr,
                                task.backup.model, "backup", System.currentTimeMillis() - task.genStartMs, null);
                        task.host.status("模型调用失败 · 主备均不可用");
                        return false;
                    }
                }
            } finally {
                task.stream.stop();
            }
            if (task.answer == null) {
                Log.i(TAG, "llm_fail empty");
                InboxStore.markFailed(task.inboxId, task.talker, "模型返回为空", "response content empty",
                        task.usedModel, task.usedSrc, System.currentTimeMillis() - task.genStartMs, task.usedResult);
                task.host.status("模型返回为空 · 未发送");
                return false;
            }
        return true;
    }

}
