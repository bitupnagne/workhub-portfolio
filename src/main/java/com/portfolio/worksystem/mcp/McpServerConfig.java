package com.portfolio.worksystem.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import java.util.Map;
import org.springframework.ai.mcp.customizer.McpServerCustomizer;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * [MCP] WorkHub MCP 서버 구성 (Spring AI MCP Server, WebMVC, 무상태 Streamable HTTP).
 *
 * <p>서버 자체(엔드포인트 POST /mcp, 도구 등록, JSON-RPC 처리)는 Spring AI 자동 구성이 만든다.
 * 설정은 application.properties 의 {@code spring.ai.mcp.server.*} 에 있다. 여기서는 두 가지만 더한다.
 * <ol>
 *   <li>/mcp 전용 보안 체인: 세션, CSRF, 폼 로그인을 쓰지 않고 Bearer 토큰만 본다. 웹 체인보다 먼저 판단한다.</li>
 *   <li>전송 계층 커스터마이저: 필터가 확인한 호출 주체를 MCP 요청 컨텍스트로 넘겨 {@code @McpTool} 메서드가 받게 한다.</li>
 * </ol>
 */
@Configuration
public class McpServerConfig {
    static final String ENDPOINT = "/mcp";

    @Bean
    McpServerCustomizer<WebMvcStatelessServerTransport.Builder> workhubMcpCallerContext() {
        return builder -> builder.contextExtractor(request -> {
            Object caller = request.servletRequest().getAttribute(McpCaller.REQUEST_ATTRIBUTE);
            return caller == null ? McpTransportContext.EMPTY
                    : McpTransportContext.create(Map.of(McpCaller.CONTEXT_KEY, caller));
        });
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain mcpSecurityFilterChain(HttpSecurity http, McpTokenService tokenService,
                                               McpRateLimiter rateLimiter) throws Exception {
        http.securityMatcher(ENDPOINT, ENDPOINT + "/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .logout(logout -> logout.disable())
                .addFilterBefore(new McpBearerTokenFilter(tokenService, rateLimiter), UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
