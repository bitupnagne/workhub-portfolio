package com.portfolio.worksystem.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * [MCP] /mcp 요청의 Bearer 토큰을 확인한다. 세션, 쿠키, CSRF 와 무관한 무상태 인증.
 * 통과하면 호출 주체를 요청 속성에 담아 MCP 전송 계층(contextExtractor)으로 넘긴다.
 */
public class McpBearerTokenFilter extends OncePerRequestFilter {
    static final long MAX_REQUEST_BYTES = 64 * 1024;
    private final McpTokenService tokenService;
    private final McpRateLimiter rateLimiter;

    public McpBearerTokenFilter(McpTokenService tokenService, McpRateLimiter rateLimiter) {
        this.tokenService = tokenService;
        this.rateLimiter = rateLimiter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) {
            write(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "요청 본문은 64KB 이하여야 합니다.");
            return;
        }
        String header = request.getHeader("Authorization");
        String raw = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7).strip() : null;
        Optional<McpCaller> caller = tokenService.authenticate(raw);
        if (caller.isEmpty()) {
            response.setHeader("WWW-Authenticate", "Bearer realm=\"workhub-mcp\"");
            write(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "WorkHub에 로그인해 'AI 연결(MCP)' 화면에서 발급한 토큰을 Authorization: Bearer 헤더로 보내 주세요.");
            return;
        }
        if (!rateLimiter.tryAcquire(caller.get().tokenId())) {
            response.setHeader("Retry-After", "60");
            write(response, 429, "호출 한도를 넘었습니다(토큰당 분당 " + McpRateLimiter.PER_MINUTE
                    + "회, 하루 " + McpRateLimiter.PER_DAY + "회). 잠시 후 다시 시도하세요.");
            return;
        }
        request.setAttribute(McpCaller.REQUEST_ATTRIBUTE, caller.get());
        chain.doFilter(request, response);
    }

    private static void write(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        String escaped = message.replace("\\", "\\\\").replace("\"", "\\\"");
        response.getWriter().write("{\"error\":\"" + escaped + "\"}");
    }
}
