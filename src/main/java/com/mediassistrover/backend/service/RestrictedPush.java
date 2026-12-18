package com.mediassistrover.backend.service;

import com.mediassistrover.backend.ai.RestrictedIntrusionAlertService;
import com.mediassistrover.backend.repository.AlertRepository;
import com.mediassistrover.backend.repository.RevokedTokenRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Optional short-lived device registrations. Do not persist tokens or cache user credentials. */
@Service @RequiredArgsConstructor @Slf4j
public class RestrictedPush {
    private record Subscription(UUID account,String jti,long version,Instant expires) {}
    private final Map<String,Subscription> subscriptions=new ConcurrentHashMap<>();
    private final Clock clock;
    private final StaffMeService staff;
    private final StaffOperationalScopePolicy scope;
    private final RevokedTokenRepository revoked;
    private final AlertRepository alerts;
    private final RestrictedPushTransport transport;
    private final ExecutorService sends=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32),Thread.ofPlatform().daemon().name("restricted-push-",0).factory());

    public synchronized boolean register(AccountPrincipal actor,String token) {
        if(!transport.enabled() || actor.jti()==null || actor.tokenExpiresAt()==null
                || !actor.tokenExpiresAt().isAfter(clock.instant()))return false;
        staff.requireActiveProfile(actor);
        if(scope.restrictedAlertMapIds(actor.accountId(),clock.instant()).isEmpty())return false;
        prune();
        subscriptions.entrySet().removeIf(entry->entry.getValue().jti().equals(actor.jti()));
        if(subscriptions.size()>=512)return false;
        subscriptions.put(token,new Subscription(actor.accountId(),actor.jti(),actor.tokenVersion(),actor.tokenExpiresAt()));
        return true;
    }
    public synchronized void unregister(AccountPrincipal actor) {
        subscriptions.values().removeIf(sub->sub.account().equals(actor.accountId()) && sub.jti().equals(actor.jti()));
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    public void prune() {
        Instant now=clock.instant();
        subscriptions.values().removeIf(sub->!sub.expires().isAfter(now));
    }
    @TransactionalEventListener
    public void afterCommit(RestrictedObservations.Confirmed event) {
        if(event.responderId()==null || subscriptions.isEmpty() || !transport.enabled())return;
        try {sends.execute(()->deliver(event));}
        catch(RejectedExecutionException full){log.warn("RESTRICTED_PUSH_SKIPPED reason=busy");}
    }
    void deliver(RestrictedObservations.Confirmed event) {
        for(var entry:subscriptions.entrySet()) {
            var sub=entry.getValue();
            if(!sub.account().equals(event.responderId()))continue;
            try {
                var now=clock.instant();
                if(!sub.expires().isAfter(now)||revoked.existsByJti(sub.jti())) {
                    subscriptions.remove(entry.getKey(),sub);
                    continue;
                }
                if(event.createdAt().plusSeconds(30).isBefore(now))return;
                var account=new AccountPrincipal(sub.account(),null,null,com.mediassistrover.backend.enums.Role.STAFF,
                        com.mediassistrover.backend.enums.AccountStatus.ACTIVE,sub.version(),sub.jti(),sub.expires(),null);
                staff.requireActiveProfile(account);
                if(!scope.restrictedAlertMapIds(sub.account(),now).contains(event.mapId()))return;
                if(alerts.findActiveRestrictedByRobotId(event.robotId()).stream()
                        .noneMatch(row -> event.alertId().equals(row.getAlertId())
                                && RestrictedIntrusionAlertService.isRestrictedAlert(row)))return;
                if(subscriptions.get(entry.getKey())!=sub)continue;
                var result=transport.send(entry.getKey());
                if(result==RestrictedPushTransport.Result.UNREGISTERED)subscriptions.remove(entry.getKey(),sub);
                log.info("RESTRICTED_PUSH alert={} ticket={}",event.alertId(),result);
            } catch(Exception failure) {
                if(failure instanceof InterruptedException){Thread.currentThread().interrupt();return;}
                log.warn("RESTRICTED_PUSH_SKIPPED reason={}",failure.getClass().getSimpleName());
            }
        }
    }
    @PreDestroy public void close(){sends.shutdownNow();subscriptions.clear();}
}
