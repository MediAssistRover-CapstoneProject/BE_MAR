package com.mediassistrover.backend.scheduler;

import com.mediassistrover.backend.ai.FallSnapshotService;
import com.mediassistrover.backend.repository.DetectionEventRepository;
import com.mediassistrover.backend.storage.S3ObjectStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;

/** Expire the private image only, retaining the incident, detection, and staff resolution history. */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "app.operations.scheduler-enabled", havingValue = "true", matchIfMissing = true)
public class FallSnapshotCleanup {
    private final DetectionEventRepository events;
    private final S3ObjectStorageService storage;
    private final Clock clock;

    @Scheduled(fixedDelayString = "PT15M", initialDelayString = "PT1M")
    @SchedulerLock(name = "fallSnapshotCleanup", lockAtMostFor = "PT12M")
    public void run() {
        var cutoff = clock.instant().minus(FallSnapshotService.RETENTION);
        for (var snapshot : events.expiredFallSnapshots(cutoff, PageRequest.of(0, 30))) {
            try {
                // Derive the private key from immutable ids, never from a client-supplied URL.
                storage.deletePrivateIfPresent(FallSnapshotService.key(snapshot.getRobotId(), snapshot.getEventId()));
                events.clearExpiredSnapshot(snapshot.getEventId(), snapshot.getEvidenceRef());
            } catch (RuntimeException failure) {
                log.warn("Fall snapshot cleanup deferred event={} cause={}",
                        snapshot.getEventId(), failure.getClass().getSimpleName());
            }
        }
    }
}
