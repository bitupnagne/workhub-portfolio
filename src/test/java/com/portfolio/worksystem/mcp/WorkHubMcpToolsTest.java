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
import io.modelcontextprotocol.spec.McpSchema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Spring AI {@code @McpTool} 메서드의 권한, 쓰기 제한, 감사 기록 규칙. */
@SuppressWarnings("unchecked")
class WorkHubMcpToolsTest {
    private static final long USER_ID = 7L;
    private final McpCaller caller = new McpCaller(USER_ID, 99L);
    private final McpTransportContext context = McpTransportContext.create(Map.of(McpCaller.CONTEXT_KEY, caller));

    private HrService hrService;
    private ApprovalService approvalService;
    private UserMapper userMapper;
    private HrMapper hrMapper;
    private McpAuditService audit;
    private WorkHubMcpTools tools;

    @BeforeEach
    void setUp() {
        hrService = mock(HrService.class);
        approvalService = mock(ApprovalService.class);
        userMapper = mock(UserMapper.class);
        hrMapper = mock(HrMapper.class);
        audit = mock(McpAuditService.class);
        tools = new WorkHubMcpTools(hrService, approvalService, userMapper, hrMapper, audit);
        UserAccount user = new UserAccount();
        user.setId(USER_ID);
        user.setUsername("member");
        user.setName("구성원");
        user.setActive(true);
        when(userMapper.findById(USER_ID)).thenReturn(user);
        when(userMapper.findRolesByUserId(USER_ID)).thenReturn(List.of("ROLE_USER"));
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    @Test
    void approvalAndDestructiveToolsAreNotExposed() {
        List<WorkHubMcpTools.ToolInfo> infos = WorkHubMcpTools.toolInfos();
        assertThat(infos).hasSize(9);
        assertThat(infos).extracting(WorkHubMcpTools.ToolInfo::name)
                .noneMatch(name -> name.contains("approve") || name.contains("reject") || name.contains("delete"));
        assertThat(infos).filteredOn(i -> !i.readOnly()).extracting(WorkHubMcpTools.ToolInfo::name)
                .containsExactlyInAnyOrder("request_leave", "withdraw_leave_request");
    }

    @Test
    void callWithoutAuthenticatedCallerIsRejectedBeforeTouchingServices() {
        assertThat(tools.getMyProfile(McpTransportContext.EMPTY).isError()).isTrue();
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

        McpSchema.CallToolResult result = tools.requestLeave(context, "ANNUAL", "2026-12-11", "2026-12-11", "개인 일정");

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).contains("\"requestId\":501").contains("\"status\":\"PENDING\"");
        ArgumentCaptor<LeaveRequestForm> form = ArgumentCaptor.forClass(LeaveRequestForm.class);
        verify(hrService).requestLeave(any(CustomUserDetails.class), form.capture());
        assertThat(form.getValue().reason()).isEqualTo("[AI 요청] 개인 일정");
        verify(audit).record(eq(caller), eq("request_leave"), eq(true), anyString(), eq("OK"), eq("requestId=501, status=PENDING"));
    }

    @Test
    void businessRuleRejectionIsReturnedToAiAndAuditedAsDenied() {
        doThrow(new BusinessException("잔여 연차가 부족합니다."))
                .when(hrService).requestLeave(any(CustomUserDetails.class), any(LeaveRequestForm.class));

        McpSchema.CallToolResult result = tools.requestLeave(context, "ANNUAL", "2026-12-11", "2026-12-11", null);
        assertThat(result.isError()).isTrue();
        assertThat(text(result)).isEqualTo("잔여 연차가 부족합니다.");
        verify(audit).record(eq(caller), eq("request_leave"), eq(true), anyString(), eq("DENIED"), eq("잔여 연차가 부족합니다."));
    }

    @Test
    void unexpectedErrorIsHiddenBehindGenericMessage() {
        when(hrService.leaveBalance(any(), any())).thenThrow(new IllegalArgumentException("SQL detail"));

        McpSchema.CallToolResult result = tools.getLeaveBalance(context, null);
        assertThat(result.isError()).isTrue();
        assertThat(text(result)).isEqualTo(WorkHubMcpTools.GENERIC_ERROR).doesNotContain("SQL");
        verify(audit).record(eq(caller), eq("get_leave_balance"), eq(false), anyString(), eq("ERROR"), eq("IllegalArgumentException"));
    }

    @Test
    void invalidDateIsRejectedWithoutCreatingRequest() {
        assertThat(tools.requestLeave(context, "ANNUAL", "다음주 금요일", "2026-12-11", null).isError()).isTrue();
        verify(hrService, never()).requestLeave(any(CustomUserDetails.class), any(LeaveRequestForm.class));
    }

    @Test
    void aiCannotWithdrawSomeoneElsesLeaveEvenWithHrRole() {
        when(userMapper.findRolesByUserId(USER_ID)).thenReturn(List.of("ROLE_USER", "ROLE_HR_ADMIN"));
        LeaveRequest other = new LeaveRequest();
        other.setId(800L);
        other.setUserId(12345L);
        when(hrMapper.findLeaveRequest(800L)).thenReturn(other);

        assertThat(tools.withdrawLeaveRequest(context, 800L).isError()).isTrue();
        verify(hrService, never()).cancelLeave(any(), any());
        verify(audit).record(eq(caller), eq("withdraw_leave_request"), eq(true), anyString(), eq("DENIED"), anyString());
    }

    @Test
    void teamLeaveWithoutManagementScopeReturnsNothing() {
        when(hrService.canViewMemberHrOverview(any())).thenReturn(false);

        McpSchema.CallToolResult result = tools.listTeamLeave(context, null, null, null);

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).contains("\"items\":[]");
        verify(hrService, never()).memberLeaveRequests(any(), any());
    }

    @Test
    void readToolIsAuditedWithoutResultPayload() {
        tools.listMyLeaveRequests(context, 2026);

        verify(hrService).ownLeaveRequests(USER_ID, 2026);
        verify(audit).record(eq(caller), eq("list_my_leave_requests"), anyBoolean(), anyString(), eq("OK"), isNull());
    }

    @Test
    void inactiveAccountCannotUseExistingToken() {
        UserAccount disabled = new UserAccount();
        disabled.setId(USER_ID);
        disabled.setActive(false);
        when(userMapper.findById(USER_ID)).thenReturn(disabled);

        assertThat(tools.getLeaveBalance(context, null).isError()).isTrue();
        verify(hrService, never()).leaveBalance(any(), any());
    }
}
