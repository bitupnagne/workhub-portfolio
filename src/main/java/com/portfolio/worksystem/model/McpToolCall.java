package com.portfolio.worksystem.model;

import java.time.LocalDateTime;
import lombok.Data;

/** [MCP] AI 도구 호출 한 건. 성공/거절/오류를 모두 남긴다. */
@Data
public class McpToolCall {
    private Long id;
    private Long userId;
    private Long tokenId;
    private String toolName;
    private Boolean writeAction;
    private String argumentsJson;
    /** OK, DENIED, ERROR */
    private String outcome;
    private String message;
    private LocalDateTime createdAt;
}
