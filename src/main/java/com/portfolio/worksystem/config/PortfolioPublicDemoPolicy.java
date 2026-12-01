package com.portfolio.worksystem.config;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;

/**
 * 공개 데모(공용 작업공간) 정책.
 *
 * <p>방문자는 가상 데이터로 업무, 주간보고, 프로젝트, 직원 관리와 화면 테마를 직접 바꿔 볼 수 있다.
 * 공용 체험 계정의 로그인 정보, 보안 설정, 설치 파일 배포와 외부 시스템 연동은 막는다.
 * Desktop 앱은 로그인, 출퇴근, 조회에 필요한 API 만 허용한다.
 */
public final class PortfolioPublicDemoPolicy {
    public static final String MESSAGE = "공용 작업공간에서는 보안·권한 설정, 설치 파일 배포와 외부 시스템 연동을 변경할 수 없습니다.";
    public static final String SHARED_ACCOUNT_MESSAGE = "공용 체험 계정의 비밀번호·권한·활성 상태는 변경할 수 없습니다. 일반 직원 계정으로 이용해 주세요.";
    public static final String DESKTOP_DEMO_USERNAME = "demo.admin";
    private static final Set<String> SHARED_USERNAMES = Set.of("demo.admin", "demo.user102");
    private static final Set<String> BRANDING_POST_PATHS = Set.of(
            "/admin/system/theme", "/admin/system/theme-mode", "/admin/system/theme/profile/save",
            "/admin/system/theme/profile/load", "/admin/system/logos");
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Set<String> DESKTOP_READ_PATHS = Set.of(
            "/api/desktop/me", "/api/desktop/otp/state", "/api/desktop/integrations",
            "/api/desktop/attendance/today", "/api/desktop/schedules", "/api/desktop/documents");
    private static final Set<String> DESKTOP_POST_PATHS = Set.of(
            "/api/desktop/login", "/api/desktop/refresh", "/api/desktop/logout", "/api/desktop/password",
            "/api/desktop/attendance/check-in", "/api/desktop/attendance/check-out");

    private PortfolioPublicDemoPolicy() {}

    public static boolean isSharedAccount(String username) {
        return username != null && SHARED_USERNAMES.contains(username.trim().toLowerCase(java.util.Locale.ROOT));
    }

    public static boolean isRestrictedRequest(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI().substring(request.getContextPath().length());
        }
        if (under(path, "/api/desktop")) {
            if ("GET".equals(request.getMethod()) && DESKTOP_READ_PATHS.contains(path)) return false;
            String contentType = request.getContentType();
            boolean json = contentType != null && "application/json".equalsIgnoreCase(contentType.split(";", 2)[0].trim());
            return !("POST".equals(request.getMethod()) && DESKTOP_POST_PATHS.contains(path) && json);
        }
        if (under(path, "/api/internal", "/desktop/sso", "/deploy-system",
                "/mypage/deploy-sso", "/otp", "/admin/releases")) return true;
        if ("POST".equals(request.getMethod())) {
            if (BRANDING_POST_PATHS.contains(path) || "/mypage/password".equals(path) || "/mypage/password/verify".equals(path)
                    || "/admin/users".equals(path) || "/admin/users/update".equals(path)
                    || path.matches("/admin/users/[0-9]+/(?:password-reset|delete|signature(?:/delete)?)")) return false;
        }
        return !READ_METHODS.contains(request.getMethod())
                && under(path, "/admin/system", "/admin/settings", "/admin/users", "/admin/permissions", "/mypage/password");
    }

    private static boolean under(String path, String... roots) {
        for (String root : roots) {
            if (path.equals(root) || path.startsWith(root + "/")) return true;
        }
        return false;
    }
}
