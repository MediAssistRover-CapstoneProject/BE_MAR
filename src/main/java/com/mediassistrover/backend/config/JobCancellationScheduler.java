package com.mediassistrover.backend.config;
import com.mediassistrover.backend.repository.JobRepository;
import com.mediassistrover.backend.service.JobCancellationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Component @RequiredArgsConstructor @Slf4j
@ConditionalOnProperty(name="app.operations.scheduler-enabled",havingValue="true",matchIfMissing=true)
public class JobCancellationScheduler {
    private final JobRepository jobs;
    private final JobCancellationService cancellations;
    private final java.util.concurrent.ExecutorService stopWorker=new java.util.concurrent.ThreadPoolExecutor(
            1,1,30,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.ArrayBlockingQueue<>(32),
            Thread.ofPlatform().daemon().name("mar-job-stop").factory());
    @org.springframework.transaction.event.TransactionalEventListener
    public void afterStop(JobCancellationService.StopReceived receipt) {
        try {
            stopWorker.execute(()->{
                try {cancellations.advance(receipt.jobId());}
                catch(RuntimeException ex){log.warn("Stop for {} deferred to regular retry",receipt.jobId());}
            });
        } catch(java.util.concurrent.RejectedExecutionException ex){
            log.warn("Stop queue full, scheduler will retry {}",receipt.jobId());
        }
    }
    @jakarta.annotation.PreDestroy void shutdown(){stopWorker.shutdown();}
    @Scheduled(fixedDelayString="${app.workflow.cancellation-check-ms:1000}")
    public void reconcile() {
        // Snapshot IDs first: settled rows disappear while processing, so offset pagination would skip them.
        for(var id:jobs.findOutstandingCancellationIds(org.springframework.data.domain.Pageable.unpaged()))
            try {cancellations.advance(id);} catch(RuntimeException e) {log.warn("Cancellation retry job={} code={}",id,e.getClass().getSimpleName());}
    }
}
