package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.Account;
import com.mediassistrover.backend.entity.EmergencyIncident.SosRoutingStatus;
import com.mediassistrover.backend.entity.FacilityMap;
import com.mediassistrover.backend.entity.MappingSession;
import com.mediassistrover.backend.entity.Robot;
import com.mediassistrover.backend.entity.RobotBatteryPolicy;
import com.mediassistrover.backend.enums.AccountStatus;
import com.mediassistrover.backend.enums.MapStatus;
import com.mediassistrover.backend.enums.Role;
import com.mediassistrover.backend.enums.RobotStatus;
import com.mediassistrover.backend.repository.EndpointRepository;
import com.mediassistrover.backend.repository.JobRepository;
import com.mediassistrover.backend.repository.MappingSessionRepository;
import com.mediassistrover.backend.repository.RobotBatteryPolicyRepository;
import com.mediassistrover.backend.repository.RobotRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.security.access.AccessDeniedException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RobotBatteryTestPermissionTest {
    @Mock RobotRepository robots;
    @Mock JobRepository jobs;
    @Mock RobotBatteryPolicyRepository policies;
    @Mock RobotBatteryService batteries;
    @Mock EndpointRepository endpoints;
    @Mock NavigationSessionService navigation;
    @Mock StaffOperationalScopePolicy staffScope;
    @Mock SosResponderRouting sosRouting;
    @Mock DeliveryReleasePolicy delivery;
    @Mock MappingSessionRepository mapping;
    @Mock AuditService audit;
    @Mock Clock clock;
    @InjectMocks RobotBatteryPolicyService service;

    private final UUID robotId = UUID.randomUUID();
    private final FacilityMap map = FacilityMap.builder().mapId(UUID.randomUUID()).status(MapStatus.ACTIVE).build();
    private final Robot robot = Robot.builder().robotId(robotId).status(RobotStatus.IDLE).currentMap(map).build();
    private final Instant now = Instant.parse("2026-12-04T08:00:00Z");
    private final Account staff = Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF)
            .status(AccountStatus.ACTIVE).build();
    private AccountPrincipal principal;

    @BeforeEach void setUp() {
        principal = AccountPrincipal.fromAccount(staff);
        when(staffScope.requireCurrentStaffOrAdmin(principal)).thenReturn(staff);
    }

    @Test void grantForAnotherRobotDoesNotPermitPreviewOrExecution() {
        when(robots.findById(robotId)).thenReturn(Optional.of(robot));
        staff.setBatteryTestRobotIds(Set.of(UUID.randomUUID()));
        assertThrows(AccessDeniedException.class, () -> service.test(robotId, request(true), principal, null));
        assertThrows(AccessDeniedException.class, () -> service.test(robotId, request(false), principal, null));
        verifyNoInteractions(policies, jobs, sosRouting);
    }

    @Test void designatedOnDutyResponderCanPreviewWithoutWriting() {
        when(robots.findById(robotId)).thenReturn(Optional.of(robot));
        staff.setBatteryTestRobotIds(Set.of(robotId));
        when(clock.instant()).thenReturn(now);
        when(sosRouting.resolve(map, now, null)).thenReturn(
                new SosResponderRouting.Assignment(SosRoutingStatus.ASSIGNED, staff, null, null, "READY"));
        when(mapping.findByRobotIdAndPotentiallyOpenTrue(robotId)).thenReturn(List.of(new MappingSession()));
        var preview = service.test(robotId, request(true), principal, null);
        assertTrue(preview.dryRun());
        assertTrue(preview.wouldReturn());
        assertTrue(preview.canRunBatteryTest());
        assertEquals("MAPPING_ACTIVE", preview.blockedReason());
        verifyNoInteractions(audit);
        verify(jobs, never()).lockRobotJobs(any(), any());
        verify(policies, never()).save(any());
    }

    @Test void staffWithGrantButOffDutyCannotRunTest() {
        when(robots.findById(robotId)).thenReturn(Optional.of(robot));
        staff.setBatteryTestRobotIds(Set.of(robotId));
        when(clock.instant()).thenReturn(now);
        when(sosRouting.resolve(map, now, null)).thenReturn(
                new SosResponderRouting.Assignment(SosRoutingStatus.NO_ACTIVE_SHIFT, null, null, null, "NO_CHECKED_IN_STAFF"));
        assertThrows(AccessDeniedException.class, () -> service.test(robotId, request(false), principal, null));
        verifyNoInteractions(policies, jobs);
    }

    @Test void staffCannotEndAnotherOperatorsTestButCanEndOwnAfterShift() {
        staff.setBatteryTestRobotIds(Set.of(robotId));
        when(robots.findByIdForUpdate(robotId)).thenReturn(Optional.of(robot));
        var row = new RobotBatteryPolicy();
        row.setEpisodeId(UUID.randomUUID());
        row.setReturnSource("TEST");
        row.setTestActorId(UUID.randomUUID());
        when(policies.findById(robotId)).thenReturn(Optional.of(row));
        assertThrows(AccessDeniedException.class, () -> service.endTest(robotId, principal, null));
        row.setTestActorId(staff.getAccountId());
        assertTrue(service.endTest(robotId, principal, null));
        assertEquals("NORMAL", row.getState());
        verifyNoInteractions(sosRouting);
    }

    private RobotBatteryPolicyService.TestRequest request(boolean dryRun) {
        return new RobotBatteryPolicyService.TestRequest(BigDecimal.valueOf(5), dryRun, null, 30);
    }
}
