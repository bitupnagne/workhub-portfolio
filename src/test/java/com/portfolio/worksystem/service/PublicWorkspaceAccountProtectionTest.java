package com.portfolio.worksystem.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.portfolio.worksystem.dto.PasswordChangeForm;
import com.portfolio.worksystem.dto.UserForm;
import com.portfolio.worksystem.dto.UserUpdateForm;
import com.portfolio.worksystem.mapper.EmpGradeMapper;
import com.portfolio.worksystem.mapper.TeamMapper;
import com.portfolio.worksystem.mapper.UserMapper;
import com.portfolio.worksystem.model.Team;
import com.portfolio.worksystem.model.UserAccount;
import com.portfolio.worksystem.security.CustomUserDetails;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

class PublicWorkspaceAccountProtectionTest {
    UserMapper users = mock(UserMapper.class);
    TeamMapper teams = mock(TeamMapper.class);
    PasswordEncoder encoder = mock(PasswordEncoder.class);
    PresenceCacheService cache = mock(PresenceCacheService.class);
    PanelRefreshPublisher publisher = mock(PanelRefreshPublisher.class);
    UserChangeLogService logs = mock(UserChangeLogService.class);
    OrganizationService organization = new OrganizationService(teams, users, mock(EmpGradeMapper.class), encoder, publisher, cache, logs);
    AccountService accounts = new AccountService(users, encoder, publisher, logs, mock(PortfolioStorageBudget.class));
    CustomUserDetails actor = new CustomUserDetails(account(99L, "workspace.owner", "SUPER_ADMIN", "SYSTEM_ADMIN"));

    @BeforeEach void setup() {
        ReflectionTestUtils.setField(organization, "publicDemo", true);
        ReflectionTestUtils.setField(organization, "initialPassword", "test-initial-password");
        ReflectionTestUtils.setField(accounts, "publicDemo", true);
        when(cache.orgTree()).thenReturn(List.of());
        when(encoder.encode(anyString())).thenReturn("encoded-test-password");
    }

    @ParameterizedTest @ValueSource(strings = {"demo.admin", "demo.user102", "DEMO.ADMIN"})
    void sharedCredentialsCannotBeResetChangedDeactivatedDeletedOrGrantedNewRoles(String username) {
        UserAccount shared = account(5L, username, "EMPLOYEE");
        when(users.findById(5L)).thenReturn(shared);
        assertThatThrownBy(() -> organization.resetPassword(5L, actor)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> organization.deleteUser(5L, actor)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> organization.updateUser(form(5L, false), actor)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> organization.setUserAdminRole(5L, "SYSTEM_ADMIN", true, actor)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> accounts.changePassword(new CustomUserDetails(shared), passwordForm())).isInstanceOf(BusinessException.class);
        verify(users, never()).updatePassword(anyLong(), anyString());
        verify(users, never()).deactivateUser(anyLong());
        verify(users, never()).updateUser(any());
        verify(users, never()).addRole(anyLong(), anyString());
    }

    @Test void sharedAccountProfileCanBeEditedWithoutChangingItsLoginIdentityOrActiveStatus() {
        UserAccount shared = account(5L, "demo.admin", "SUPER_ADMIN");
        when(users.findById(5L)).thenReturn(shared);
        organization.updateUser(form(5L, true), actor);
        verify(users).updateUser(shared);
        assertThat(shared.getUsername()).isEqualTo("demo.admin");
        assertThat(shared.getPassword()).isEqualTo("old-hash");
        assertThat(shared.getActive()).isTrue();
        assertThat(shared.getName()).isEqualTo("Edited profile");
        assertThat(shared.getRoles()).containsExactly("SUPER_ADMIN");
    }

    @Test void ordinaryStaffCreationEditingResetAndDeletionStillReachPersistence() {
        Team team = team();
        when(teams.findById(7L)).thenReturn(team);
        doAnswer(invocation -> { ((UserAccount) invocation.getArgument(0)).setId(5L); return null; }).when(users).insertUser(any());
        organization.createUser(new UserForm("new.employee", null, "New employee", 7L, "Development", null, null, null, null, null, null, false), actor);
        verify(users).insertUser(argThat(user -> "new.employee".equals(user.getUsername()) && "encoded-test-password".equals(user.getPassword())));
        verify(users).addRole(5L, "EMPLOYEE");
        UserAccount employee = account(5L, "new.employee", "EMPLOYEE");
        when(users.findById(5L)).thenReturn(employee);
        when(users.findRolesByUserId(5L)).thenReturn(List.of("EMPLOYEE"));
        organization.updateUser(form(5L, true), actor);
        organization.resetPassword(5L, actor);
        organization.deleteUser(5L, actor);
        verify(users).updateUser(employee);
        verify(users).updatePassword(5L, "encoded-test-password");
        verify(users).updateMustChangePassword(5L, true);
        verify(users).deactivateUser(5L);
    }

    @Test void ordinaryFirstPasswordChangePersistsAndClearsTheForcedChangeFlag() {
        UserAccount employee = account(5L, "new.employee", "EMPLOYEE");
        employee.setMustChangePassword(true);
        when(users.findById(5L)).thenReturn(employee);
        when(encoder.matches("current-test-password", "old-hash")).thenReturn(true);
        accounts.changePassword(new CustomUserDetails(employee), passwordForm());
        verify(users).updatePassword(5L, "encoded-test-password");
        verify(users).updateMustChangePassword(5L, false);
    }

    @Test void sharedRoleCannotBeChangedIndirectlyThroughOrganizationLeadership() {
        Team team = team(); team.setLeaderUserId(5L);
        when(teams.findById(7L)).thenReturn(team);
        when(users.findById(5L)).thenReturn(account(5L, "demo.admin", "TEAM_LEADER"));
        assertThatThrownBy(() -> organization.assignOrganizationLeader(7L, null, actor)).isInstanceOf(BusinessException.class);
        verify(teams, never()).updateTeamLeader(anyLong(), any());
        verify(teams, never()).updateTeamLeaderRole(anyLong(), any());
    }

    @Test void publicWorkspaceStillRejectsOtpChangesForOrdinaryAccounts() {
        assertThatThrownBy(() -> organization.resetOtp(5L, actor)).isInstanceOf(BusinessException.class);
        verify(users, never()).updateOtp(anyLong(), any(), anyBoolean());
    }

    @Test void protectedNamesDoNotRestrictOriginalNonPublicInstallations() {
        ReflectionTestUtils.setField(accounts, "publicDemo", false);
        UserAccount account = account(5L, "demo.admin", "EMPLOYEE");
        when(users.findById(5L)).thenReturn(account);
        when(encoder.matches("current-test-password", "old-hash")).thenReturn(true);
        accounts.changePassword(new CustomUserDetails(account), passwordForm());
        verify(users).updatePassword(5L, "encoded-test-password");
    }

    private static UserAccount account(Long id, String username, String... roles) {
        UserAccount account = new UserAccount(); account.setId(id); account.setUsername(username);
        account.setName("Original profile"); account.setPassword("old-hash"); account.setActive(true); account.setRoles(List.of(roles));
        return account;
    }
    private static Team team() {
        Team team = new Team(); team.setId(7L); team.setNodeType("TEAM"); team.setActive(true); return team;
    }
    private static UserUpdateForm form(Long id, boolean active) {
        return new UserUpdateForm(id, null, "Edited profile", null, "Development", "101", null, "Developer", null, "profile@example.test", null, null, null, active, false);
    }
    private static PasswordChangeForm passwordForm() {
        return new PasswordChangeForm("current-test-password", "Updated-Test!2026", "Updated-Test!2026");
    }
}
