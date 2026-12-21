package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.Job;
import com.mediassistrover.backend.entity.Robot;
import com.mediassistrover.backend.entity.RobotBatteryPolicy;
import com.mediassistrover.backend.dto.robot.response.RobotResponses.BatteryResponse;
import com.mediassistrover.backend.enums.JobStatus;
import com.mediassistrover.backend.repository.JobRepository;
import com.mediassistrover.backend.repository.RobotBatteryPolicyRepository;
import com.mediassistrover.backend.repository.RobotRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RobotBatteryArrivalTest {
    @Mock RobotRepository robots;
    @Mock JobRepository jobs;
    @Mock RobotBatteryPolicyRepository policies;
    @Mock RobotBatteryService batteries;
    @Mock BatteryAlertService alerts;
    @Mock Clock clock;
    @InjectMocks RobotBatteryPolicyService policy;
    private final UUID id=UUID.randomUUID(), jobId=UUID.randomUUID();
    private final RobotBatteryPolicy row=new RobotBatteryPolicy();
    private final Job returning=mock(Job.class);

    @BeforeEach void arrived() {
        row.setRobotId(id);
        row.setEpisodeId(UUID.randomUUID());
        row.setNotificationEpisodeId(row.getEpisodeId());
        row.setCriticalNotified(true);
        row.setLowNotified(true);
        row.setState("ARRIVED");
        row.setReturnJobId(jobId);
        row.setCriticalLatched(true);
        row.setReturnRequested(true);
        when(robots.findByIdForUpdate(id)).thenReturn(Optional.of(mock(Robot.class)));
        when(policies.findById(id)).thenReturn(Optional.of(row));
        when(clock.instant()).thenReturn(Instant.ofEpochSecond(100));
    }

    private void sample(int seconds, int percent) {
        var sample=mock(BatteryResponse.class);
        when(sample.fresh()).thenReturn(true);
        when(sample.estimateStatus()).thenReturn("ESTIMATED");
        when(sample.capturedAt()).thenReturn(Instant.ofEpochSecond(seconds));
        when(sample.batteryPercent()).thenReturn(BigDecimal.valueOf(percent));
        when(batteries.current(id)).thenReturn(sample);
        policy.observe(id);
    }

    @Test void arrivedAndRecoveredBelowWarningReleasesJobsButKeepsAlertHistory() {
        when(jobs.findById(jobId)).thenReturn(Optional.of(returning));
        when(returning.getStatus()).thenReturn(JobStatus.SUCCEEDED);
        sample(1,6);
        sample(5,7);
        assertTrue(policy.foregroundBlocked(id));
        sample(6,8);
        assertFalse(policy.foregroundBlocked(id));
        assertEquals("LOW",row.getState());
        assertTrue(row.isLowNotified() && row.isCriticalNotified());
        assertNotNull(row.getNotificationEpisodeId());
        assertNull(row.getReturnJobId());
        verifyNoInteractions(alerts);
    }

    @Test void criticalSampleBreaksRecoveryWindow() {
        when(jobs.findById(jobId)).thenReturn(Optional.of(returning));
        when(returning.getStatus()).thenReturn(JobStatus.SUCCEEDED);
        sample(1,7);
        sample(4,5);
        sample(7,8);
        assertTrue(policy.foregroundBlocked(id));
    }

    @Test void pendingStopKeepsHold() {
        when(jobs.findById(jobId)).thenReturn(Optional.of(returning));
        when(returning.getStatus()).thenReturn(JobStatus.SUCCEEDED);
        when(returning.stopOutstanding()).thenReturn(true);
        sample(1,10);
        sample(9,12);
        assertTrue(policy.foregroundBlocked(id));
    }

    @Test void voltageReboundInMotionDoesNotCancelReturn() {
        row.setState("RETURNING");
        sample(1,10);
        sample(9,13);
        assertTrue(policy.foregroundBlocked(id));
    }
}
