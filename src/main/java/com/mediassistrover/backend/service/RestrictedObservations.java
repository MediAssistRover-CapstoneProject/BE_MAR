package com.mediassistrover.backend.service;

import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** Short-lived preview for the current BE instance. Only confirmed alerts are durable. */
@Service @RequiredArgsConstructor
public class RestrictedObservations {
    @io.swagger.v3.oas.annotations.media.Schema(name="RestrictedZoneObservationHint")
    public record Hint(UUID observationId,UUID robotId,UUID mapId,UUID zoneId,String zoneName,
                       long trackId,String status,Instant observedAt,Instant expiresAt,String locationSource) {}
    public record Cleared(UUID robotId,UUID observationId) {}
    public record Confirmed(UUID robotId,UUID mapId,UUID zoneId,UUID alertId,UUID responderId,Instant createdAt) {}
    public record Changed(boolean refreshInbox) {}
    private record ZoneKey(UUID robot,UUID zone) {}
    private final StaffOperationalScopePolicy scope;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private static final int MAX=512;
    private final Map<ZoneKey,Hint> current=new LinkedHashMap<>();
    // A withdrawal or confirmation can arrive before the slow first POST.
    private final Map<Cleared,Instant> withdrawals=new LinkedHashMap<>();
    private final Map<ZoneKey,Instant> confirmations=new LinkedHashMap<>();

    @TransactionalEventListener
    public synchronized void preview(Hint hint) {
        Instant now=clock.instant();
        prune(now);
        var key=new ZoneKey(hint.robotId(),hint.zoneId());
        if(!hint.expiresAt().isAfter(now) || withdrawals.containsKey(new Cleared(hint.robotId(),hint.observationId()))
                || confirmations.containsKey(key) || current.containsKey(key) || current.size()>=MAX)return;
        current.put(key,hint);
        events.publishEvent(new Changed(false));
    }

    @TransactionalEventListener
    public synchronized void withdraw(Cleared clear) {
        Instant now=clock.instant();
        prune(now);
        remember(withdrawals,clear,now);
        if(current.values().removeIf(h -> h.robotId().equals(clear.robotId()) && h.observationId().equals(clear.observationId())))
            events.publishEvent(new Changed(false));
    }

    @TransactionalEventListener
    public synchronized void confirmed(Confirmed event) {
        var key=new ZoneKey(event.robotId(),event.zoneId());
        current.remove(key);
        remember(confirmations,key,clock.instant());
        events.publishEvent(new Changed(true));
    }

    private static <T> void remember(Map<T,Instant> entries,T key,Instant now) {
        if(entries.size()>=MAX)entries.remove(entries.keySet().iterator().next());
        entries.put(key,now.plusSeconds(8));
    }

    private void prune(Instant now) {
        current.values().removeIf(h -> !h.expiresAt().isAfter(now));
        withdrawals.values().removeIf(t -> !t.isAfter(now));
        confirmations.values().removeIf(t -> !t.isAfter(now));
    }

    public List<Hint> visible(AccountPrincipal actor) {
        synchronized(this) {
            prune(clock.instant());
            if(current.isEmpty())return List.of();
        }
        scope.requireCurrentStaffOrAdmin(actor);
        var maps=scope.restrictedAlertMapIds(actor.accountId(),clock.instant());
        synchronized(this) {
            prune(clock.instant());
            return current.values().stream().filter(h -> maps.contains(h.mapId())).toList();
        }
    }
}
