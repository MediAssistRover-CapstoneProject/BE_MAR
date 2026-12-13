package com.mediassistrover.backend.scheduler;

import com.mediassistrover.backend.repository.EmergencyIncidentRepository;
import com.mediassistrover.backend.service.SosEscalationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Clock;

@Component @RequiredArgsConstructor @Slf4j
@ConditionalOnProperty(name="app.operations.scheduler-enabled", havingValue="true", matchIfMissing=true)
public class SosEscalationScheduler {
    private final EmergencyIncidentRepository incidents;
    private final SosEscalationService service;
    private final Clock clock;

    @Scheduled(fixedDelayString="${app.operations.sos-escalation-scan-ms:5000}")
    public void run() {
        for (var id : incidents.findSosNeedingEscalation(clock.instant(), PageRequest.of(0, 100))) {
            try { service.escalate(id); }
            catch (RuntimeException e) { log.warn("Could not escalate SOS {}", id, e); }
        }
    }
}
