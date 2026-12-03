package fun.sdansku.jingjing;

import java.util.LinkedHashMap;
import java.util.Map;

/** 汇合先到的微信确认和后到的完整正文，不以提交返回值代替ack。 */
final class ReplyAckState {
    /** 所有已登记片段及其确认状态，null代表还没收到ack。 */
    private final Map<String, Boolean> chunks /* 已登记片段确认集合 */ = new LinkedHashMap<>();
    /** 模型和出站尾段是否已经完成。 */
    private boolean finished /* 完整正文是否已就绪 */;
    /** 任何拒绝、解析失败或片段丢失都禁止记录完整回答。 */
    private boolean failed /* 任务或发送是否失败 */;
    /** 完整回复是否已经领取，确保一次落库。 */
    private boolean claimed /* 完整记录是否已经领取 */;

    /** 必须在真正调用发送接口之前登记片段。 */
    synchronized void register(String id /* 本片段回执标识 */) { chunks.put(id, null); }
    /** 保存可能同步到达的回执，不要求正文已经生成完成。 */
    synchronized void ack(String id /* 已登记片段标识 */, boolean queued /* 微信是否接受 */) {
        if (!chunks.containsKey(id)) return;
        chunks.put(id, queued);
        if (!queued) failed = true;
    }
    /** 最终校验和尾段提交完成后关闭登记阶段。 */
    synchronized void finish(boolean failed /* 此次生成或发送是否失败 */) {
        this.finished = true;
        this.failed |= failed;
    }
    /** 只有全部片段真实ack且完整文本已就绪时才领取一次。 */
    synchronized boolean claim() {
        if (claimed || failed || !finished || chunks.isEmpty()) return false;
        for (Boolean accepted /* 底层是否接受当前提交 */ : chunks.values()) { // 已登记片段的微信确认
            if (!Boolean.TRUE.equals(accepted)) return false;
        }
        claimed = true;
        return true;
    }
}
