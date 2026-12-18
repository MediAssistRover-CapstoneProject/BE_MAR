package com.mediassistrover.backend.ai;

import com.mediassistrover.backend.entity.FallObservation;
import com.mediassistrover.backend.entity.Job;
import com.mediassistrover.backend.entity.Robot;
import com.mediassistrover.backend.repository.FallObservationRepository;
import com.mediassistrover.backend.repository.JobRepository;
import com.mediassistrover.backend.repository.RobotRepository;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.validation.DeviceResourceScopePolicy;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FallObservationLockTest {
    private final UUID id=UUID.randomUUID(), robotId=UUID.randomUUID(), jobId=UUID.randomUUID();
    private final Instant now=Instant.parse("2026-12-18T04:16:16Z");
    private final Clock clock=Clock.fixed(now, ZoneOffset.UTC);
    private final DevicePrincipal device=new DevicePrincipal(robotId,"mar",3,"device",now.plusSeconds(60));
    private final FallObservationRepository observations=mock(FallObservationRepository.class);
    private final RobotRepository robots=mock(RobotRepository.class);
    private final JobRepository jobs=mock(JobRepository.class);
    private final FallObservationRepository.Owner owner=mock(FallObservationRepository.Owner.class);
    private final Robot robot=Robot.builder().robotId(robotId).robotCode("mar").deviceTokenVersion(3).deviceSecretHash("set").build();
    private final FallObservation observed=FallObservation.builder().observationId(id).robotId(robotId)
            .jobId(jobId).state(FallObservation.State.EXPIRED).completionReason("LEASE_EXPIRED").build();
    private final FallObservationService service=new FallObservationService(observations,jobs,robots,
            null,null,null,new DeviceResourceScopePolicy(robots,clock),null,null,null,null,null,clock);

    FallObservationLockTest() {
        when(owner.getRobotId()).thenReturn(robotId);
        when(owner.getJobId()).thenReturn(jobId);
        when(observations.findOwner(id)).thenReturn(Optional.of(owner));
        when(jobs.lockById(jobId)).thenReturn(Optional.of(Job.builder().jobId(jobId).robot(robot).build()));
        when(robots.findByIdForUpdate(robotId)).thenReturn(Optional.of(robot));
        when(observations.lock(id)).thenReturn(Optional.of(observed));
    }

    @Test void getAndCompleteUseTheLockedVersionsEvenIfTheSchedulerAlreadyFinished() {
        assertEquals(FallObservation.State.EXPIRED, service.get(id,device).state());
        var late=new FallObservationService.Complete(FallObservationService.Outcome.CLEAR,null);
        assertEquals("LEASE_EXPIRED",service.complete(id,late,device).completionReason());
        var order=inOrder(observations,jobs,robots);
        for(int i=0;i<2;i++) {
            order.verify(observations).findOwner(id);
            order.verify(jobs).lockById(jobId);
            order.verify(robots).findByIdForUpdate(robotId);
            order.verify(observations).lock(id);
        }
        verify(robots,never()).findById(any());
        verify(observations,never()).findById(any());
    }

    @Test void rotatedDeviceTokenIsRejectedBeforeObservationMutation() {
        robot.setDeviceTokenVersion(4);
        assertThrows(AccessDeniedException.class,()->service.get(id,device));
        verify(robots).findByIdForUpdate(robotId);
        verify(observations,never()).lock(any());
    }

    @Test void requestLocksJobBeforeReadingDeviceAndRejectsRevocation() {
        var input=new FallObservationService.Request(id,UUID.randomUUID(),UUID.randomUUID(),jobId,UUID.randomUUID(),
                "move",now,1,"LOW_HORIZONTAL_POSTURE",1.1,"frame");
        robot.setDeviceSecretHash(null);
        assertThrows(AccessDeniedException.class,()->service.request(input,device));
        var order=inOrder(jobs,robots);
        order.verify(jobs).lockById(jobId);
        order.verify(robots).findByIdForUpdate(robotId);
        verify(robots,never()).findById(any());
        verifyNoInteractions(observations);
    }

    @Test void expiredOrForeignDeviceCannotAcquireJobLock() {
        var expired=new DevicePrincipal(robotId,"mar",3,"device",now);
        assertThrows(AccessDeniedException.class,()->service.get(id,expired));
        when(owner.getRobotId()).thenReturn(UUID.randomUUID());
        assertThrows(AccessDeniedException.class,()->service.get(id,device));
        verifyNoInteractions(jobs,robots);
    }

    @Test void lockedObservationMustMatchInitialScope() {
        observed.setRobotId(UUID.randomUUID());
        assertThrows(AccessDeniedException.class,()->service.get(id,device));
    }
}
