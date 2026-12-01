package com.portfolio.worksystem.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Map;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * [MCP] WorkHub MCP 서버 (Streamable HTTP, 무상태).
 *
 * <p>POST /mcp 한 곳으로 JSON-RPC 요청을 받는다. 세션을 만들지 않으므로 서버를 여러 대로 늘려도 그대로 동작한다.
 * 인증은 웹 로그인 세션과 분리된 전용 보안 체인(Bearer 토큰)에서 처리한다.
 */
@Configuration
public class McpServerConfig {
    static final String ENDPOINT = "/mcp";

    static final String INSTRUCTIONS = """
            WorkHub 사내 업무 시스템(인사, 근태, 휴가, 결재)의 도구입니다.
            - 모든 도구는 토큰을 발급한 사용자의 권한으로 동작합니다. 먼저 get_my_profile 로 누구인지 확인하세요.
            - 휴가 신청(request_leave)은 즉시 확정되지 않고 결재 대기 문서가 됩니다. 결재 승인은 사람이 WorkHub 화면에서 합니다.
            - 실행 전에는 사용자에게 날짜, 휴가 종류, 사유를 확인받으세요. 잘못 신청했다면 withdraw_leave_request 로 회수합니다.
            - 이 시스템의 데이터는 포트폴리오용 가상 데이터입니다.
            """;

    @Bean
    McpJsonMapper mcpJsonMapper() {
        return new JacksonMcpJsonMapper(JsonMapper.builder().build());
    }

    @Bean
    HttpServletStatelessServerTransport mcpTransport(McpJsonMapper mcpJsonMapper) {
        return HttpServletStatelessServerTransport.builder()
                .jsonMapper(mcpJsonMapper)
                .messageEndpoint(ENDPOINT)
                .contextExtractor(request -> {
                    Object caller = request.getAttribute(McpCaller.REQUEST_ATTRIBUTE);
                    return caller == null ? McpTransportContext.EMPTY
                            : McpTransportContext.create(Map.of(McpCaller.CONTEXT_KEY, caller));
                })
                .maxRequestSize(64 * 1024)
                .build();
    }

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> mcpServlet(HttpServletStatelessServerTransport transport) {
        ServletRegistrationBean<HttpServletStatelessServerTransport> bean = new ServletRegistrationBean<>(transport, ENDPOINT);
        bean.setName("workhubMcp");
        bean.setAsyncSupported(true);
        return bean;
    }

    @Bean(destroyMethod = "close")
    McpStatelessSyncServer workhubMcpServer(HttpServletStatelessServerTransport transport, McpJsonMapper mcpJsonMapper,
                                            WorkHubMcpTools tools) {
        return McpServer.sync(transport)
                .serverInfo("workhub", "1.0.0")
                .instructions(INSTRUCTIONS)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .jsonMapper(mcpJsonMapper)
                .tools(tools.specifications(mcpJsonMapper))
                .immediateExecution(true)
                .build();
    }

    /** /mcp 전용 보안 체인: 세션, CSRF, 폼 로그인을 쓰지 않고 Bearer 토큰만 본다. 웹 체인보다 먼저 판단한다. */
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
