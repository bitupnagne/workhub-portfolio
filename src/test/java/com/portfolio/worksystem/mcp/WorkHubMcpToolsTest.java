package com.portfolio.worksystem.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.portfolio.worksystem.dto.LeaveRequestForm;
import com.portfolio.worksystem.mapper.HrMapper;
import com.portfolio.worksystem.mapper.UserMapper;
import com.portfolio.worksystem.model.ApprovalDocumentType;
import com.portfolio.worksystem.model.LeaveRequest;
import com.portfolio.worksystem.model.LeaveStatus;
import com.portfolio.worksystem.model.UserAccount;
import com.portfolio.worksystem.security.CustomUserDetails;
import com.portfolio.worksystem.service.ApprovalService;
import com.portfolio.worksystem.service.BusinessException;
import com.portfolio.worksystem.service.HrService;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

class WorkHubMcpToolsTest {
    private static final long USER_ID = 7L;
    private final McpJsonMapper json = new JacksonMcpJsonMapper(JsonMapper.builder().build());
    private final McpCaller caller = new McpCaller(USER_ID, 99L);

    private HrService hrService;
    private ApprovalService approvalService;
    private UserMapper userMapper;
    private HrMapper hrMapper;
    private McpAuditService audit;
    private WorkHubMcpTools tools;
    private Map<String, SyncToolSpecification> byName;

    @BeforeEach
    void setUp() {
        hrService = mock(HrService.class);
        approvalService = mock(ApprovalService.class);
        userMapper = mock(UserMapper.class);
        hrMapper = mock(HrMapper.class);
        audit = mock(McpAuditService.class);
        tools = new WorkHubMcpTools(hrService, approvalService, userMapper, hrMapper, audit);
        byName = new java.util.HashMap<>();
        tools.specifications(json).forEach(s -> byName.put(s.tool().name(), s));

        UserAccount user = new UserAccount();
        user.setId(USER_ID);
        user.setUsername("member");
        user.setName("구성원");
        user.setActive(true);
        when(userMapper.findById(USER_ID)).thenReturn(user);
        when(userMapper.findRolesByUserId(USER_ID)).thenReturn(List.of("ROLE_USER"));
    }

    private McpSchema.CallToolResult call(String tool, Map<String, Object> args, McpTransportContext context) {
        return byName.get(tool).callHandler().apply(context, new McpSchema.CallToolRequest(tool, args));
    }

    private McpSchema.CallToolResult call(String tool, Map<String, Object> args) {
        return call(tool, args, McpTransportContext.create(Map.of(McpCaller.CONTEXT_KEY, caller)));
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    @Test
    void approvalAndDestructiveToolsAreNotExposed() {
        assertThat(byName.keySet()).noneMatch(name -> name.contains("approve") || name.contains("reject") || name.contains("delete"));
        assertThat(byName.get("request_leave").tool().annotations().readOnlyHint()).isFalse();
        assertThat(byName.get("withdraw_leave_request").tool().annotations().readOnlyHint()).isFalse();
        assertThat(byName.get("get_leave_balance").tool().annotations().readOnlyHint()).isTrue();
    }

    @Test
    void callWithoutAuthenticatedCallerIsRejectedBeforeTouchingServices() {
        McpSchema.CallToolResult result = call("get_my_profile", Map.of(), McpTransportContext.EMPTY);

        assertThat(result.isError()).isTrue();
        verifyNoInteractions(hrService, approvalService, userMapper, audit);
    }

    @Test
    void requestLeaveGoesThroughApprovalAndIsTaggedAndAudited() {
        LeaveRequest created = new LeaveRequest();
        created.setId(501L);
        created.setUserId(USER_ID);
        created.setType("ANNUAL");
        created.setStartDate(LocalDate.of(2026, 12, 11));
        created.setEndDate(LocalDate.of(2026, 12, 11));
        created.setDays(BigDecimal.ONE);
        created.setStatus(LeaveStatus.PENDING);
        when(hrService.ownLeaveRequests(USER_ID, 2026)).thenReturn(List.of(created));
        when(approvalService.steps(ApprovalDocumentType.LEAVE, 501L)).thenReturn(List.of());

        McpSchema.CallToolResult result = call("request_leave",
                Map.of("type", "ANNUAL", "startDate", "2026-12-11", "endDate", "2026-12-11", "reason", "개인 일정"));

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).contains("\"requestId\":501").contains("PENDING");
        ArgumentCaptor<LeaveRequestForm> form = ArgumentCaptor.forClass(LeaveRequestForm.class);
        verify(hrService).requestLeave(any(CustomUserDetails.class), form.capture());
        assertThat(form.getValue().reason()).isEqualTo("[AI 요청] 개인 일정");
        verify(audit).record(eq(caller), eq("request_leave"), eq(true), anyString(), eq("OK"), eq("requestId=501, status=PENDING"));
    }

    @Test
    void businessRuleRejectionIsReturnedToAiAndAuditedAsDenied() {
        doThrow(new BusinessException("잔여 연차가 부족합니다."))
                .when(hrService).requestLeave(any(CustomUserDetails.class), any(LeaveRequestForm.class));

        McpSchema.CallToolResult result = call("request_leave",
                Map.of("type", "ANNUAL", "startDate", "2026-12-11", "endDate", "2026-12-11"));

        assertThat(result.isError()).isTrue();
        assertThat(text(result)).isEqualTo("잔여 연차가 부족합니다.");
        verify(audit).record(eq(caller), eq("request_leave"), eq(true), anyString(), eq("DENIED"), eq("잔여 연차가 부족합니다."));
    }

    @Test
    void invalidDateIsRejectedWithoutCreatingRequest() {
        McpSchema.CallToolResult result = call("request_leave",
                Map.of("type", "ANNUAL", "startDate", "다음주 금요일", "endDate", "2026-12-11"));

        assertThat(result.isError()).isTrue();
        verify(hrService, never()).requestLeave(any(CustomUserDetails.class), any(LeaveRequestForm.class));
    }

    @Test
    void aiCannotWithdrawSomeoneElsesLeaveEvenWithHrRole() {
        when(userMapper.findRolesByUserId(USER_ID)).thenReturn(List.of("ROLE_USER", "ROLE_HR_ADMIN"));
        LeaveRequest other = new LeaveRequest();
        other.setId(800L);
        other.setUserId(12345L);
        when(hrMapper.findLeaveRequest(800L)).thenReturn(other);

        McpSchema.CallToolResult result = call("withdraw_leave_request", Map.of("requestId", 800));

        assertThat(result.isError()).isTrue();
        verify(hrService, never()).cancelLeave(any(), any());
        verify(audit).record(eq(caller), eq("withdraw_leave_request"), eq(true), anyString(), eq("DENIED"), anyString());
    }

    @Test
    void teamLeaveWithoutManagementScopeReturnsNothing() {
        when(hrService.canViewMemberHrOverview(any())).thenReturn(false);

        McpSchema.CallToolResult result = call("list_team_leave", Map.of());

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).contains("\"items\":[]");
        verify(hrService, never()).memberLeaveRequests(any(), any());
    }

    @Test
    void readToolIsAuditedWithoutResultPayload() {
        call("list_my_leave_requests", Map.of("year", 2026));

        verify(hrService).ownLeaveRequests(USER_ID, 2026);
        verify(audit).record(eq(caller), eq("list_my_leave_requests"), anyBoolean(), anyString(), eq("OK"), isNull());
    }

    @Test
    void inactiveAccountCannotUseExistingToken() {
        UserAccount disabled = new UserAccount();
        disabled.setId(USER_ID);
        disabled.setActive(false);
        when(userMapper.findById(USER_ID)).thenReturn(disabled);

        McpSchema.CallToolResult result = call("get_leave_balance", Map.of());

        assertThat(result.isError()).isTrue();
        verify(hrService, never()).leaveBalance(any(), any());
    }
}
