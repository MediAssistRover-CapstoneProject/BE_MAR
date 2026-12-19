package com.mediassistrover.backend.config;

import com.mediassistrover.backend.service.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.enums.JobStatus;
import com.mediassistrover.backend.exception.BusinessRuleException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import java.util.concurrent.*;

@Component @RequiredArgsConstructor @Slf4j
@ConditionalOnProperty(name="app.operations.scheduler-enabled",havingValue="true",matchIfMissing=true)
public class WorkflowOrchestrationScheduler {
    private final WorkflowOrchestrationWorkRepository work;
    private final WorkflowOrchestratorService orchestrator;
    private final JobRepository jobs;
    private final OrchestrationWorkService wakeups;
    private final JobUiEventStream uiEvents;
    private final RobotRealtimeEventStream robotEvents;
    private final java.time.Clock clock;
    private final ExecutorService voiceStops=new ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16),Thread.ofPlatform().daemon().name("mar-patrol-voice-stop").factory());

    // AFTER_COMMIT keeps the durable work and the hold visible to a fresh transaction.
    // The periodic scheduler remains responsible for retries and rejection handling.
    @TransactionalEventListener
    public void onVoiceStop(JobSuspensionService.VoicePatrolStop event) {
        try {
            voiceStops.execute(()->{
                try { orchestrator.advanceVoiceStop(event); }
                catch(RuntimeException ex) {
                    log.warn("Voice stop for Job {} deferred to scheduled work",event.jobId(),ex);
                }
            });
        } catch(RejectedExecutionException ex) {
            log.warn("Voice stop queue busy for Job {}, using scheduled work",event.jobId());
        }
    }

    // Queue only a hint after commit. The generation row and Job lock still own
    // execution, including when the periodic scan races this thread.
    private final java.util.Set<java.util.UUID> queued=ConcurrentHashMap.newKeySet();
    private final ExecutorService steps=new ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),Thread.ofPlatform().daemon().name("mar-step-ready").factory());

    @TransactionalEventListener
    public void onRequested(OrchestrationWorkService.Requested request) {
        var id=request.jobId();
        if(!queued.add(id))return;
        try {
            steps.execute(()->{
                // Remove before advancing so a new generation emitted by this
                // advance or a concurrent ACK can queue the next transaction.
                queued.remove(id);
                try {orchestrator.advance(id);}
                catch(RuntimeException ex) {
                    log.warn("Job {} deferred to durable scheduler ({})",id,ex.getClass().getSimpleName());
                }
            });
        } catch(RejectedExecutionException ex) {
            queued.remove(id); // Durable scan owns retries and rejection decisions.
        }
    }

    @jakarta.annotation.PreDestroy
    void stopVoiceExecutor(){voiceStops.shutdown();steps.shutdown();}

    @Scheduled(fixedDelayString="${app.workflow.orchestration-delay-ms:500}")
    public void runPending() {
        for (var id:work.findPending(PageRequest.of(0,32))) {
            try { orchestrator.advance(id); }
            catch (BusinessRuleException ex) { orchestrator.reject(id,ex.getMessage()); }
            catch (RuntimeException ex) { log.error("Orchestration transaction failed for Job {}; durable work will retry",id,ex); }
        }
    }
    @Scheduled(fixedDelayString="${app.workflow.deadline-check-ms:1000}")
    public void checkDeadlines() {
        for (var id:jobs.findReadyBeJobIds(PageRequest.of(0,100))) wakeups.request(jobs.findById(id).orElseThrow());
        // A restart restores waiting server steps from DB; their deadlines do not depend on an in-memory timer.
        int page=0;
        java.util.List<JobRepository.DeadlineCandidate> batch;
        do {
            batch=jobs.findBeDeadlineCandidates(PageRequest.of(page++,100));
            var now=java.time.Instant.now(clock);
            for (var job:batch) if(needsDeadlineWork(job,now))wakeups.request(jobs.findById(job.getJobId()).orElseThrow());
        } while (batch.size()==100);
    }
    static boolean needsDeadlineWork(JobRepository.DeadlineCandidate job,java.time.Instant now) {
        java.time.Instant started=job.getPatrolRoundStartedAt()==null?job.getStartedAt():job.getPatrolRoundStartedAt();
        long paused=job.getSuspendedDurationMs()==null?0:job.getSuspendedDurationMs();
        long baseline=job.getPatrolRoundSuspendedBaseMs()==null?0:job.getPatrolRoundSuspendedBaseMs();
        if(job.getCancelRequestedAt()!=null||job.getInterruptionRequestedAt()!=null||job.getStartedAt()==null||job.getMaxDurationSec()==null
            ||!started.plusSeconds(job.getMaxDurationSec()).plusMillis(Math.max(0,paused-baseline)).isAfter(now))return true;
        if(job.getStepType()==null||!java.util.Set.of("MOVE","CONTROL_HARDWARE","EXECUTE_SENSING","INTERACT").contains(job.getStepType()))return true;
        if(job.getStepStatus()==com.mediassistrover.backend.enums.JobStepStatus.PENDING
            &&job.getCommandState()!=null&&java.util.Set.of("PENDING","PUBLISHING","PUBLISHED","ACKNOWLEDGED").contains(job.getCommandState())
            &&job.getCommandExpiresAt()!=null&&job.getCommandExpiresAt().isAfter(now))return false;
        if(job.getStepStatus()!=com.mediassistrover.backend.enums.JobStepStatus.RUNNING)return true;
        // Completion/error/cancel events wake the graph immediately. An unchanged
        // physical step only needs the deadline scan when its real timeout is due.
        return job.getStepStartedAt()==null||job.getStepTimeoutSec()==null
            ||!job.getStepStartedAt().plusSeconds(job.getStepTimeoutSec()).isAfter(now);
    }
    @Scheduled(fixedDelay=20_000)
    public void heartbeatUi() { uiEvents.heartbeat(); robotEvents.heartbeat(); }
}
