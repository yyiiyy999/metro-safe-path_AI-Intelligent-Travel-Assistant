package com.metrosafepath.ai;

import java.util.List;

/**
 * 意图解析模型接口。
 *
 * 这是"可随时更换真 LLM"的替换点：
 *   - RuleIntentModel   —— 默认实现（关键词 + 站名最长匹配），零外部依赖、可离线、可审计；
 *   - LlmIntentModel    —— 配置开启后启用（metro.ai.llm.enabled=true），把提问交给外部
 *                          大模型做意图解析，返回同一 AiIntent 结构。
 *
 * 无论哪种实现，其输出都被严格限定为"意图 + 槽位"，
 * 不参与任何可达性判定——这正是作品说明要求的"窄边界"。
 *
 * 带 history 的重载用于多轮对话：实现可以忽略它（规则解析即忽略，随后由
 * ChatContextResolver 统一补槽），也可以把它拼进提示词（大模型据此消解指代）。
 * 两条路径最终都落回同一个 AiIntent，下游编排不必区分。
 */
public interface IntentModel {

    AiIntent parse(String question);

    /** 带会话历史的多轮解析；默认忽略历史，保持单轮行为 */
    default AiIntent parse(String question, List<ChatTurn> history) {
        return parse(question);
    }

    /** 实现名，随响应返回以便说明结论来源 */
    String name();

    /** 是否处于降级状态（外部服务不可用时为 true） */
    default boolean degraded() {
        return false;
    }
}
