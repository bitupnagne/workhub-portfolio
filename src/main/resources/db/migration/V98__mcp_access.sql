-- [MCP] 외부 AI 클라이언트(Claude 등)가 WorkHub 기능을 도구로 호출할 때 쓰는 접속 토큰과 호출 기록.
-- 토큰 원문은 저장하지 않고 SHA-256 해시만 보관한다. 호출 기록은 "AI가 무엇을 했는지"를 사람이 확인하는 감사 원장이다.
CREATE TABLE mcp_access_tokens (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    token_hash CHAR(64) NOT NULL,
    token_prefix VARCHAR(16) NOT NULL,
    label VARCHAR(60) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_used_at DATETIME NULL,
    expires_at DATETIME NOT NULL,
    revoked_at DATETIME NULL,
    UNIQUE KEY uk_mcp_access_tokens_hash (token_hash),
    KEY idx_mcp_access_tokens_user (user_id),
    CONSTRAINT fk_mcp_access_tokens_user FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE TABLE mcp_tool_calls (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    token_id BIGINT NULL,
    tool_name VARCHAR(60) NOT NULL,
    write_action TINYINT(1) NOT NULL DEFAULT 0,
    arguments_json VARCHAR(1000) NULL,
    outcome VARCHAR(20) NOT NULL,
    message VARCHAR(500) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_mcp_tool_calls_user_time (user_id, created_at),
    CONSTRAINT fk_mcp_tool_calls_user FOREIGN KEY (user_id) REFERENCES users(id)
);
