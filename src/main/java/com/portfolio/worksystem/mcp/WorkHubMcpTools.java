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
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * [MCP] WorkHub 기능을 AI 도구로 노출한다.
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
    private static final int MAX_ROWS = 50;

    private final HrService hrService;
    private final ApprovalService approvalService;
    private final UserMapper userMapper;
    private final HrMapper hrMapper;
    private final McpAuditService auditService;

    @FunctionalInterface
    interface Handler {
        Object handle(CustomUserDetails user, Args args);
    }

    public List<SyncToolSpecification> specifications(McpJsonMapper json) {
        List<SyncToolSpecification> specs = new ArrayList<>();
        specs.add(tool(json, "get_my_profile", "내 정보 조회",
                "토큰 주인(현재 사용자)의 이름, 소속 팀, 직급, 역할과 조회 가능한 인사 범위를 돌려준다. 다른 도구를 쓰기 전에 누구로 접속했는지 확인할 때 쓴다.",
                schema(Map.of()), true, (user, args) -> profile(user)));
        specs.add(tool(json, "get_leave_balance", "연차 잔여 조회",
                "현재 사용자의 연도별 연차 부여, 사용, 조정, 잔여 일수를 조회한다.",
                schema(Map.of("year", prop("integer", "조회 연도. 생략하면 올해"))), true,
                (user, args) -> leaveBalance(user, args.year())));
        specs.add(tool(json, "list_leave_types", "휴가 종류 목록",
                "신청 가능한 휴가 종류 코드와 이름, 연차 차감 여부를 돌려준다. request_leave 의 type 값은 여기서 고른다.",
                schema(Map.of()), true, (user, args) -> leaveTypes()));
        specs.add(tool(json, "list_my_leave_requests", "내 휴가 신청 내역",
                "현재 사용자의 휴가 신청 내역(상태, 기간, 일수, 사유)을 최신순으로 조회한다.",
                schema(Map.of("year", prop("integer", "조회 연도. 생략하면 올해"))), true,
                (user, args) -> leaveRows(hrService.ownLeaveRequests(user.getUserId(), args.year()))));
        specs.add(tool(json, "list_team_leave", "팀원 휴가 현황",
                "팀장, 본부장, 인사 담당이 관리 범위 안의 구성원 휴가를 조회한다. from, to 를 주면 그 기간과 겹치는 휴가만 돌려준다. 권한이 없으면 빈 목록과 안내를 돌려준다.",
                schema(Map.of("year", prop("integer", "조회 연도. 생략하면 올해"),
                        "from", prop("string", "기간 시작일 YYYY-MM-DD (선택)"),
                        "to", prop("string", "기간 종료일 YYYY-MM-DD (선택)"))), true,
                (user, args) -> teamLeave(user, args)));
        specs.add(tool(json, "list_approval_inbox", "결재 대기함",
                "현재 사용자가 결재해야 하는 대기 문서 목록을 조회한다. 승인과 반려는 AI 도구로 제공하지 않으며 WorkHub 화면에서 사람이 직접 처리한다.",
                schema(Map.of()), true, (user, args) -> inbox(user)));
        specs.add(tool(json, "request_leave", "휴가 신청(결재 요청)",
                "현재 사용자 명의로 휴가를 신청한다. 즉시 확정되지 않고 결재선에 따라 '승인 대기' 문서가 만들어지며, 결재자가 WorkHub 화면에서 승인해야 반영된다. 사유 앞에는 [AI 요청] 표시가 붙는다.",
                schema(Map.of("type", prop("string", "휴가 종류 코드 (list_leave_types 참고)"),
                        "startDate", prop("string", "시작일 YYYY-MM-DD"),
                        "endDate", prop("string", "종료일 YYYY-MM-DD"),
                        "reason", prop("string", "사유 (200자 이내)")),
                        List.of("type", "startDate", "endDate")), false,
                (user, args) -> requestLeave(user, args)));
        specs.add(tool(json, "withdraw_leave_request", "휴가 신청 회수",
                "현재 사용자가 낸 '승인 대기' 휴가 신청을 회수한다. 차감했던 연차가 복구된다. 이미 승인된 휴가는 회수할 수 없다.",
                schema(Map.of("requestId", prop("integer", "휴가 신청 ID (list_my_leave_requests 의 id)")),
                        List.of("requestId")), false,
                (user, args) -> withdrawLeave(user, args.requiredLong("requestId"))));
        specs.add(tool(json, "list_my_ai_activity", "내 AI 호출 기록",
                "현재 사용자의 토큰으로 AI 가 호출한 도구 기록(시각, 도구, 결과)을 최신순으로 돌려준다.",
                schema(Map.of("limit", prop("integer", "가져올 개수 (기본 20, 최대 100)"))), true,
                (user, args) -> activity(user, args.integer("limit"))));
        return specs;
    }

    /* ── 도구 구현 ───────────────────────────────── */

    private Map<String, Object> profile(CustomUserDetails user) {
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
    }

    private Map<String, Object> leaveBalance(CustomUserDetails user, Integer year) {
        LeaveBalance balance = hrService.leaveBalance(user, year);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("year", balance.getBalanceYear());
        out.put("totalDays", balance.getTotalDays());
        out.put("usedDays", balance.getUsedDays());
        out.put("adjustedDays", balance.getAdjustedDays());
        out.put("remainingDays", balance.getRemainingDays());
        out.put("note", "승인 대기 중인 신청도 사용 일수에 포함됩니다(회수/반려 시 복구).");
        return out;
    }

    private List<Map<String, Object>> leaveTypes() {
        return hrService.leaveTypeDefs().stream()
                .filter(t -> Boolean.TRUE.equals(t.getActive()))
                .map(WorkHubMcpTools::leaveType)
                .toList();
    }

    private static Map<String, Object> leaveType(LeaveTypeDef t) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", t.getCode());
        out.put("label", t.getLabel());
        out.put("dayWeight", t.getDayWeight());
        out.put("deductAnnual", t.getDeductAnnual());
        return out;
    }

    private Map<String, Object> teamLeave(CustomUserDetails user, Args args) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!hrService.canViewMemberHrOverview(user)) {
            out.put("scope", "없음");
            out.put("items", List.of());
            out.put("note", "팀원 휴가는 팀장, 본부장, 인사 담당만 조회할 수 있습니다. 본인 내역은 list_my_leave_requests 를 쓰세요.");
            return out;
        }
        LocalDate from = args.date("from");
        LocalDate to = args.date("to");
        if (from != null && to != null && from.isAfter(to)) {
            throw new BusinessException("from 은 to 보다 늦을 수 없습니다.");
        }
        Integer year = args.year() != null ? args.year() : (from != null ? Integer.valueOf(from.getYear()) : null);
        List<LeaveRequest> rows = hrService.memberLeaveRequests(user, year).stream()
                .filter(r -> to == null || !r.getStartDate().isAfter(to))
                .filter(r -> from == null || !r.getEndDate().isBefore(from))
                .toList();
        out.put("scope", hrService.memberHrScopeLabel(user));
        out.put("items", leaveRows(rows));
        return out;
    }

    private List<Map<String, Object>> inbox(CustomUserDetails user) {
        return approvalService.inbox(user).stream()
                .limit(MAX_ROWS)
                .map(WorkHubMcpTools::inboxRow)
                .toList();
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

    private Map<String, Object> requestLeave(CustomUserDetails user, Args args) {
        String type = args.requiredText("type");
        LocalDate start = args.requiredDate("startDate");
        LocalDate end = args.requiredDate("endDate");
        String reason = args.text("reason");
        if (reason != null && reason.length() > 200) {
            throw new BusinessException("사유는 200자 이내로 입력하세요.");
        }
        String taggedReason = AI_REASON_PREFIX + (reason == null || reason.isBlank() ? "AI 에이전트를 통한 신청" : reason.strip());
        hrService.requestLeave(user, new LeaveRequestForm(type, start, end, taggedReason));

        LeaveRequest created = hrService.ownLeaveRequests(user.getUserId(), start.getYear()).stream()
                .filter(r -> start.equals(r.getStartDate()) && end.equals(r.getEndDate()) && type.equals(r.getType()))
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
    }

    private Map<String, Object> withdrawLeave(CustomUserDetails user, Long requestId) {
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
    }

    private List<Map<String, Object>> activity(CustomUserDetails user, Integer limit) {
        return auditService.recent(user.getUserId(), limit == null ? 20 : limit).stream()
                .map(WorkHubMcpTools::activityRow)
                .toList();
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

    /* ── 공통: 호출 주체 확인, 실행, 감사 기록 ───────── */

    private SyncToolSpecification tool(McpJsonMapper json, String name, String title, String description,
                                       Map<String, Object> inputSchema, boolean readOnly, Handler handler) {
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name(name)
                .title(title)
                .description(description)
                .inputSchema(inputSchema)
                .annotations(new McpSchema.ToolAnnotations(title, readOnly, false, readOnly, false, null))
                .build();
        return SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((context, request) -> invoke(json, context, name, !readOnly, request, handler))
                .build();
    }

    McpSchema.CallToolResult invoke(McpJsonMapper json, McpTransportContext context, String name, boolean write,
                                    McpSchema.CallToolRequest request, Handler handler) {
        McpCaller caller = context == null ? null : (McpCaller) context.get(McpCaller.CONTEXT_KEY);
        if (caller == null) {
            return error("인증 정보가 없습니다.");
        }
        Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
        String argumentsJson = writeJson(json, arguments);
        try {
            CustomUserDetails user = loadUser(caller.userId());
            Object result = handler.handle(user, new Args(arguments));
            auditService.record(caller, name, write, argumentsJson, "OK", write ? summary(result) : null);
            return McpSchema.CallToolResult.builder()
                    .addTextContent(writeJson(json, result))
                    .isError(false)
                    .build();
        } catch (BusinessException e) {
            auditService.record(caller, name, write, argumentsJson, "DENIED", e.getMessage());
            return error(e.getMessage());
        } catch (RuntimeException e) {
            log.warn("MCP tool {} failed for user {}", name, caller.userId(), e);
            auditService.record(caller, name, write, argumentsJson, "ERROR", e.getClass().getSimpleName());
            return error("처리 중 오류가 발생했습니다. 입력값을 확인하고 다시 시도하세요.");
        }
    }

    private CustomUserDetails loadUser(Long userId) {
        UserAccount user = userMapper.findById(userId);
        if (user == null || !Boolean.TRUE.equals(user.getActive())) {
            throw new BusinessException("비활성화되었거나 없는 계정입니다.");
        }
        user.setRoles(userMapper.findRolesByUserId(userId));
        return new CustomUserDetails(user, true);
    }

    private static McpSchema.CallToolResult error(String message) {
        return McpSchema.CallToolResult.builder().addTextContent(message).isError(true).build();
    }

    private static String summary(Object result) {
        if (result instanceof Map<?, ?> map && map.get("requestId") != null) {
            return "requestId=" + map.get("requestId") + (map.get("status") == null ? "" : ", status=" + map.get("status"));
        }
        return null;
    }

    private static String writeJson(McpJsonMapper json, Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    static Map<String, Object> prop(String type, String description) {
        return Map.of("type", type, "description", description);
    }

    static Map<String, Object> schema(Map<String, Object> properties) {
        return schema(properties, List.of());
    }

    static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "object");
        out.put("properties", properties);
        if (!required.isEmpty()) out.put("required", required);
        out.put("additionalProperties", false);
        return out;
    }

    /** 도구 인자 꺼내기. 형식이 틀리면 BusinessException 으로 사람이 읽을 수 있는 안내를 돌려준다. */
    record Args(Map<String, Object> values) {
        String text(String key) {
            Object v = values.get(key);
            return v == null ? null : v.toString();
        }

        String requiredText(String key) {
            String v = text(key);
            if (v == null || v.isBlank()) throw new BusinessException(key + " 값이 필요합니다.");
            return v.strip();
        }

        Integer integer(String key) {
            Object v = values.get(key);
            if (v == null) return null;
            if (v instanceof Number n) return n.intValue();
            try {
                return Integer.valueOf(v.toString().strip());
            } catch (NumberFormatException e) {
                throw new BusinessException(key + " 는 숫자여야 합니다.");
            }
        }

        Long requiredLong(String key) {
            Integer v = integer(key);
            if (v == null) throw new BusinessException(key + " 값이 필요합니다.");
            return v.longValue();
        }

        Integer year() {
            Integer y = integer("year");
            if (y != null && (y < 2000 || y > 2100)) throw new BusinessException("year 값이 올바르지 않습니다.");
            return y;
        }

        LocalDate date(String key) {
            String v = text(key);
            if (v == null || v.isBlank()) return null;
            try {
                return LocalDate.parse(v.strip());
            } catch (DateTimeParseException e) {
                throw new BusinessException(key + " 는 YYYY-MM-DD 형식이어야 합니다.");
            }
        }

        LocalDate requiredDate(String key) {
            LocalDate d = date(key);
            if (d == null) throw new BusinessException(key + " 값이 필요합니다.");
            return d;
        }
    }
}
