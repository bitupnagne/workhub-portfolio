package com.portfolio.worksystem.service;

import com.portfolio.worksystem.mapper.DesktopAuthMapper;
import com.portfolio.worksystem.mapper.UserMapper;
import com.portfolio.worksystem.model.DesktopDeviceToken;
import com.portfolio.worksystem.model.UserAccount;
import com.portfolio.worksystem.security.CustomUserDetails;
import com.portfolio.worksystem.security.LoginAttemptService;
import com.portfolio.worksystem.websocket.RealtimeHub;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DesktopPublicDemoAuthTest {
    DesktopAuthMapper mapper;
    UserMapper users;
    PasswordEncoder passwords;
    RealtimeHub realtime;
    SystemSettingsService settings;
    DesktopAuthService service;
    UserAccount account;

    @BeforeEach void setup() {
        mapper = mock(DesktopAuthMapper.class);
        users = mock(UserMapper.class);
        passwords = mock(PasswordEncoder.class);
        realtime = mock(RealtimeHub.class);
        settings = mock(SystemSettingsService.class);
        service = new DesktopAuthService(mapper, users, passwords, realtime, mock(LoginAttemptService.class), settings);
        ReflectionTestUtils.setField(service, "publicDemo", true);
        account = new UserAccount();
        account.setId(42L);
        account.setUsername("demo.admin");
        account.setPassword("test-encoded");
        account.setActive(true);
        account.setOtpEnabled(true);
        when(users.findByUsername("demo.admin")).thenReturn(account);
        when(users.findById(42L)).thenReturn(account);
        when(users.findRolesByUserId(42L)).thenReturn(List.of("SUPER_ADMIN"));
        when(passwords.matches("test-password", "test-encoded")).thenReturn(true);
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void rejectsUnknownAccountsAndBadPasswordsWithoutCreatingSessionOrToken() {
        var request = new MockHttpServletRequest();
        // An account that does not exist in the demo database cannot log in (any ACTIVE account of the workspace can).
        assertThatThrownBy(() -> service.login("other-user", "test-password", "test-pc", true, request))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(401));
        assertThatThrownBy(() -> service.login("demo.admin", "wrong-password", "test-pc", false, request))
                .isInstanceOf(ResponseStatusException.class);
        account.setActive(false);
        assertThatThrownBy(() -> service.login("demo.admin", "test-password", "test-pc", false, request))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(request.getSession(false)).isNull();
        verify(mapper, never()).insertDeviceToken(any());
    }

    @Test void anyActiveWorkspaceAccountCanUseTheDesktopClient() {
        var colleague = new UserAccount();
        colleague.setId(77L); colleague.setUsername("visitor.kim"); colleague.setPassword("kim-encoded"); colleague.setActive(true);
        when(users.findByUsername("visitor.kim")).thenReturn(colleague);
        when(users.findRolesByUserId(77L)).thenReturn(List.of("EMPLOYEE"));
        when(passwords.matches("kim-password", "kim-encoded")).thenReturn(true);
        var request = new MockHttpServletRequest();
        var result = service.login("visitor.kim", "kim-password", "kim-pc", false, request);
        assertThat(result.authenticated()).isTrue();
        verify(mapper).insertDeviceToken(argThat(token -> token.getUserId().equals(77L)));
        // a wrong password for that account is still refused
        assertThatThrownBy(() -> service.login("visitor.kim", "wrong", "kim-pc", false, new MockHttpServletRequest()))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test void storesOnlyTokenHashForEightHoursWithoutKickingOtherDemoVisitorsOrOtpGate() throws Exception {
        var request = new MockHttpServletRequest();
        var before = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        var result = service.login("demo.admin", "test-password", "test-pc", true, request);
        var saved = ArgumentCaptor.forClass(DesktopDeviceToken.class);
        verify(mapper).insertDeviceToken(saved.capture());
        assertThat(saved.getValue().getExpiresAt()).isBetween(before.plusHours(8), LocalDateTime.now(ZoneId.of("Asia/Seoul")).plusHours(8));
        assertThat(saved.getValue().getTokenHash()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(result.token().getBytes(StandardCharsets.UTF_8))));
        assertThat(saved.getValue().getTokenHash()).isNotEqualTo(result.token());
        assertThat(request.getSession().getAttribute(DesktopAuthService.OTP_PENDING_SESSION)).isNull();
        verify(mapper, never()).findLatestActiveDeviceTokenByUserId(anyLong(), any());
        verify(mapper, never()).revokeDeviceTokensByUserId(anyLong(), any());
        verifyNoInteractions(realtime, settings);
    }

    @Test void refreshRequiresAnActiveAccountBeforeMarkingTokenOrCreatingSession() {
        var token = new DesktopDeviceToken(); token.setId(7L); token.setUserId(42L);
        when(mapper.findActiveDeviceToken(anyString(), any())).thenReturn(token);
        account.setActive(false);
        var rejected = new MockHttpServletRequest();
        assertThatThrownBy(() -> service.refresh("test-token", rejected)).isInstanceOf(ResponseStatusException.class);
        assertThat(rejected.getSession(false)).isNull();
        verify(mapper, never()).markDeviceTokenUsed(anyLong(), any());
        account.setActive(true);
        account.setUsername("visitor.kim"); // another workspace account may refresh its own token
        var accepted = new MockHttpServletRequest();
        assertThat(service.refresh("test-token", accepted).authenticated()).isTrue();
        verify(mapper).markDeviceTokenUsed(eq(7L), any());
        assertThat(accepted.getSession().getAttribute(DesktopAuthService.OTP_PENDING_SESSION)).isNull();
    }

    @Test void ssoRemainsBlockedEvenIfServiceIsCalledDirectly() {
        var request = new MockHttpServletRequest();
        assertThatThrownBy(() -> service.createSsoToken(new CustomUserDetails(account), "/org", request))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(403));
        assertThatThrownBy(() -> service.consumeSso("test-token", request)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(mapper);
        assertThat(request.getSession(false)).isNull();
    }
}
