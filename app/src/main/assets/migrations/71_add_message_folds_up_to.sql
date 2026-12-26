-- 链式摘要：摘要块覆盖边界。仅 isContextSummary=1 的行有意义：
-- foldsUpToTimestamp = 该摘要块覆盖的原文边界（被折叠的最后一条消息的 timestamp）。
-- 回放据此裁窗口（边界之前的原文由摘要块链代表，不再重复回放），
-- 新语义下 head 不再标 isCompacted。旧摘要块保持 0，走 legacy 兼容回放。
ALTER TABLE `agent_messages` ADD COLUMN `foldsUpToTimestamp` INTEGER NOT NULL DEFAULT 0;
