package com.metrosafepath.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 大语言模型意图解析（可选实现）。
 *
 * 仅在 metro.ai.llm.enabled=true 时装配。任何一次外部调用失败（超时、网络、
 * 返回格式不符）都会把 degraded 置为 true，由 AiChatService 自动降级到规则解析。
 * 这是作品说明"外部服务不可用时自动降级为表单查询并提示人工核验"的落地方式。
 *
 * 提示词刻意把 LLM 约束在窄边界内：只输出意图与槽位 JSON，
 * 不允许它编造车次、时刻或可达性结论。
 */
@Component
@ConditionalOnProperty(name = "metro.ai.llm.enabled", havingValue = "true")
public class LlmIntentModel implements IntentModel {

    private static final Logger log = LoggerFactory.getLogger(LlmIntentModel.class);

    private static final String SYSTEM_PROMPT =
            "你是城市轨道交通出行问答的意图解析器。只做一件事：把用户提问解析为 JSON，"
            + "字段为 kind(from/to/date/calendar/time/tripId)。"
            + "kind 取值：LAST_TRAIN(末班车)、JOURNEY(换乘)、TRAP(坑人车次)、"
            + "TRIP_DETAIL(车次明细)、RISK_REPORT(运营风险周报)、MODEL_INFO(模型指标)、HELP、UNKNOWN。"
            + "date 用 yyyy-MM-dd；calendar 取 auto/weekday/weekend/holiday；"
            + "time 用 HH:MM。不要输出任何解释文字，不要编造车次或时刻，不要判断是否可达。"
            + "对话是多轮的：若当前这句省略了出发站/目的站/时间（如「那晚上十点半呢」「那班车呢」），"
            + "可以从给出的历史槽位继承缺失的字段，但不得补出历史里从未出现过的站名。"
            + "只输出 JSON。";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RuleIntentModel fallback;
    private final RestClient client;

    @Value("${metro.ai.llm.endpoint:}")
    private String endpoint;

    @Value("${metro.ai.llm.api-key:}")
    private String apiKey;

    @Value("${metro.ai.llm.model:}")
    private String model;

    private volatile boolean degraded = false;

    public LlmIntentModel(RuleIntentModel fallback) {
        this.fallback = fallback;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(8));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public String name() {
        return "llm-intent-parser(" + (model == null || model.isBlank() ? "default" : model) + ")";
    }

    @Override
    public boolean degraded() {
        return degraded;
    }

    @Override
    public AiIntent parse(String question) {
        return parse(question, null);
    }

    /**
     * 多轮解析：把最近几轮的「提问 + 已解析槽位」拼成对话历史喂给模型。
     *
     * 只喂结构化槽位（不喂完整答案），一是省 token，二是避免模型把上一轮的业务结论
     * 当成自己的判断依据——它只负责把这句话解析成槽位，不参与可达性判断。
     */
    @Override
    public AiIntent parse(String question, java.util.List<ChatTurn> history) {
        if (endpoint == null || endpoint.isBlank()) {
            degraded = true;
            return withSource(fallback.parse(question));
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("messages", buildMessages(question, history));
            body.put("temperature", 0);
            body.put("response_format", Map.of("type", "json_object"));

            String raw = client.post()
                    .uri(endpoint)
                    .headers(h -> {
                        h.set("Content-Type", "application/json");
                        if (apiKey != null && !apiKey.isBlank()) {
                            h.set("Authorization", "Bearer " + apiKey);
                        }
                    })
                    .body(body)
                    .retrieve()
                    .body(String.class);

            AiIntent it = parseResponse(raw, question);
            degraded = false;
            return it;
        } catch (Exception e) {
            log.warn("LLM 意图解析失败，降级为规则解析：{}", e.getMessage());
            degraded = true;
            return withSource(fallback.parse(question));
        }
    }

    /** system + 最近 4 轮历史（user 原句 / assistant 槽位 JSON）+ 当前句 */
    private Object[] buildMessages(String question, java.util.List<ChatTurn> history) {
        List<Map<String, Object>> msgs = new ArrayList<>();
        msgs.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        if (history != null && !history.isEmpty()) {
            int from = Math.max(0, history.size() - 4);
            for (ChatTurn t : history.subList(from, history.size())) {
                if (t.question == null) {
                    continue;
                }
                Map<String, Object> slot = new LinkedHashMap<>();
                slot.put("kind", t.kind);
                slot.put("from", t.from);
                slot.put("to", t.to);
                slot.put("time", t.timeMin == null ? null
                        : String.format("%02d:%02d", t.timeMin / 60, t.timeMin % 60));
                String slotJson;
                try {
                    slotJson = objectMapper.writeValueAsString(slot);
                } catch (Exception e) {
                    slotJson = "{}";
                }
                msgs.add(Map.of("role", "user", "content", t.question));
                msgs.add(Map.of("role", "assistant", "content", slotJson));
            }
        }
        msgs.add(Map.of("role", "user", "content", question == null ? "" : question));
        return msgs.toArray();
    }

    private AiIntent withSource(AiIntent it) {
        it.source = "rule-fallback";
        return it;
    }

    private AiIntent parseResponse(String raw, String question) throws Exception {
        JsonNode root = objectMapper.readTree(raw);
        // 兼容 OpenAI 风格 {choices:[{message:{content}}]} 与直出 JSON
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        JsonNode payload = content.isTextual() ? objectMapper.readTree(content.asText()) : root;

        AiIntent it = new AiIntent();
        it.raw = question;
        it.source = "llm";
        String kind = payload.path("kind").asText("UNKNOWN").toUpperCase();
        try {
            it.kind = AiIntent.Kind.valueOf(kind);
        } catch (Exception e) {
            it.kind = AiIntent.Kind.UNKNOWN;
        }
        it.from = text(payload, "from");
        it.to = text(payload, "to");
        it.date = text(payload, "date");
        it.calendar = text(payload, "calendar");
        it.tripId = text(payload, "tripId");
        String time = text(payload, "time");
        if (time != null && time.indexOf(':') > 0) {
            String[] p = time.split(":");
            try {
                it.timeMin = Integer.parseInt(p[0].trim()) * 60 + Integer.parseInt(p[1].trim());
            } catch (Exception ignored) {
                // 时刻串不合规时忽略该槽位，交由兜底逻辑
            }
        }
        for (String k : new String[]{"from", "to", "date", "calendar", "time", "tripId"}) {
            Object v = payload.path(k).asText(null);
            if (v != null && !String.valueOf(v).isBlank() && !"null".equals(v)) {
                it.slots.add(k);
            }
        }
        it.confidence = it.kind == AiIntent.Kind.UNKNOWN ? 0.3 : 0.85;
        if (!it.usable()) {
            // 模型给出的槽位不完整时，用规则解析补齐起终点
            AiIntent rule = fallback.parse(question);
            if (it.from == null) {
                it.from = rule.from;
            }
            if (it.to == null) {
                it.to = rule.to;
            }
            it.clarify = rule.clarify;
            it.missing.addAll(rule.missing);
        }
        return it;
    }

    private static String text(JsonNode n, String field) {
        String v = n.path(field).asText(null);
        return (v == null || v.isBlank() || "null".equals(v)) ? null : v;
    }
}
