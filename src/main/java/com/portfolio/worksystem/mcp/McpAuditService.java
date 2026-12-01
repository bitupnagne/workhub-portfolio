package com.portfolio.worksystem.mcp;

import com.portfolio.worksystem.mapper.McpMapper;
import com.portfolio.worksystem.model.McpToolCall;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** [MCP] AI 도구 호출 감사 기록. 도구 처리가 실패해 롤백돼도 기록은 남도록 별도 트랜잭션으로 저장한다. */
@Service
@RequiredArgsConstructor
public class McpAuditService {
    private final McpMapper mcpMapper;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(McpCaller caller, String toolName, boolean writeAction, String argumentsJson,
                       String outcome, String message) {
        McpToolCall call = new McpToolCall();
        call.setUserId(caller.userId());
        call.setTokenId(caller.tokenId());
        call.setToolName(toolName);
        call.setWriteAction(writeAction);
        call.setArgumentsJson(cut(argumentsJson, 1000));
        call.setOutcome(outcome);
        call.setMessage(cut(message, 500));
        mcpMapper.insertToolCall(call);
    }

    @Transactional(readOnly = true)
    public List<McpToolCall> recent(Long userId, int limit) {
        return mcpMapper.findRecentToolCalls(userId, Math.max(1, Math.min(limit, 100)));
    }

    private static String cut(String value, int max) {
        if (value == null) return null;
        return value.length() > max ? value.substring(0, max - 1) + "…" : value;
    }
}
