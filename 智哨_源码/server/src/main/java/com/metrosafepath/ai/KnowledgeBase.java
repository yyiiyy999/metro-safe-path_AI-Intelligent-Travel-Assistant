package com.metrosafepath.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规则知识库（AI 问答兜底）。
 *
 * 无 LLM Key 时，问答层用"关键词检索 + 模板回答"兜底：把系统自己整理的
 * 静态规则知识（失物/购票/安检/运营时间/换乘/无障碍/优惠/退票/延时/寄存/
 * 夜间接驳/客服热线）做成可检索条目，问句命中即返回带来源标注的答案。
 *
 * 边界：知识库只回答"常识/指引"类问题，不产生任何可达性结论——可达性仍由
 * 列车级算法给出，这里不越界。
 */
@Component
public class KnowledgeBase {

    private static final class Entry {
        final String title;
        final List<String> keywords;
        final String answer;

        Entry(String title, List<String> keywords, String answer) {
            this.title = title;
            this.keywords = keywords;
            this.answer = answer;
        }
    }

    private final List<Entry> entries = new ArrayList<>();

    public KnowledgeBase() {
        load();
    }

    private void load() {
        try {
            ObjectMapper om = new ObjectMapper();
            ClassPathResource res = new ClassPathResource("data/knowledge_base.json");
            Object items = om.readValue(res.getInputStream(), Map.class).get("items");
            if (items instanceof List) {
                for (Object o : (List<?>) items) {
                    if (!(o instanceof Map)) {
                        continue;
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) o;
                    String title = str(m.get("title"));
                    String answer = str(m.get("answer"));
                    List<String> kws = new ArrayList<>();
                    Object kw = m.get("keywords");
                    if (kw instanceof List) {
                        for (Object k : (List<?>) kw) {
                            if (k != null) {
                                kws.add(String.valueOf(k));
                            }
                        }
                    }
                    if (!title.isBlank() && !answer.isBlank() && !kws.isEmpty()) {
                        entries.add(new Entry(title, kws, answer));
                    }
                }
            }
        } catch (Exception ignored) {
            // 知识库缺失时退化为空：问答仍走"没太理解"兜底，不影响其它意图
        }
    }

    /**
     * 关键词检索：按问句中命中的关键词个数打分，返回得分最高的条目；无命中返回 null。
     */
    public Map<String, Object> search(String question) {
        if (question == null || question.isBlank() || entries.isEmpty()) {
            return null;
        }
        String q = question.toLowerCase();
        Entry best = null;
        int bestScore = 0;
        for (Entry e : entries) {
            int score = 0;
            for (String kw : e.keywords) {
                if (q.contains(kw.toLowerCase())) {
                    score++;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = e;
            }
        }
        if (best == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", best.title);
        out.put("answer", best.answer);
        out.put("matchedKeywords", bestScore);
        out.put("basis", "KB");
        out.put("source", "智哨内置知识库（官方指引/项目规则整理）");
        out.put("note", "以上为规则知识库检索结果，非实时数据；涉及时刻/票务以车站与官方公告为准。");
        return out;
    }

    public int size() {
        return entries.size();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
