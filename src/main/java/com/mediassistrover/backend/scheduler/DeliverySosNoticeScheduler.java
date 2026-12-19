package com.mediassistrover.backend.scheduler;

import com.mediassistrover.backend.repository.DeliveryRequestRepository;
import com.mediassistrover.backend.service.DeliverySosNoticeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name="app.operations.scheduler-enabled", havingValue="true", matchIfMissing=true)
public class DeliverySosNoticeScheduler {
    private final DeliveryRequestRepository deliveries;
    private final DeliverySosNoticeService notices;

    @org.springframework.transaction.event.TransactionalEventListener
    public void changed(com.mediassistrover.backend.service.DeliverySosHandoverService.CargoChanged change) {
        refresh(change.jobId());
    }

    private void refresh(java.util.UUID id) {
        try {
            notices.refresh(id);
        } catch (RuntimeException ex) {
            log.warn("Delivery SOS notification deferred for job {} ({})", id, ex.getClass().getSimpleName());
        }
    }

    // A shift may start/end with no API call. Recover missed changes after a restart as well.
    @Scheduled(fixedDelayString="${app.operations.delivery-sos-duty-scan-ms:2000}")
    public void run() {
        deliveries.findAwaitingSosJobIds().forEach(this::refresh);
    }
}
