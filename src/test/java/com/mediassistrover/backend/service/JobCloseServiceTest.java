package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.dto.job.request.JobRequests.*;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.*;
import org.springframework.security.access.AccessDeniedException;
import java.time.Clock;
import java.util.*;
import static com.mediassistrover.backend.service.JobCloseService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JobCloseServiceTest {
    private final JobRepository jobs=mock(JobRepository.class);
    private final JobEventRepository events=mock(JobEventRepository.class);
    private final RobotCommandOutboxRepository commands=mock(RobotCommandOutboxRepository.class);
    private final StaffOperationalScopePolicy scope=mock(StaffOperationalScopePolicy.class);
    private final DeliverySosHandoverService sos=mock(DeliverySosHandoverService.class);
    private final DeliveryReleasePolicy policy=mock(DeliveryReleasePolicy.class);
    private final JobCancellationService cancellations=mock(JobCancellationService.class);
    private final JobService service=mock(JobService.class);
    private final JobCloseService api=new JobCloseService(jobs,events,commands,scope,sos,policy,cancellations,service,new ObjectMapper(),Clock.systemUTC());
    private final UUID id=UUID.randomUUID();
    private final Job job=Job.builder().jobId(id).status(JobStatus.FAILED).stopStatus(JobStopStatus.RECOVERY_REQUIRED).build();
    private final Account actor=Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).status(AccountStatus.ACTIVE).build();
    private final AccountPrincipal principal=AccountPrincipal.fromAccount(actor);
    private final CloseRequest clear=new CloseRequest("Goods recovered, lid closed and locked",true);
    private final List<JobEvent> log=new ArrayList<>();
    @Test void adminReasonOnlyRequestsStopOnceAndNeverAttestsCargo() throws Exception {
        actor.setRole(Role.ADMIN);
        job.setStatus(JobStatus.RECOVERY_REQUIRED);
        var request=new ObjectMapper().readValue("{\"reason\":\"Check MOVE\"}",CloseRequest.class);
        assertEquals(Boolean.FALSE,request.cargoRecoveryConfirmed());
        assertFalse(api.close(id,"close-001",request,principal,null).closed());
        api.close(id,"close-001",request,principal,null);
        verify(cancellations,times(1)).cancel(job,actor,"Check MOVE",null,true);
        verifyNoInteractions(service);
        when(scope.canAccessJob(job,principal)).thenReturn(false);
        assertThrows(AccessDeniedException.class,()->api.close(id,"close-001",request,principal,null));
    }
    @BeforeEach void setup(){
        when(jobs.lockById(id)).thenReturn(Optional.of(job));
        when(jobs.findById(id)).thenReturn(Optional.of(job));
        when(scope.requireCurrentStaffOrAdmin(principal)).thenReturn(actor);
        when(scope.canAccessJob(job,principal)).thenReturn(true);
        when(policy.requiresReconciliation(job)).thenReturn(true);
        when(policy.canConfirm(job)).thenReturn(true);
        when(policy.settled(eq(job),anyList())).thenReturn(true);
        when(events.findByJobJobIdAndEventType(id,"JOB_CLOSE_REQUESTED")).thenReturn(log);
        when(events.save(any(JobEvent.class))).thenAnswer(i->{log.add(i.getArgument(0));return i.getArgument(0);});
    }
    @Test void activeCargoIsNotMarkedClearedAndCannotBeReleasedByAConfirmation(){
        job.setStatus(JobStatus.RUNNING);job.setStopStatus(null);
        assertEquals(Cargo.LOADED,api.status(id,principal).cargoStatus());
        assertThrows(BusinessRuleException.class,()->api.close(id,"request-0",clear,principal,null));
        verifyNoInteractions(service,cancellations);
    }
    @Test void heartbeatTimeoutPreservesCancelledAndFailedHeldJobs(){
        var svc=mock(com.mediassistrover.backend.service.impl.RobotServiceImpl.class,CALLS_REAL_METHODS);
        var robot=Robot.builder().robotId(UUID.randomUUID()).status(RobotStatus.ERROR).build();
        var cancelled=Job.builder().status(JobStatus.CANCELLED).stopStatus(JobStopStatus.PENDING).build();
        var repo=mock(RobotRepository.class);
        var settings=mock(RuntimeSettingService.class);
        when(settings.getLong(anyString(),anyLong(),anyLong(),anyLong())).thenReturn(15L);
        when(repo.findByStatusNotAndLastHeartbeatAtLessThanEqual(eq(RobotStatus.OFFLINE),any())).thenReturn(List.of(robot));
        when(jobs.lockRobotJobs(eq(robot.getRobotId()),any())).thenReturn(List.of(job,cancelled));
        Map.of("robotRepository",repo,"jobRepository",jobs,"clock",Clock.systemUTC(),"runtimeSettingService",settings,
                "statusHistoryRepository",mock(RobotStatusHistoryRepository.class),
                "operationsProperties",mock(com.mediassistrover.backend.config.OperationsProperties.class),
                "applicationEvents",mock(org.springframework.context.ApplicationEventPublisher.class))
            .forEach((field,value)->org.springframework.test.util.ReflectionTestUtils.setField(svc,field,value));
        assertEquals(1,svc.markHeartbeatTimeoutsOffline());
        assertEquals(RobotStatus.OFFLINE,robot.getStatus());
        assertEquals(JobStatus.CANCELLED,cancelled.getStatus());
        assertEquals(JobStopStatus.PENDING,cancelled.getStopStatus());
        assertEquals(JobStatus.FAILED,job.getStatus());
        assertTrue(job.stopOutstanding());
    }
    @Test void failedReturnNeedsCargoNotMoreMotion(){
        State state=api.status(id,principal);
        assertFalse(state.closed());
        assertEquals(Motion.STOPPED,state.motionStatus());
        assertEquals(Cargo.WAITING_STAFF,state.cargoStatus());
        assertEquals(Action.CONFIRM_CARGO_RECOVERY,state.nextAction());
        assertFalse(state.mqttPending());
        verifyNoInteractions(service,cancellations);
    }
    @Test void frozenConfirmationCannotClearLaterOnRetry(){
        when(policy.canConfirm(job)).thenReturn(false);
        assertEquals(Action.WAIT_PI,api.status(id,principal).nextAction());
        assertThrows(BusinessRuleException.class,()->api.close(id,"request-1",clear,principal,null));
        verifyNoInteractions(service,cancellations);
    }
    @Test void unconfirmedStopBlocksCargoEvenWithLivePi(){
        when(policy.settled(eq(job),anyList())).thenReturn(false);
        assertEquals(Action.REVIEW_OPERATION,api.status(id,principal).nextAction());
        assertThrows(BusinessRuleException.class,()->api.close(id,"request-2",clear,principal,null));
        assertTrue(log.isEmpty());
        verifyNoInteractions(service,cancellations);
    }
    @Test void sendOnceAndReadBackEvenIfHttpReplyWasLost(){
        job.setStatus(JobStatus.RUNNING);job.setStopStatus(null);
        CloseRequest req=new CloseRequest("Stop delivery",false);
        doAnswer(i->{job.setStatus(JobStatus.CANCELLED);job.setStopStatus(JobStopStatus.PENDING);return null;})
                .when(cancellations).cancel(job,actor,req.reason(),null,false);
        when(policy.settled(eq(job),anyList())).thenReturn(false);
        assertEquals(Action.WAIT_STOP,api.close(id,"request-3",req,principal,null).nextAction());
        when(policy.settled(eq(job),anyList())).thenReturn(true);
        job.setStopStatus(JobStopStatus.RECOVERY_REQUIRED);
        assertEquals(Action.CONFIRM_CARGO_RECOVERY,api.close(id,"request-3",req,principal,null).nextAction());
        assertThrows(ConflictException.class,()->api.close(id,"request-3",clear,principal,null));
        verify(cancellations,times(1)).cancel(job,actor,req.reason(),null,false);
        verifyNoInteractions(service);
    }
    @Test void dutyOnlyCanConfirmHeldCargoButCannotCancelActiveOperations(){
        when(scope.canAccessJob(job,principal)).thenReturn(false);
        assertThrows(AccessDeniedException.class,()->api.close(id,"request-4",clear,principal,null));
        when(sos.canRecoverCargo(job,principal)).thenReturn(true);
        assertThrows(AccessDeniedException.class,()->api.close(id,"request-4",new CloseRequest("cancel",false),principal,null));
        when(service.reconcile(eq(id),any(),eq(principal),isNull())).thenAnswer(i->{
            ReconcileJobRequest r=i.getArgument(1);
            assertEquals(ReconcileOutcome.RESUME_AS_FAILED,r.outcome());
            assertEquals(new DeliveryRecoveryConfirmation(true,true,true),r.deliveryRecovery());
            job.setStopStatus(JobStopStatus.CONFIRMED);
            when(policy.cleared(job)).thenReturn(true);
            when(policy.requiresReconciliation(job)).thenReturn(false);
            return null;
        });
        assertTrue(api.close(id,"request-5",clear,principal,null).closed());
        when(sos.canRecoverCargo(job,principal)).thenReturn(false);
        assertEquals(Cargo.RECOVERED,api.close(id,"request-5",clear,principal,null).cargoStatus());
        verify(service,times(1)).reconcile(eq(id),any(),eq(principal),isNull());
        verifyNoInteractions(cancellations);
    }
}
