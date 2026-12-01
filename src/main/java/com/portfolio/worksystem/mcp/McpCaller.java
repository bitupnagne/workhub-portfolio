package com.portfolio.worksystem.mcp;

/** [MCP] 인증 필터가 확인한 호출 주체. 도구는 이 사용자의 권한 범위 안에서만 동작한다. */
public record McpCaller(Long userId, Long tokenId) {
    public static final String REQUEST_ATTRIBUTE = McpCaller.class.getName();
    public static final String CONTEXT_KEY = "workhub.mcp.caller";
}
