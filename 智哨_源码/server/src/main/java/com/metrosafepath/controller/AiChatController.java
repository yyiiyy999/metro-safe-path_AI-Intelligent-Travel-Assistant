package com.metrosafepath.controller;

import com.metrosafepath.ai.AiChatService;
import com.metrosafepath.common.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * AI 赋能接口 10：对话式出行问答助手
 *
 *  GET  /api/ai/chat?q=从春熙路到犀浦还能赶上末班车吗&from=&to=&date=&calendar=&sid=
 *  POST /api/ai/chat  {"question":"...","from":"...","to":"...","sid":"..."}
 *
 * 语言模型只做意图解析与接口编排，可达性结论一律由列车级算法给出；
 * 外部语言模型不可用时自动降级为规则解析 + 表单查询，并在响应中标注。
 *
 * sid 为会话标识：同一 sid 的连续提问会共享最多 8 轮上下文（省略句补槽、追问上一轮结论）。
 * 不传 sid 时服务端新建一个并通过 context.sessionId 回传，前端下一句带上即可接上。
 */
@RestController
@RequestMapping("/api/ai")
public class AiChatController {

    private final AiChatService aiChatService;

    public AiChatController(AiChatService aiChatService) {
        this.aiChatService = aiChatService;
    }

    @GetMapping("/chat")
    public ApiResponse chatGet(@RequestParam(value = "q", required = false) String q,
                               @RequestParam(value = "from", required = false) String from,
                               @RequestParam(value = "to", required = false) String to,
                               @RequestParam(value = "date", required = false) String date,
                               @RequestParam(value = "calendar", required = false) String calendar,
                               @RequestParam(value = "sid", required = false) String sid) {
        return ApiResponse.ok(aiChatService.chat(q, from, to, date, calendar, sid));
    }

    @PostMapping("/chat")
    public ApiResponse chatPost(@RequestBody Map<String, Object> body) {
        String sid = str(body.get("sid"));
        if (sid == null) {
            sid = str(body.get("sessionId"));
        }
        return ApiResponse.ok(aiChatService.chat(
                str(body.get("question")),
                str(body.get("from")),
                str(body.get("to")),
                str(body.get("date")),
                str(body.get("calendar")),
                sid));
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
