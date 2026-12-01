package com.portfolio.worksystem.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.portfolio.worksystem.mapper.McpMapper;
import com.portfolio.worksystem.model.McpAccessToken;
import jakarta.servlet.FilterChain;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 토큰 인증 필터, 토큰 발급/조회, 호출 제한. */
class McpAccessGuardTest {

    @Test
    void requestWithoutBearerTokenGets401AndNeverReachesMcpServer() throws Exception {
        McpTokenService tokens = mock(McpTokenService.class);
        when(tokens.authenticate(any())).thenReturn(Optional.empty());
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse response = new MockHttpServletResponse();

        new McpBearerTokenFilter(tokens, new McpRateLimiter()).doFilter(new MockHttpServletRequest("POST", "/mcp"), response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).startsWith("Bearer");
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void validTokenPassesCallerToMcpLayer() throws Exception {
        McpTokenService tokens = mock(McpTokenService.class);
        McpCaller caller = new McpCaller(1L, 2L);
        when(tokens.authenticate("whk_valid")).thenReturn(Optional.of(caller));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("Authorization", "Bearer whk_valid");
        FilterChain chain = mock(FilterChain.class);

        new McpBearerTokenFilter(tokens, new McpRateLimiter()).doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(request.getAttribute(McpCaller.REQUEST_ATTRIBUTE)).isEqualTo(caller);
        verify(chain).doFilter(any(), any());
    }

    @Test
    void rateLimitStopsBurstPerToken() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-01T00:00:10Z"), ZoneOffset.UTC);
        McpRateLimiter limiter = new McpRateLimiter(fixed);
        for (int i = 0; i < McpRateLimiter.PER_MINUTE; i++) {
            assertThat(limiter.tryAcquire(1L)).isTrue();
        }
        assertThat(limiter.tryAcquire(1L)).isFalse();
        assertThat(limiter.tryAcquire(2L)).as("다른 토큰은 영향 없음").isTrue();
    }

    @Test
    void issuedTokenIsStoredOnlyAsHashAndExpiresIn24Hours() {
        McpMapper mapper = mock(McpMapper.class);
        McpTokenService service = new McpTokenService(mapper);
        var captor = org.mockito.ArgumentCaptor.forClass(McpAccessToken.class);

        McpTokenService.IssuedToken issued = service.issue(5L, "Claude Code");

        verify(mapper).insertToken(captor.capture());
        McpAccessToken saved = captor.getValue();
        assertThat(issued.rawToken()).startsWith("whk_").hasSizeGreaterThan(40);
        assertThat(saved.getTokenHash()).isEqualTo(McpTokenService.hash(issued.rawToken())).doesNotContain(issued.rawToken());
        assertThat(java.time.Duration.between(service.now(), saved.getExpiresAt()).toHours()).isBetween(23L, 24L);
    }

    @Test
    void malformedTokenIsRejectedWithoutDatabaseLookup() {
        McpMapper mapper = mock(McpMapper.class);
        McpTokenService service = new McpTokenService(mapper);

        assertThat(service.authenticate("not-a-workhub-token")).isEmpty();
        assertThat(service.authenticate(null)).isEmpty();
        verify(mapper, never()).findActiveToken(anyString(), any());
    }
}
