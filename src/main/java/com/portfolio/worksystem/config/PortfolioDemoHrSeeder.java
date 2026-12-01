package com.portfolio.worksystem.config;

import com.portfolio.worksystem.dto.LeaveRequestForm;
import com.portfolio.worksystem.mapper.HrMapper;
import com.portfolio.worksystem.mapper.UserMapper;
import com.portfolio.worksystem.model.ApprovalDocumentType;
import com.portfolio.worksystem.model.ApprovalStep;
import com.portfolio.worksystem.model.AttendanceRecord;
import com.portfolio.worksystem.model.AttendanceStatus;
import com.portfolio.worksystem.model.LeaveRequest;
import com.portfolio.worksystem.model.UserAccount;
import com.portfolio.worksystem.security.CustomUserDetails;
import com.portfolio.worksystem.service.ApprovalService;
import com.portfolio.worksystem.service.BusinessException;
import com.portfolio.worksystem.service.HrService;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 공개 데모 DB에 "실제로 몇 달 운영된 회사"처럼 보이는 인사 이력을 한 번 채운다.
 *
 * <ul>
 *   <li>휴가: 화면과 같은 {@link HrService#requestLeave} → 결재선의 결재자가 {@link HrService#approveLeave} 하는 흐름으로 만든다.
 *       잔여 연차, 결재 단계, 결재 문서가 실제 사용과 똑같이 맞물린다. 지난 휴가는 승인(일부 반려), 앞으로의 휴가는 승인 또는 결재 대기.</li>
 *   <li>출퇴근: 최근 근무일의 출근/퇴근 기록. 승인된 종일 휴가일은 비우고, 일부는 지각으로 남긴다.</li>
 * </ul>
 *
 * <p>모든 날짜는 실행 시점 기준 상대값이라 언제 초기화해도 "최근 데이터"로 보인다. 난수 시드가 고정이라 매번 같은 모양으로 만들어진다.
 * 모든 이름과 소속은 가상 데이터다.
 */
@Slf4j
@Component
@Order(100)
@RequiredArgsConstructor
public class PortfolioDemoHrSeeder implements ApplicationRunner {
    static final String MARKER = "portfolio.public-demo.hr-seeded";
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final int ATTENDANCE_WORKDAYS = 45;
    private static final List<String> PAST_REASONS = List.of("개인 일정", "가족 행사", "병원 진료", "이사", "휴식", "자녀 학교 행사", "여행", "개인 용무");
    private static final List<String> FUTURE_REASONS = List.of("연말 휴가", "가족 여행", "개인 일정", "병원 예약", "휴식");

    private final JdbcTemplate jdbc;
    private final UserMapper users;
    private final HrMapper hrMapper;
    private final HrService hrService;
    private final ApprovalService approvalService;

    @Value("${app.portfolio.public-demo:${PORTFOLIO_PUBLIC_DEMO:false}}")
    private boolean publicDemo;

    @Override
    public void run(ApplicationArguments arguments) {
        if (!publicDemo) return;
        if (!"workhub_demo".equals(jdbc.queryForObject("SELECT DATABASE()", String.class))) return;
        if (jdbc.queryForObject("SELECT COUNT(*) FROM app_settings WHERE setting_key = ?", Integer.class, MARKER) > 0) return;
        Result result = seed(LocalDate.now(ZONE));
        jdbc.update("INSERT INTO app_settings(setting_key, setting_value) VALUES (?, '1')", MARKER);
        log.info("Public demo HR data seeded: {}", result);
    }

    record Result(int leavesApproved, int leavesPending, int leavesRejected, int leavesSkipped, int attendanceRows) {}

    /** 실행 기준일(today)을 받아 휴가와 출퇴근 이력을 만든다. 테스트와 초기화 작업에서도 같은 메서드를 쓴다. */
    public Result seed(LocalDate today) {
        Random random = new Random(20261201L);
        // DB 시간대와 앱 시간대가 다를 수 있어 시각이 아니라 ID 로 시드 이후 알림을 구분한다.
        Long lastNotificationId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM notifications", Long.class);
        List<UserAccount> members = users.findAllActive().stream()
                .filter(u -> u.getUsername() != null && u.getUsername().startsWith("demo."))
                .filter(u -> !Boolean.TRUE.equals(u.getSystemAccount()))
                .sorted(Comparator.comparing(UserAccount::getId))
                .toList();
        Map<Long, Set<LocalDate>> taken = new HashMap<>();
        int approved = 0, pending = 0, rejected = 0, skipped = 0;
        LocalDate yearStart = today.withDayOfYear(1);
        LocalDate pastFrom = today.minusDays(150).isBefore(yearStart) ? yearStart : today.minusDays(150);

        for (UserAccount member : members) {
            CustomUserDetails requester = principal(member);
            Set<LocalDate> used = taken.computeIfAbsent(member.getId(), id -> new HashSet<>());
            // 지난 휴가 3~6건: 대부분 승인, 가끔 반려
            int pastCount = 3 + random.nextInt(4);
            for (int i = 0; i < pastCount; i++) {
                Plan plan = plan(random, pastFrom, today.minusDays(1), used);
                if (plan == null) continue;
                boolean reject = random.nextInt(14) == 0;
                switch (submit(requester, plan, pick(random, PAST_REASONS), reject ? Outcome.REJECT : Outcome.APPROVE)) {
                    case APPROVE -> approved++;
                    case REJECT -> rejected++;
                    case PENDING -> pending++;
                    case SKIPPED -> skipped++;
                }
            }
            // 앞으로의 휴가 0~2건: 절반은 결재 대기로 남겨 결재함과 MCP 결재 대기함에 보이게 한다
            int futureCount = random.nextInt(3);
            LocalDate yearEnd = today.withMonth(12).withDayOfMonth(31);
            LocalDate futureTo = today.plusDays(40).isAfter(yearEnd) ? yearEnd : today.plusDays(40);
            for (int i = 0; i < futureCount && today.isBefore(futureTo); i++) {
                Plan plan = plan(random, today, futureTo, used);
                if (plan == null) continue;
                Outcome want = random.nextBoolean() ? Outcome.PENDING : Outcome.APPROVE;
                switch (submit(requester, plan, pick(random, FUTURE_REASONS), want)) {
                    case APPROVE -> approved++;
                    case REJECT -> rejected++;
                    case PENDING -> pending++;
                    case SKIPPED -> skipped++;
                }
            }
        }
        int attendance = seedAttendance(random, members, today);
        // 시드 과정에서 쌓인 결재/알림 메시지는 이미 읽은 것으로 둔다(방문자 첫 화면의 알림 폭탄 방지).
        jdbc.update("UPDATE notifications SET read_at = created_at WHERE read_at IS NULL AND id > ?", lastNotificationId);
        return new Result(approved, pending, rejected, skipped, attendance);
    }

    private enum Outcome { APPROVE, REJECT, PENDING, SKIPPED }

    private record Plan(String type, LocalDate start, LocalDate end) {}

    /** 겹치지 않는 평일 기간을 고른다. 연차 1~3일, 반차, 가끔 병가. */
    private Plan plan(Random random, LocalDate from, LocalDate to, Set<LocalDate> used) {
        if (from.isAfter(to)) return null;
        long span = to.toEpochDay() - from.toEpochDay() + 1;
        for (int attempt = 0; attempt < 20; attempt++) {
            LocalDate start = from.plusDays(random.nextInt((int) span));
            if (isWeekend(start)) continue;
            int roll = random.nextInt(10);
            String type = roll < 6 ? "ANNUAL" : roll < 8 ? "AM_HALF" : roll < 9 ? "PM_HALF" : "SICK";
            int days = "ANNUAL".equals(type) ? 1 + (random.nextInt(4) == 0 ? 1 + random.nextInt(2) : 0) : 1;
            List<LocalDate> dates = new ArrayList<>();
            LocalDate d = start;
            while (dates.size() < days && !d.isAfter(to) && d.getYear() == start.getYear()) {
                if (!isWeekend(d)) dates.add(d);
                d = d.plusDays(1);
            }
            if (dates.size() < days || dates.stream().anyMatch(used::contains)) continue;
            used.addAll(dates);
            return new Plan(type, dates.get(0), dates.get(dates.size() - 1));
        }
        return null;
    }

    private Outcome submit(CustomUserDetails requester, Plan plan, String reason, Outcome want) {
        try {
            hrService.requestLeave(requester, new LeaveRequestForm(plan.type(), plan.start(), plan.end(), reason));
            LeaveRequest created = hrService.ownLeaveRequests(requester.getUserId(), plan.start().getYear()).stream()
                    .filter(r -> plan.start().equals(r.getStartDate()) && plan.end().equals(r.getEndDate()))
                    .max(Comparator.comparing(LeaveRequest::getId)).orElse(null);
            if (created == null) return Outcome.SKIPPED;
            if (want == Outcome.PENDING) {
                return approvalService.pendingStep(ApprovalDocumentType.LEAVE, created.getId()) == null ? Outcome.APPROVE : Outcome.PENDING;
            }
            for (int guard = 0; guard < 10; guard++) {
                ApprovalStep step = approvalService.pendingStep(ApprovalDocumentType.LEAVE, created.getId());
                if (step == null) return Outcome.APPROVE;
                Long approverId = step.getDelegateUserId() != null ? step.getDelegateUserId() : step.getApproverUserId();
                UserAccount approverAccount = approverId == null ? null : users.findById(approverId);
                if (approverAccount == null) return Outcome.PENDING;
                CustomUserDetails approver = principal(approverAccount);
                if (want == Outcome.REJECT) {
                    hrService.rejectLeave(approver, created.getId(), "해당 기간 팀 일정이 겹쳐 조정 부탁드립니다.");
                    return Outcome.REJECT;
                }
                hrService.approveLeave(approver, created.getId());
            }
            return Outcome.PENDING;
        } catch (BusinessException e) {
            log.debug("demo leave skipped for {}: {}", requester.getUsername(), e.getMessage());
            return Outcome.SKIPPED;
        } catch (RuntimeException e) {
            // 예: 데모 저장 한도 초과로 결재 문서 보관 실패. 그 건만 롤백되고(결재 대기로 남음) 나머지 시드는 계속한다.
            log.warn("demo leave seeding stopped for one request of {}: {}", requester.getUsername(), e.getMessage());
            return Outcome.SKIPPED;
        }
    }

    /** 최근 근무일 출퇴근. 승인된 종일 휴가일은 비운다. 오늘은 출근만 찍힌 사람과 아직 안 온 사람이 섞이게 둔다. */
    private int seedAttendance(Random random, List<UserAccount> members, LocalDate today) {
        List<LocalDate> workdays = new ArrayList<>();
        for (LocalDate d = today; workdays.size() < ATTENDANCE_WORKDAYS; d = d.minusDays(1)) {
            if (!hrService.isOffDay(d)) workdays.add(d);
        }
        LocalTime nowTime = LocalDateTime.now(ZONE).toLocalTime();
        int rows = 0;
        for (UserAccount member : members) {
            for (LocalDate day : workdays) {
                LeaveRequest leave = hrMapper.findApprovedLeaveForDate(member.getId(), day);
                if (leave != null && ("ANNUAL".equals(leave.getType()) || "SICK".equals(leave.getType()))) continue;
                if (hrMapper.findAttendanceByUserDate(member.getId(), day) != null) continue;
                boolean late = random.nextInt(25) == 0;
                LocalTime in = late ? LocalTime.of(9, 5 + random.nextInt(40)) : LocalTime.of(8, 20 + random.nextInt(39));
                if (leave != null && "AM_HALF".equals(leave.getType())) in = LocalTime.of(13, 40 + random.nextInt(15));
                LocalTime out = LocalTime.of(18, 0).plusMinutes(random.nextInt(95));
                if (leave != null && "PM_HALF".equals(leave.getType())) out = LocalTime.of(13, random.nextInt(20));
                boolean isToday = day.equals(today);
                if (isToday && (nowTime.isBefore(in) || random.nextInt(8) == 0)) continue;
                AttendanceRecord record = new AttendanceRecord();
                record.setUserId(member.getId());
                record.setWorkDate(day);
                record.setCheckInAt(LocalDateTime.of(day, in));
                record.setCheckOutAt(isToday && nowTime.isBefore(out) ? null : LocalDateTime.of(day, out));
                record.setStatus(late && leave == null ? AttendanceStatus.LATE : AttendanceStatus.NORMAL);
                record.setSource("WEB");
                hrMapper.insertAttendance(record);
                rows++;
            }
        }
        return rows;
    }

    private CustomUserDetails principal(UserAccount account) {
        account.setRoles(users.findRolesByUserId(account.getId()));
        return new CustomUserDetails(account);
    }

    private static boolean isWeekend(LocalDate d) {
        return d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY;
    }

    private static String pick(Random random, List<String> values) {
        return values.get(random.nextInt(values.size()));
    }
}
