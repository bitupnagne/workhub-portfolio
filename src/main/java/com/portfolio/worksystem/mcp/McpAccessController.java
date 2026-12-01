package com.portfolio.worksystem.mcp;

import com.portfolio.worksystem.security.CustomUserDetails;
import com.portfolio.worksystem.service.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/** [MCP] 로그인한 사용자가 AI 클라이언트용 토큰을 발급, 폐기하고 AI 호출 기록을 확인하는 화면. */
@Controller
@RequiredArgsConstructor
public class McpAccessController {
    private final McpTokenService tokenService;
    private final McpAuditService auditService;
    private final WorkHubMcpTools tools;
    private final io.modelcontextprotocol.json.McpJsonMapper mcpJsonMapper;
    private final com.portfolio.worksystem.service.OrganizationService organizationService;

    @GetMapping("/mcp-access")
    public String page(@AuthenticationPrincipal CustomUserDetails user, Model model) {
        // 사이드바, 상단바 공통 값 (마이페이지와 동일)
        model.addAttribute("currentUser", user);
        model.addAttribute("reportAdminTeam", organizationService.getReportAdminTeam());
        model.addAttribute("canManageWeeklyReport", organizationService.canManageWeeklyReport(user));
        model.addAttribute("canManageOrganization", organizationService.canManageOrganization(user));
        model.addAttribute("title", "AI 연결 (MCP)");
        model.addAttribute("active", "mcpAccess");
        model.addAttribute("mcpUrl", ServletUriComponentsBuilder.fromCurrentContextPath().path(McpServerConfig.ENDPOINT).toUriString());
        model.addAttribute("tokens", tokenService.tokens(user.getUserId()));
        model.addAttribute("calls", auditService.recent(user.getUserId(), 30));
        model.addAttribute("toolList", tools.specifications(mcpJsonMapper).stream().map(s -> s.tool()).toList());
        model.addAttribute("now", tokenService.now());
        return "account/mcp-access";
    }

    @PostMapping("/mcp-access/tokens")
    public String issue(@AuthenticationPrincipal CustomUserDetails user,
                        @RequestParam(name = "label", required = false) String label,
                        RedirectAttributes redirect) {
        try {
            McpTokenService.IssuedToken issued = tokenService.issue(user.getUserId(), label);
            redirect.addFlashAttribute("issuedToken", issued.rawToken());
            redirect.addFlashAttribute("message", "토큰을 발급했습니다. 이 화면을 벗어나면 다시 볼 수 없으니 지금 복사하세요.");
        } catch (BusinessException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/mcp-access";
    }

    @PostMapping("/mcp-access/tokens/{id}/revoke")
    public String revoke(@AuthenticationPrincipal CustomUserDetails user, @PathVariable("id") Long id,
                         RedirectAttributes redirect) {
        try {
            tokenService.revoke(user.getUserId(), id);
            redirect.addFlashAttribute("message", "토큰을 폐기했습니다. 이 토큰을 쓰던 AI 연결은 즉시 끊깁니다.");
        } catch (BusinessException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/mcp-access";
    }
}
