package com.portfolio.worksystem.mcp;

import com.portfolio.worksystem.mapper.McpMapper;
import com.portfolio.worksystem.model.McpAccessToken;
import com.portfolio.worksystem.service.BusinessException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * [MCP] 외부 AI 클라이언트용 접속 토큰.
 *
 * <p>로그인한 사용자가 직접 발급하고, 토큰은 그 사용자의 권한을 그대로 따른다(권한 상승 없음).
 * 원문은 발급 응답에서 한 번만 보여 주고 DB에는 SHA-256 해시만 저장한다. 유효기간은 짧게(24시간) 둔다.
 */
@Service
@RequiredArgsConstructor
public class McpTokenService {
    static final ZoneId SERVICE_ZONE = ZoneId.of("Asia/Seoul");
    static final String TOKEN_PREFIX = "whk_";
    static final Duration TTL = Duration.ofHours(24);
    static final int MAX_ACTIVE_TOKENS = 20; // 공개 데모는 여러 방문자가 같은 데모 계정을 함께 쓴다
    private static final SecureRandom RANDOM = new SecureRandom();

    private final McpMapper mcpMapper;

    public record IssuedToken(McpAccessToken token, String rawToken) {}

    @Transactional
    public IssuedToken issue(Long userId, String label) {
        LocalDateTime now = now();
        if (mcpMapper.countActiveTokens(userId, now) >= MAX_ACTIVE_TOKENS) {
            throw new BusinessException("사용 중인 토큰은 최대 " + MAX_ACTIVE_TOKENS + "개입니다. 쓰지 않는 토큰을 먼저 폐기하세요.");
        }
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String raw = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        McpAccessToken token = new McpAccessToken();
        token.setUserId(userId);
        token.setTokenHash(hash(raw));
        token.setTokenPrefix(raw.substring(0, 10));
        token.setLabel(normalizeLabel(label));
        token.setExpiresAt(now.plus(TTL));
        mcpMapper.insertToken(token);
        return new IssuedToken(token, raw);
    }

    /** 토큰 원문 → 호출 주체. 만료/폐기/형식 오류는 빈 결과. */
    @Transactional
    public Optional<McpCaller> authenticate(String rawToken) {
        if (rawToken == null || !rawToken.startsWith(TOKEN_PREFIX) || rawToken.length() > 100) {
            return Optional.empty();
        }
        LocalDateTime now = now();
        McpAccessToken token = mcpMapper.findActiveToken(hash(rawToken), now);
        if (token == null) {
            return Optional.empty();
        }
        mcpMapper.markTokenUsed(token.getId(), now);
        return Optional.of(new McpCaller(token.getUserId(), token.getId()));
    }

    @Transactional(readOnly = true)
    public List<McpAccessToken> tokens(Long userId) {
        return mcpMapper.findTokensByUser(userId);
    }

    @Transactional
    public void revoke(Long userId, Long tokenId) {
        if (mcpMapper.revokeToken(tokenId, userId, now()) == 0) {
            throw new BusinessException("폐기할 수 있는 토큰이 아닙니다.");
        }
    }

    LocalDateTime now() {
        return LocalDateTime.now(SERVICE_ZONE);
    }

    private static String normalizeLabel(String label) {
        String value = label == null ? "" : label.strip();
        if (value.isEmpty()) {
            return "AI 클라이언트";
        }
        return value.length() > 60 ? value.substring(0, 60) : value;
    }

    static String hash(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(rawToken.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("토큰 해시에 실패했습니다.", e);
        }
    }
}
