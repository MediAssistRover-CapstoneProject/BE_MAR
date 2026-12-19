package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.mapping.MappingLifecycleService;
import com.mediassistrover.backend.mqtt.MqttConnectionState;
import com.mediassistrover.backend.mqtt.MqttOperationControlService;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.scheduler.RobotTaskArbitrationScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Cross-service lifecycle with durable repository behavior, without a broker or hardware. */
class PatrolHandoffIntegrationTest {
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void recoveredSosDeliveryFailsButPatrolResumesOnlyWhenSafeAndNotManuallyPaused(boolean manualPause) {
        var f = new JobSuspensionServiceTest();
        UUID robotId = f.robot.getRobotId();
        var request = ServiceRequest.builder().serviceRequestId(UUID.randomUUID()).requestType(ServiceRequestType.DELIVERY)
                .status(ServiceRequestStatus.IN_PROGRESS).build();
        var delivery = Job.builder().jobId(UUID.randomUUID()).robot(f.robot).map(f.map).serviceRequest(request)
                .workflow(Workflow.builder().serviceType("DELIVERY").maxDurationSec(900).build())
                .schemaVersion(3).beOrchestrated(true).priority(80).queuedAt(f.now).status(JobStatus.QUEUED).build();
        Answer<List<Job>> owners = call -> {
            Collection<JobStatus> statuses = call.getArgument(1);
            return List.of(f.job, delivery).stream().filter(j -> statuses.contains(j.getStatus()) || j.stopOutstanding()).toList();
        };
        when(f.jobs.findByRobotRobotIdAndStatusIn(eq(robotId), any())).thenAnswer(owners);
        when(f.jobs.lockRobotJobs(eq(robotId), any())).thenAnswer(owners);
        when(f.jobs.findPatrolArbitrationRobotIds(any())).thenReturn(List.of(robotId));
        when(f.jobs.findById(delivery.getJobId())).thenReturn(Optional.of(delivery));
        when(f.holds.findByJobJobIdOrderByCreatedAt(f.job.getJobId())).thenAnswer(call -> List.copyOf(f.store.values()));
        var arbiter = new RobotTaskArbitrationService(f.jobs, f.holds, f.service, f.voices, f.incidents, f.media,
                f.wakeups, f.robots, f.localization, f.alerts, mock(PatrolWorkflowService.class));
        var scheduler = new RobotTaskArbitrationScheduler(f.jobs, arbiter);
        scheduler.reconcile();
        assertEquals(JobStatus.SUSPENDING, f.job.getStatus());
        f.move.setStatus(JobStepStatus.CANCELLED);
        f.move.setInterruptionReason("JOB_SUSPEND");
        when(f.commands.findByJobStepId(f.move.getJobStepId())).thenReturn(Optional.of(
                RobotCommandOutbox.builder().sendAttempts(1).physicalStopConfirmed(true).build()));
        f.service.settled(f.job);
        if (manualPause) f.service.request(f.job, "MANUAL", f.job.getJobId());
        assertTrue(arbiter.canStart(delivery));
        delivery.setStatus(JobStatus.RUNNING);
        delivery.setStartedAt(f.now);
        f.robot.setStatus(RobotStatus.BUSY);

        var cargo = DeliveryRequest.builder().serviceRequest(request).serviceRequestId(request.getServiceRequestId())
                .pickedUpAt(f.now).sosHandoverJobId(delivery.getJobId()).sosArrivedAt(f.now).build();
        var deliveries = mock(DeliveryRequestRepository.class);
        when(deliveries.findById(request.getServiceRequestId())).thenReturn(Optional.of(cargo));
        var release = new DeliveryReleasePolicy(deliveries, f.commands, f.robots, f.sessions, mock(MqttConnectionState.class),
                mock(AuditService.class), f.json, Clock.fixed(f.now, ZoneOffset.UTC),event->{},mock(AlertRepository.class));
        assertTrue(release.requiresReconciliation(delivery));
        scheduler.reconcile();
        assertEquals(JobStatus.SUSPENDED, f.job.getStatus());
        cargo.setSosRecoveredAt(f.now);
        cargo.setSosRecoveredBy(Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).build());
        finishVerifiedReturn(f, delivery, release);
        assertEquals(JobStatus.FAILED, delivery.getStatus());
        assertEquals(ServiceRequestStatus.FAILED, request.getStatus());
        assertNull(cargo.getDeliveredAt());
        assertEquals(RobotStatus.IDLE, f.robot.getStatus());

        var link = f.sessions.findById(robotId).orElseThrow();
        when(f.registry.fresh(link)).thenReturn(false);
        scheduler.reconcile();
        assertNotNull(f.store.get("JOB:" + delivery.getJobId()).getReleasedAt());
        assertEquals(JobStatus.SUSPENDED, f.job.getStatus());
        when(f.registry.fresh(link)).thenReturn(true);
        when(f.localization.localized(robotId, link)).thenReturn(false);
        scheduler.reconcile();
        assertEquals(JobStatus.SUSPENDED, f.job.getStatus());
        when(f.localization.localized(robotId, link)).thenReturn(true);
        scheduler.reconcile();
        if (manualPause) {
            assertEquals(JobStatus.SUSPENDED, f.job.getStatus());
            assertNull(f.store.get("MANUAL:" + f.job.getJobId()).getReleasedAt());
            f.service.release(f.job, "MANUAL", f.job.getJobId());
            scheduler.reconcile();
        }
        assertEquals(JobStatus.RUNNING, f.job.getStatus());
        assertEquals(RobotStatus.BUSY, f.robot.getStatus());
        assertSame(f.move, f.job.getSelectedJobStep());
        assertEquals(2, f.job.getPatrolRound());
        assertFalse(f.service.hasHolds(f.job));
    }

    private void finishVerifiedReturn(JobSuspensionServiceTest f, Job delivery, DeliveryReleasePolicy release) {
        var verify = JobStep.builder().jobStepId(UUID.randomUUID()).stepCodeSnapshot("VERIFY_SOS")
                .stepTypeSnapshot("INTERACT").status(JobStepStatus.SUCCEEDED).selectedAt(f.now).endedAt(f.now)
                .resultJson(f.json.createObjectNode().put("locked", true)).build();
        delivery.setSelectedJobStep(verify);
        var work = mock(WorkflowOrchestrationWorkRepository.class);
        var pending = new WorkflowOrchestrationWork();
        pending.setRequestedGeneration(1);
        when(work.findForUpdate(delivery.getJobId())).thenReturn(Optional.of(pending));
        when(f.jobs.lockById(delivery.getJobId())).thenReturn(Optional.of(delivery));
        var steps = mock(JobStepRepository.class);
        when(steps.findByJobId(delivery.getJobId())).thenReturn(List.of(verify));
        var transitions = mock(WorkflowRuntimeTransitionService.class);
        var route = new StaffQrDeliveryWorkflowFactory(f.json).build().graph().transitions().stream()
                .filter(t -> "VERIFY_SOS".equals(t.fromStepCode()) && !t.defaultTransition()).findFirst().orElseThrow();
        when(transitions.resolve(verify)).thenReturn(StepTransition.builder().terminalStatus(route.terminalStatus()).build());
        var orchestrator = mock(WorkflowOrchestratorService.class, CALLS_REAL_METHODS);
        Map.ofEntries(Map.entry("jobs", f.jobs), Map.entry("steps", steps), Map.entry("tasks", mock(JobTaskRepository.class)),
                Map.entry("work", work), Map.entry("transitions", transitions), Map.entry("suspension", f.service),
                Map.entry("mqttControl", mock(MqttOperationControlService.class)), Map.entry("deliveryRelease", release),
                Map.entry("mapping", mock(MappingLifecycleService.class)), Map.entry("events", mock(JobEventRepository.class)),
                Map.entry("updates", mock(ApplicationEventPublisher.class)), Map.entry("json", f.json),
                Map.entry("clock", Clock.fixed(f.now, ZoneOffset.UTC)))
                .forEach((name, value) -> ReflectionTestUtils.setField(orchestrator, name, value));
        orchestrator.advance(delivery.getJobId());
    }

    @Test void laterScheduledPatrolWaitsForPreviousCheckpointAndDoesNotBlockForeground(){
        var f=new JobSuspensionServiceTest();
        f.job.setStatus(JobStatus.SUSPENDED);
        f.job.setResumeRequested(true);
        f.job.setSuspendedMapAssetHash(f.map.getAssetHash());
        f.job.setPriority(1);
        f.robot.setStatus(RobotStatus.IDLE);
        var scheduled=Job.builder().jobId(UUID.randomUUID()).workflow(f.job.getWorkflow()).robot(f.robot)
                .map(f.map).status(JobStatus.QUEUED).schemaVersion(3).beOrchestrated(true)
                .priority(10).queuedAt(f.now).build();
        var foreground=Job.builder().jobId(UUID.randomUUID()).workflow(Workflow.builder().serviceType("NAVIGATION").build())
                .robot(f.robot).map(f.map).status(JobStatus.QUEUED).priority(5).queuedAt(f.now).build();
        var jobs=new ArrayList<>(List.of(f.job,scheduled,foreground));
        when(f.jobs.findByRobotRobotIdAndStatusIn(eq(f.robot.getRobotId()),any())).thenAnswer(i->{
            Collection<JobStatus> statuses=i.getArgument(1);
            return jobs.stream().filter(j->statuses.contains(j.getStatus())).toList();
        });
        var patrolWork=mock(PatrolWorkflowService.class);
        lenient().when(patrolWork.readyMap(f.job.getWorkflow(),f.robot,10,scheduled.getJobId())).thenReturn(f.map);
        var arbiter=new RobotTaskArbitrationService(f.jobs,f.holds,f.service,f.voices,f.incidents,f.media,f.wakeups,
                f.robots,f.localization,f.alerts,patrolWork);
        assertFalse(arbiter.canStart(scheduled));
        assertTrue(arbiter.canStart(foreground));
        assertFalse(f.service.tryResume(f.job));
        foreground.setStatus(JobStatus.SUCCEEDED);
        assertTrue(f.service.tryResume(f.job));
        assertEquals(JobStatus.RUNNING,f.job.getStatus());
        assertFalse(arbiter.patrolPublicationBlocked(f.job));
        assertFalse(arbiter.canStart(scheduled));
        f.job.setStatus(JobStatus.SUCCEEDED);
        f.robot.setStatus(RobotStatus.IDLE);
        assertTrue(arbiter.canStart(scheduled));
    }

    @Test void threeDeliveriesRunInQueueOrderAndPatrolWaitsUntilAllHaveSettled(){
        var f=new JobSuspensionServiceTest();
        f.job.setStatus(JobStatus.SUSPENDED);f.job.setPriority(5);f.job.setResumeRequested(true);
        f.job.setSuspendedMapAssetHash(f.map.getAssetHash());f.robot.setStatus(RobotStatus.IDLE);
        var deliveries=new ArrayList<Job>();
        for(int i=0;i<3;i++)deliveries.add(Job.builder().jobId(UUID.randomUUID()).robot(f.robot).map(f.map)
                .workflow(Workflow.builder().serviceType("DELIVERY").build()).status(JobStatus.QUEUED)
                .priority(80).queuedAt(f.now.plusSeconds(i)).schemaVersion(3).beOrchestrated(true).build());
        var all=new ArrayList<Job>(deliveries);all.add(f.job);
        when(f.jobs.findByRobotRobotIdAndStatusIn(eq(f.robot.getRobotId()),any())).thenAnswer(i->{
            Collection<JobStatus> statuses=i.getArgument(1);return all.stream().filter(j->statuses.contains(j.getStatus()) || j.stopOutstanding()).toList();
        });
        when(f.jobs.lockRobotJobs(eq(f.robot.getRobotId()),any())).thenAnswer(i->{
            Collection<JobStatus> statuses=i.getArgument(1);return all.stream().filter(j->statuses.contains(j.getStatus()) || j.stopOutstanding()).toList();
        });
        when(f.jobs.findById(any())).thenAnswer(i->all.stream().filter(j->j.getJobId().equals(i.getArgument(0))).findFirst());
        when(f.holds.findByJobJobIdOrderByCreatedAt(f.job.getJobId())).thenAnswer(i->new ArrayList<>(f.store.values()));
        var arbiter=new RobotTaskArbitrationService(f.jobs,f.holds,f.service,f.voices,f.incidents,f.media,f.wakeups,
                f.robots,f.localization,f.alerts,mock(PatrolWorkflowService.class));
        for(int i=0;i<3;i++) {
            arbiter.reconcileRobot(f.robot.getRobotId());
            assertEquals(JobStatus.SUSPENDED,f.job.getStatus());
            assertTrue(arbiter.canStart(deliveries.get(i)));
            for(int later=i+1;later<3;later++)assertFalse(arbiter.canStart(deliveries.get(later)));
            deliveries.get(i).setStatus(JobStatus.RUNNING);f.robot.setStatus(RobotStatus.BUSY);
            assertFalse(f.service.tryResume(f.job));
            // A terminal delivery with outstanding physical stop must still hold the queue.
            deliveries.get(i).setStatus(i==0?JobStatus.FAILED:JobStatus.SUCCEEDED);
            if(i==0) {
                deliveries.get(i).setStopStatus(JobStopStatus.RECOVERY_REQUIRED);f.robot.setStatus(RobotStatus.IDLE);
                assertFalse(arbiter.canStart(deliveries.get(1)));assertFalse(f.service.tryResume(f.job));
                deliveries.get(i).setStopStatus(JobStopStatus.CONFIRMED);
            }
            f.robot.setStatus(RobotStatus.IDLE);
        }
        arbiter.reconcileRobot(f.robot.getRobotId());
        assertEquals(JobStatus.RUNNING,f.job.getStatus());assertEquals(RobotStatus.BUSY,f.robot.getStatus());
        assertFalse(f.service.hasHolds(f.job));
    }

    @Test void confirmedStopHandsRobotToStaffThenResumesSamePatrolOnlyAfterEveryHoldClears(){
        var f=new JobSuspensionServiceTest();
        var events=mock(JobEventRepository.class);var updates=mock(ApplicationEventPublisher.class);
        var suspension=new JobSuspensionService(f.jobs,f.robots,f.holds,events,f.commands,f.sessions,f.registry,f.navigation,
            f.localization,f.wakeups,updates,f.json,Clock.fixed(f.now,ZoneOffset.UTC),f.voices,f.incidents,f.media,mock(com.mediassistrover.backend.repository.AlertRepository.class));
        var arbiter=new RobotTaskArbitrationService(f.jobs,f.holds,suspension,f.voices,f.incidents,f.media,f.wakeups,f.robots,f.localization,mock(com.mediassistrover.backend.repository.AlertRepository.class),mock(PatrolWorkflowService.class));
        var foreground=Job.builder().jobId(UUID.randomUUID()).workflow(Workflow.builder().serviceType("NAVIGATION").build())
            .robot(f.robot).map(f.map).status(JobStatus.QUEUED).priority(50).queuedAt(f.now).build();
        f.job.setPriority(1);f.job.setQueuedAt(f.now.minusSeconds(10));
        Map<UUID,Job> jobs=new LinkedHashMap<>();jobs.put(f.job.getJobId(),f.job);jobs.put(foreground.getJobId(),foreground);
        when(f.jobs.findByRobotRobotIdAndStatusIn(eq(f.robot.getRobotId()),any())).thenAnswer(i->{
            Collection<JobStatus> statuses=i.getArgument(1);return jobs.values().stream().filter(j->statuses.contains(j.getStatus())).toList();
        });
        when(f.jobs.lockRobotJobs(eq(f.robot.getRobotId()),any())).thenAnswer(i->{
            Collection<JobStatus> statuses=i.getArgument(1);return jobs.values().stream().filter(j->statuses.contains(j.getStatus())).toList();
        });
        when(f.jobs.findById(any())).thenAnswer(i->Optional.ofNullable(jobs.get(i.getArgument(0))));
        when(f.holds.findByJobJobIdOrderByCreatedAt(f.job.getJobId())).thenAnswer(i->new ArrayList<>(f.store.values()));
        UUID originalJob=f.job.getJobId();var target=f.move.getResolvedInputsJson().path("endpoint_id").asText();
        var execute=RobotCommandOutbox.builder().commandId(UUID.randomUUID()).sendAttempts(1).physicalStopConfirmed(false).state("STARTED").build();
        when(f.commands.findByJobStepId(f.move.getJobStepId())).thenReturn(Optional.of(execute));

        arbiter.reconcileRobot(f.robot.getRobotId());
        assertEquals(JobStatus.SUSPENDING,f.job.getStatus());assertEquals(RobotStatus.BUSY,f.robot.getStatus());
        assertFalse(arbiter.canStart(foreground));

        // A DB intent cannot free the robot; only the correlated physical stop does.
        assertThrows(com.mediassistrover.backend.exception.BusinessRuleException.class,()->suspension.settled(f.job));
        f.move.setStatus(JobStepStatus.CANCELLED);f.move.setInterruptionReason("JOB_SUSPEND");execute.setPhysicalStopConfirmed(true);
        var control=mock(MqttOperationControlService.class,CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(control,"commands",f.commands);ReflectionTestUtils.setField(control,"suspension",suspension);
        control.completeStopped(f.job,f.move,execute,"JOB_SUSPEND");
        assertEquals(JobStatus.SUSPENDED,f.job.getStatus());assertEquals(RobotStatus.IDLE,f.robot.getStatus());
        assertTrue(arbiter.canStart(foreground));

        foreground.setStatus(JobStatus.RUNNING);f.robot.setStatus(RobotStatus.BUSY);
        assertFalse(suspension.tryResume(f.job));
        UUID incident=UUID.randomUUID();suspension.request(f.job,"INCIDENT",incident);
        foreground.setStatus(JobStatus.SUCCEEDED);f.robot.setStatus(RobotStatus.IDLE);
        arbiter.reconcileRobot(f.robot.getRobotId());
        assertEquals(JobStatus.SUSPENDED,f.job.getStatus(),"Completed staff task does not clear a separate SOS hold");
        assertNotNull(f.store.get("JOB:"+foreground.getJobId()).getReleasedAt());
        suspension.release(f.job,"INCIDENT",incident);
        arbiter.reconcileRobot(f.robot.getRobotId());
        assertEquals(JobStatus.RUNNING,f.job.getStatus());assertEquals(RobotStatus.BUSY,f.robot.getStatus());
        assertEquals(originalJob,f.job.getJobId());assertSame(f.move,f.job.getSelectedJobStep());
        assertEquals(target,f.job.getSelectedJobStep().getResolvedInputsJson().path("endpoint_id").asText());
        assertEquals(2,f.job.getPatrolRound());assertNull(f.job.getEndedAt());
    }
}
