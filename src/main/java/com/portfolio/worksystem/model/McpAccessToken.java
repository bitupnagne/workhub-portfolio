package com.portfolio.worksystem.model;

import java.time.LocalDateTime;
import lombok.Data;

/** [MCP] 외부 AI 클라이언트 접속 토큰. 원문은 발급 순간 한 번만 보여 주고 해시만 저장한다. */
@Data
public class McpAccessToken {
    private Long id;
    private Long userId;
    private String tokenHash;
    /** 목록에서 어떤 토큰인지 구분하기 위한 앞부분(예: whk_ab12cd). 비밀값이 아니다. */
    private String tokenPrefix;
    private String label;
    private LocalDateTime createdAt;
    private LocalDateTime lastUsedAt;
    private LocalDateTime expiresAt;
    private LocalDateTime revokedAt;

    public boolean isActive(LocalDateTime now) {
        return revokedAt == null && expiresAt != null && expiresAt.isAfter(now);
    }
}
