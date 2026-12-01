package com.portfolio.worksystem.controller;

import com.portfolio.worksystem.mapper.UserMapper;
import com.portfolio.worksystem.model.UserAccount;
import com.portfolio.worksystem.security.CustomUserDetails;
import com.portfolio.worksystem.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DesktopPublicDemoStateTest {
    @Test void onlyPublicDemoSuppressesOtpAndExternalIntegrationState() {
        var sso = mock(DeploySsoService.class);
        var settings = mock(SystemSettingsService.class);
        var controller = new DesktopApiController(mock(DesktopAuthService.class), mock(HrService.class),
                mock(ApprovalService.class), sso, mock(TotpService.class), mock(QrCodeService.class),
                mock(UserMapper.class), settings, mock(AccountService.class), mock(PresenceStatusService.class),
                mock(OvertimeNoticeService.class), mock(AttendanceCheckService.class));
        var account = new UserAccount(); account.setId(42L); account.setUsername("demo.admin"); account.setOtpEnabled(true);
        var user = new CustomUserDetails(account);
        ReflectionTestUtils.setField(controller, "publicDemo", true);
        assertThat(controller.otpState(user)).containsEntry("required", false).containsEntry("enrolled", false);
        assertThat(controller.integrations(user)).containsEntry("deploySsoLinked", false);
        verifyNoInteractions(settings, sso);
        ReflectionTestUtils.setField(controller, "publicDemo", false);
        assertThat(controller.otpState(user)).containsEntry("required", true).containsEntry("enrolled", true);
        controller.integrations(user);
        verify(sso).findActive(42L);
    }
}
