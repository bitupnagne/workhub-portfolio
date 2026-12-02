package com.portfolio.worksystem.mcp;

import com.portfolio.worksystem.dto.LeaveRequestForm;
import com.portfolio.worksystem.mapper.HrMapper;
import com.portfolio.worksystem.mapper.UserMapper;
import com.portfolio.worksystem.model.ApprovalDocumentType;
import com.portfolio.worksystem.model.ApprovalInboxItem;
import com.portfolio.worksystem.model.ApprovalStep;
import com.portfolio.worksystem.model.LeaveBalance;
import com.portfolio.worksystem.model.LeaveRequest;
import com.portfolio.worksystem.model.LeaveTypeDef;
import com.portfolio.worksystem.model.McpToolCall;
import com.portfolio.worksystem.model.UserAccount;
import com.portfolio.worksystem.security.CustomUserDetails;
import com.portfolio.worksystem.service.ApprovalService;
import com.portfolio.worksystem.service.BusinessException;
import com.portfolio.worksystem.service.HrService;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * [MCP] WorkHub 기능을 AI 도구로 노출한다 (Spring AI MCP Server, {@code @McpTool}).
 *
 * <p>Spring AI 가 이 클래스의 {@code @McpTool} 메서드를 찾아 도구 목록(tools/list)과 입력 JSON Schema 를 만들고,
 * tools/call 요청을 메서드 호출로 연결한다. 메서드는 {@link CallToolResult} 를 직접 돌려줘 성공(JSON 텍스트)과
 * 실패(isError, 사람이 읽을 사유 한 줄)를 명확히 구분한다.
 *
 * <p>설계 원칙
 * <ul>
 *   <li>도구는 토큰 주인의 권한 범위 안에서만 동작한다. 화면과 같은 서비스 메서드를 그대로 호출해 권한 검사를 공유한다.</li>
 *   <li>쓰기 도구는 "결재 요청"까지만 한다. 승인, 반려, 인사 변경, 삭제 도구는 일부러 만들지 않는다.</li>
 *   <li>AI 가 만든 신청서는 사유 앞에 [AI 요청] 표시를 붙여 결재자가 알아볼 수 있게 한다.</li>
 *   <li>모든 호출은 성공, 거절, 오류와 관계없이 mcp_tool_calls 에 남는다.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkHubMcpTools {
    static final String AI_REASON_PREFIX = "[AI 요청] ";
    static final String GENERIC_ERROR = "처리 중 오류가 발생했습니다. 입력값을 확인하고 다시 시도하세요.";
    private static final int MAX_ROWS = 50;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HrService hrService;
    private final ApprovalService approvalService;
    private final UserMapper userMapper;
    private final HrMapper hrMapper;
    private final McpAuditService auditService;

    /** 화면(AI 연결 페이지)에 보여 줄 도구 요약. 어노테이션에서 읽어 목록과 실제 도구가 어긋나지 않게 한다. */
    public record ToolInfo(String name, String description, boolean readOnly) {}

    public static List<ToolInfo> toolInfos() {
        return Arrays.stream(WorkHubMcpTools.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(McpTool.class))
                .map(m -> m.getAnnotation(McpTool.class))
                .map(t -> new ToolInfo(t.name(), t.description(), t.annotations().readOnlyHint()))
                .sorted(Comparator.comparing(ToolInfo::readOnly).reversed().thenComparing(ToolInfo::name))
                .toList();
    }

    /* ── 조회 도구 ───────────────────────────────── */

    @McpTool(name = "get_my_profile", title = "내 정보 조회",
            description = "토큰 주인(현재 사용자)의 이름, 소속 팀, 직급, 역할과 조회 가능한 인사 범위를 돌려준다. 다른 도구를 쓰기 전에 누구로 접속했는지 확인할 때 쓴다.",
            annotations = @McpAnnotations(title = "내 정보 조회", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult getMyProfile(McpTransportContext context) {
        return run(context, "get_my_profile", false, Map.of(), user -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("userId", user.getUserId());
            out.put("name", user.getName());
            out.put("team", user.getTeamName());
            out.put("grade", user.getGradeName());
            out.put("jobTitle", user.getJobTitle());
            out.put("roles", user.getAuthorities().stream().map(Object::toString).toList());
            out.put("memberScope", hrService.canViewMemberHrOverview(user) ? hrService.memberHrScopeLabel(user) : "본인만");
            out.put("note", "이 토큰은 위 사용자의 권한을 그대로 따릅니다. 승인/반려는 AI 도구로 제공되지 않습니다.");
            return out;
        });
    }

    @McpTool(name = "get_leave_balance", title = "연차 잔여 조회",
            description = "현재 사용자의 연도별 연차 부여, 사용, 조정, 잔여 일수를 조회한다.",
            annotations = @McpAnnotations(title = "연차 잔여 조회", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult getLeaveBalance(McpTransportContext context,
                                  @McpToolParam(description = "조회 연도. 생략하면 올해", required = false) Integer year) {
        return run(context, "get_leave_balance", false, args("year", year), user -> {
            LeaveBalance balance = hrService.leaveBalance(user, validYear(year));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("year", balance.getBalanceYear());
            out.put("totalDays", balance.getTotalDays());
            out.put("usedDays", balance.getUsedDays());
            out.put("adjustedDays", balance.getAdjustedDays());
            out.put("remainingDays", balance.getRemainingDays());
            out.put("note", "승인 대기 중인 신청도 사용 일수에 포함됩니다(회수/반려 시 복구).");
            return out;
        });
    }

    @McpTool(name = "list_leave_types", title = "휴가 종류 목록",
            description = "신청 가능한 휴가 종류 코드와 이름, 연차 차감 여부를 돌려준다. request_leave 의 type 값은 여기서 고른다.",
            annotations = @McpAnnotations(title = "휴가 종류 목록", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult listLeaveTypes(McpTransportContext context) {
        return run(context, "list_leave_types", false, Map.of(), user -> hrService.leaveTypeDefs().stream()
                .filter(t -> Boolean.TRUE.equals(t.getActive()))
                .map(WorkHubMcpTools::leaveType)
                .toList());
    }

    @McpTool(name = "list_my_leave_requests", title = "내 휴가 신청 내역",
            description = "현재 사용자의 휴가 신청 내역(상태, 기간, 일수, 사유)을 최신순으로 조회한다.",
            annotations = @McpAnnotations(title = "내 휴가 신청 내역", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult listMyLeaveRequests(McpTransportContext context,
                                      @McpToolParam(description = "조회 연도. 생략하면 올해", required = false) Integer year) {
        return run(context, "list_my_leave_requests", false, args("year", year),
                user -> leaveRows(hrService.ownLeaveRequests(user.getUserId(), validYear(year))));
    }

    @McpTool(name = "list_team_leave", title = "팀원 휴가 현황",
            description = "팀장, 본부장, 인사 담당이 관리 범위 안의 구성원 휴가를 조회한다. from, to 를 주면 그 기간과 겹치는 휴가만 돌려준다. 권한이 없으면 빈 목록과 안내를 돌려준다.",
            annotations = @McpAnnotations(title = "팀원 휴가 현황", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult listTeamLeave(McpTransportContext context,
                                @McpToolParam(description = "조회 연도. 생략하면 올해", required = false) Integer year,
                                @McpToolParam(description = "기간 시작일 YYYY-MM-DD (선택)", required = false) String from,
                                @McpToolParam(description = "기간 종료일 YYYY-MM-DD (선택)", required = false) String to) {
        return run(context, "list_team_leave", false, args("year", year, "from", from, "to", to), user -> {
            Map<String, Object> out = new LinkedHashMap<>();
            if (!hrService.canViewMemberHrOverview(user)) {
                out.put("scope", "없음");
                out.put("items", List.of());
                out.put("note", "팀원 휴가는 팀장, 본부장, 인사 담당만 조회할 수 있습니다. 본인 내역은 list_my_leave_requests 를 쓰세요.");
                return out;
            }
            LocalDate fromDate = date("from", from);
            LocalDate toDate = date("to", to);
            if (fromDate != null && toDate != null && fromDate.isAfter(toDate)) {
                throw new BusinessException("from 은 to 보다 늦을 수 없습니다.");
            }
            Integer targetYear = validYear(year) != null ? year : (fromDate != null ? Integer.valueOf(fromDate.getYear()) : null);
            List<LeaveRequest> rows = hrService.memberLeaveRequests(user, targetYear).stream()
                    .filter(r -> toDate == null || !r.getStartDate().isAfter(toDate))
                    .filter(r -> fromDate == null || !r.getEndDate().isBefore(fromDate))
                    .toList();
            out.put("scope", hrService.memberHrScopeLabel(user));
            out.put("items", leaveRows(rows));
            return out;
        });
    }

    @McpTool(name = "list_approval_inbox", title = "결재 대기함",
            description = "현재 사용자가 결재해야 하는 대기 문서 목록을 조회한다. 승인과 반려는 AI 도구로 제공하지 않으며 WorkHub 화면에서 사람이 직접 처리한다.",
            annotations = @McpAnnotations(title = "결재 대기함", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult listApprovalInbox(McpTransportContext context) {
        return run(context, "list_approval_inbox", false, Map.of(), user -> approvalService.inbox(user).stream()
                .limit(MAX_ROWS)
                .map(WorkHubMcpTools::inboxRow)
                .toList());
    }

    @McpTool(name = "list_my_ai_activity", title = "내 AI 호출 기록",
            description = "현재 사용자의 토큰으로 AI 가 호출한 도구 기록(시각, 도구, 결과)을 최신순으로 돌려준다.",
            annotations = @McpAnnotations(title = "내 AI 호출 기록", readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult listMyAiActivity(McpTransportContext context,
                                   @McpToolParam(description = "가져올 개수 (기본 20, 최대 100)", required = false) Integer limit) {
        return run(context, "list_my_ai_activity", false, args("limit", limit), user ->
                auditService.recent(user.getUserId(), limit == null ? 20 : limit).stream()
                        .map(WorkHubMcpTools::activityRow)
                        .toList());
    }

    /* ── 쓰기 도구: 결재 요청까지만 ─────────────────── */

    @McpTool(name = "request_leave", title = "휴가 신청(결재 요청)",
            description = "현재 사용자 명의로 휴가를 신청한다. 즉시 확정되지 않고 결재선에 따라 '승인 대기' 문서가 만들어지며, 결재자가 WorkHub 화면에서 승인해야 반영된다. 사유 앞에는 [AI 요청] 표시가 붙는다.",
            annotations = @McpAnnotations(title = "휴가 신청(결재 요청)", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false))
    public CallToolResult requestLeave(McpTransportContext context,
                               @McpToolParam(description = "휴가 종류 코드 (list_leave_types 참고)") String type,
                               @McpToolParam(description = "시작일 YYYY-MM-DD") String startDate,
                               @McpToolParam(description = "종료일 YYYY-MM-DD") String endDate,
                               @McpToolParam(description = "사유 (200자 이내)", required = false) String reason) {
        return run(context, "request_leave", true, args("type", type, "startDate", startDate, "endDate", endDate, "reason", reason), user -> {
            String leaveType = required("type", type);
            LocalDate start = requiredDate("startDate", startDate);
            LocalDate end = requiredDate("endDate", endDate);
            if (reason != null && reason.length() > 200) {
                throw new BusinessException("사유는 200자 이내로 입력하세요.");
            }
            String tagged = AI_REASON_PREFIX + (reason == null || reason.isBlank() ? "AI 에이전트를 통한 신청" : reason.strip());
            hrService.requestLeave(user, new LeaveRequestForm(leaveType, start, end, tagged));

            LeaveRequest created = hrService.ownLeaveRequests(user.getUserId(), start.getYear()).stream()
                    .filter(r -> start.equals(r.getStartDate()) && end.equals(r.getEndDate()) && leaveType.equals(r.getType()))
                    .max(Comparator.comparing(LeaveRequest::getId))
                    .orElseThrow(() -> new IllegalStateException("신청 직후 문서를 찾지 못했습니다."));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("requestId", created.getId());
            out.put("status", created.getStatus() == null ? null : created.getStatus().name());
            out.put("statusLabel", created.getStatus() == null ? null : created.getStatus().getLabel());
            out.put("days", created.getDays());
            out.put("approvalSteps", approvalService.steps(ApprovalDocumentType.LEAVE, created.getId()).stream()
                    .map(WorkHubMcpTools::stepRow).toList());
            out.put("note", "결재자가 WorkHub 화면에서 승인해야 확정됩니다. 회수하려면 withdraw_leave_request 를 쓰세요.");
            return out;
        });
    }

    @McpTool(name = "withdraw_leave_request", title = "휴가 신청 회수",
            description = "현재 사용자가 낸 '승인 대기' 휴가 신청을 회수한다. 차감했던 연차가 복구된다. 이미 승인된 휴가는 회수할 수 없다.",
            annotations = @McpAnnotations(title = "휴가 신청 회수", readOnlyHint = false, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult withdrawLeaveRequest(McpTransportContext context,
                                       @McpToolParam(description = "휴가 신청 ID (list_my_leave_requests 의 id)") Long requestId) {
        return run(context, "withdraw_leave_request", true, args("requestId", requestId), user -> {
            if (requestId == null) throw new BusinessException("requestId 값이 필요합니다.");
            LeaveRequest request = hrMapper.findLeaveRequest(requestId);
            // AI 경로에서는 인사 담당이라도 본인 신청만 회수할 수 있다(화면보다 좁은 권한).
            if (request == null || !Objects.equals(request.getUserId(), user.getUserId())) {
                throw new BusinessException("본인 휴가 신청만 회수할 수 있습니다.");
            }
            hrService.cancelLeave(user, requestId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("requestId", requestId);
            out.put("status", "CANCELED");
            out.put("note", "신청이 회수되었고 차감했던 연차가 복구되었습니다.");
            return out;
        });
    }

    /* ── 공통: 호출 주체 확인, 실행, 감사 기록 ───────── */

    /**
     * 모든 도구의 공통 실행 경로. 호출 주체 확인 → 계정 상태 확인 → 업무 처리 → 감사 기록.
     * 업무 규칙 거절(BusinessException)은 사유를 그대로 AI 에 돌려주고, 그 밖의 오류는 내부 정보를 숨긴 일반 메시지로 바꾼다.
     */
    CallToolResult run(McpTransportContext context, String tool, boolean write, Map<String, Object> arguments,
               Function<CustomUserDetails, Object> handler) {
        McpCaller caller = context == null ? null : (McpCaller) context.get(McpCaller.CONTEXT_KEY);
        if (caller == null) {
            return error("인증 정보가 없습니다.");
        }
        String argumentsJson = writeJson(arguments);
        try {
            Object result = handler.apply(loadUser(caller.userId()));
            auditService.record(caller, tool, write, argumentsJson, "OK", write ? summary(result) : null);
            return CallToolResult.builder().addTextContent(writeJson(result)).isError(false).build();
        } catch (BusinessException e) {
            auditService.record(caller, tool, write, argumentsJson, "DENIED", e.getMessage());
            return error(e.getMessage());
        } catch (RuntimeException e) {
            log.warn("MCP tool {} failed for user {}", tool, caller.userId(), e);
            auditService.record(caller, tool, write, argumentsJson, "ERROR", e.getClass().getSimpleName());
            return error(GENERIC_ERROR);
        }
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder().addTextContent(message).isError(true).build();
    }

    private CustomUserDetails loadUser(Long userId) {
        UserAccount user = userMapper.findById(userId);
        if (user == null || !Boolean.TRUE.equals(user.getActive())) {
            throw new BusinessException("비활성화되었거나 없는 계정입니다.");
        }
        user.setRoles(userMapper.findRolesByUserId(userId));
        return new CustomUserDetails(user, true);
    }

    /* ── 입력 검증 ───────────────────────────────── */

    private static Integer validYear(Integer year) {
        if (year != null && (year < 2000 || year > 2100)) throw new BusinessException("year 값이 올바르지 않습니다.");
        return year;
    }

    private static String required(String key, String value) {
        if (value == null || value.isBlank()) throw new BusinessException(key + " 값이 필요합니다.");
        return value.strip();
    }

    private static LocalDate date(String key, String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw new BusinessException(key + " 는 YYYY-MM-DD 형식이어야 합니다.");
        }
    }

    private static LocalDate requiredDate(String key, String value) {
        LocalDate d = date(key, value);
        if (d == null) throw new BusinessException(key + " 값이 필요합니다.");
        return d;
    }

    private static Map<String, Object> args(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            if (keyValues[i + 1] != null) out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    /* ── 응답 변환 ───────────────────────────────── */

    private static Map<String, Object> leaveType(LeaveTypeDef t) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", t.getCode());
        out.put("label", t.getLabel());
        out.put("dayWeight", t.getDayWeight());
        out.put("deductAnnual", t.getDeductAnnual());
        return out;
    }

    private static Map<String, Object> inboxRow(ApprovalInboxItem item) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentType", item.getDocumentType() == null ? null : item.getDocumentType().name());
        out.put("documentId", item.getDocumentId());
        out.put("title", item.getTitle());
        out.put("requester", item.getRequesterName());
        out.put("team", item.getTeamName());
        out.put("startDate", text(item.getStartDate()));
        out.put("endDate", text(item.getEndDate()));
        out.put("status", item.getStatus());
        out.put("requestedAt", text(item.getCreatedAt()));
        return out;
    }

    private static Map<String, Object> activityRow(McpToolCall call) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("at", text(call.getCreatedAt()));
        out.put("tool", call.getToolName());
        out.put("write", call.getWriteAction());
        out.put("outcome", call.getOutcome());
        out.put("message", call.getMessage());
        return out;
    }

    private static List<Map<String, Object>> leaveRows(List<LeaveRequest> rows) {
        return rows.stream()
                .sorted(Comparator.comparing(LeaveRequest::getId).reversed())
                .limit(MAX_ROWS)
                .map(WorkHubMcpTools::leaveRow)
                .toList();
    }

    private static Map<String, Object> leaveRow(LeaveRequest r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.getId());
        out.put("member", r.getMemberName());
        out.put("team", r.getTeamName());
        out.put("type", r.getTypeLabel() != null ? r.getTypeLabel() : r.getType());
        out.put("startDate", text(r.getStartDate()));
        out.put("endDate", text(r.getEndDate()));
        out.put("days", r.getDays());
        out.put("status", r.getStatus() == null ? null : r.getStatus().getLabel());
        out.put("reason", r.getReason());
        return out;
    }

    private static Map<String, Object> stepRow(ApprovalStep s) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order", s.getStepOrder());
        out.put("approver", s.getApproverName());
        out.put("status", s.getStatus() == null ? null : s.getStatus().name());
        return out;
    }

    private static String summary(Object result) {
        if (result instanceof Map<?, ?> map && map.get("requestId") != null) {
            return "requestId=" + map.get("requestId") + (map.get("status") == null ? "" : ", status=" + map.get("status"));
        }
        return null;
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }
}
