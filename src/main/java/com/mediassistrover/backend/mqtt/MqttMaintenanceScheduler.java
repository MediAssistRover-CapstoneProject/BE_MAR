package com.mediassistrover.backend.mqtt;

import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.service.QrVerificationService;
import com.mediassistrover.backend.service.NavigationSessionService;
import com.mediassistrover.backend.entity.RobotMqttSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import java.time.*;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@Component @RequiredArgsConstructor @Slf4j
@ConditionalOnProperty(name="app.operations.scheduler-enabled",havingValue="true",matchIfMissing=true)
public class MqttMaintenanceScheduler {
    private final MqttProperties properties;
    private final PahoMqttTransport transport;
    private final RobotMqttInboxRepository inbox;
    private final RobotCommandOutboxRepository commands;
    private final RobotMqttSessionRepository sessionRepository;
    private final MqttSessionRegistry sessions;
    private final MqttInboxProcessor processor;
    private final MqttDurablePublisher publisher;
    private final MqttWire wire;
    private final Clock clock;
    private final NavigationSessionService navigation;
    private final QrVerificationService qrVerification;
    private final com.mediassistrover.backend.service.FaceAuthService face;
    @jakarta.annotation.Resource(name="mqttHeartbeatScheduler")
    private Executor heartbeatExecutor;
    private final Set<UUID> pendingNavigation=ConcurrentHashMap.newKeySet();
    public record Reconnect(UUID robotId,UUID sessionId) {}

    // The old worker must still prove its journal and a new idle heartbeat.
    // Release no authority here. Older clients fall back to their usual timeout.
    @TransactionalEventListener(phase=TransactionPhase.AFTER_COMMIT)
    public void reconnect(Reconnect event) {
        if(event.sessionId()==null || !properties.isEnabled() || !transport.connected())return;
        var message=wire.object().put("messageType","SERVER_HEARTBEAT")
                .put("robotId",event.robotId().toString()).put("transportSessionId",event.sessionId().toString())
                .put("reconnectRequired",true);
        try {
            transport.publish(MqttTopics.topic(event.robotId(),"event-acks"),wire.bytes(message),1)
                    .exceptionally(ex->{log.warn("Pi {} will reconnect by timeout",event.robotId());return null;});
        } catch(RuntimeException ex) {
            log.warn("Pi {} will reconnect by timeout",event.robotId());
        }
    }
    @Scheduled(fixedDelay=250)
    public void durableWork() {
        if (!properties.isEnabled() || !transport.connected()) return;
        for (var id:inbox.pending(PageRequest.of(0,32))) {
            try {processor.process(id);} catch (BusinessRuleException ex) {processor.reject(id,ex.getMessage());} catch (RuntimeException ex) {log.warn("MQTT inbox {} will retry",id);}
        }
        for (var id:inbox.acknowledgements(PageRequest.of(0,64))) try {publisher.acknowledgement(id,false);} catch (RuntimeException ex) {log.warn("MQTT ACK {} will retry",id);}
        for (var id:commands.pending(PageRequest.of(0,32))) try {publisher.command(id);} catch (RuntimeException ex) {log.warn("MQTT outbox {} will retry",id);}
    }
    /** Use the same single-thread scheduler as the periodic publisher so an older
     * heartbeat cannot overtake a newly committed initialization or revocation. */
    @TransactionalEventListener(phase=TransactionPhase.AFTER_COMMIT)
    public void navigationChanged(NavigationSessionService.AuthorizationChanged change){
        UUID id=change.robotId();
        if(!properties.isEnabled() || !transport.connected() || !pendingNavigation.add(id))return;
        try {
            heartbeatExecutor.execute(()->{
                pendingNavigation.remove(id);
                try {
                    if(!transport.connected())return;
                    var session=sessionRepository.findById(id).orElse(null);
                    if(session==null || session.getHelloJson()==null || !session.getHelloJson().hasNonNull("navigationSession"))return;
                    Instant seen=session.getLastHeartbeatAt()==null?session.getHelloReceivedAt():session.getLastHeartbeatAt();
                    if(seen!=null && seen.isAfter(Instant.now(clock).minusSeconds(15)))publishHeartbeat(session);
                } catch(RuntimeException ex){
                    log.warn("Immediate navigation heartbeat for {} deferred to periodic sync",id,ex);
                }
            });
        } catch(RejectedExecutionException ex){
            pendingNavigation.remove(id);
            log.warn("Navigation heartbeat scheduler unavailable for {}",id);
        }
    }
    @Scheduled(fixedDelay=3000,scheduler="mqttHeartbeatScheduler")
    public void heartbeats() {
        if (!properties.isEnabled()) return;
        transport.retryInitialConnection();
        for (var session:sessionRepository.findAll()) {
            Instant lastSeen=session.getLastHeartbeatAt()==null?session.getHelloReceivedAt():session.getLastHeartbeatAt();
            if (!session.isClosed() && !lastSeen.isAfter(Instant.now(clock).minusSeconds(15))) {sessions.expire(session.getRobotId(),session.getTransportSessionId(),Instant.now(clock).minusSeconds(15));continue;}
            publishHeartbeat(session);
        }
    }
    private void publishHeartbeat(RobotMqttSession session) {
        if (!sessions.owned(session) || !session.isHandshakeAcked())return;
        var message=wire.object().put("messageType","SERVER_HEARTBEAT")
            .put("robotId",session.getRobotId().toString()).put("transportSessionId",session.getTransportSessionId().toString());
        var authorization=navigation.mqttAuthorization(session);
        if(authorization!=null)message.set("navigationSession",authorization);
        try {
            qrVerification.staffScanWindow(session).ifPresent(window -> message.putObject("staffQrScan")
                    .put("jobId", window.jobId().toString())
                    .put("authJobStepId", window.authJobStepId().toString())
                    .put("expiresAt", window.expiresAt().toString()));
        } catch (RuntimeException ex) {
            log.warn("QR scan window unavailable for {} ({})", session.getRobotId(), ex.getClass().getSimpleName());
        }
        try { face.scanWindow(session).ifPresent(w -> message.set("staffFaceScan",wire.object().put("jobId",w.jobId().toString()).put("authJobStepId",w.authJobStepId().toString()).put("sessionId",w.sessionId().toString()).put("expiresAt",w.expiresAt().toString()))); } catch(RuntimeException ex) { log.warn("Face window unavailable for {}",session.getRobotId()); }
        transport.publish(MqttTopics.topic(session.getRobotId(),"event-acks"),wire.bytes(message),1);
    }
}
