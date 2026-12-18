package com.mediassistrover.backend.service;

import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestrictedObservationsTest {
    private final Clock clock=mock(Clock.class);
    private final Instant now=Instant.parse("2026-12-17T10:10:00Z");
    private final StaffOperationalScopePolicy scope=mock(StaffOperationalScopePolicy.class);
    private final ApplicationEventPublisher events=mock(ApplicationEventPublisher.class);
    private final RestrictedObservations feed=new RestrictedObservations(scope,events,clock);
    private final AccountPrincipal actor=mock(AccountPrincipal.class);
    private final UUID robot=UUID.randomUUID(),zone=UUID.randomUUID(),map=UUID.randomUUID(),staff=UUID.randomUUID();
    private final RestrictedObservations.Hint hint=new RestrictedObservations.Hint(UUID.randomUUID(),robot,map,zone,
            "area",4,"SUSPECTED",now,now.plusSeconds(5),"FEET");
    RestrictedObservationsTest(){
        when(clock.instant()).thenReturn(now);
        when(actor.accountId()).thenReturn(staff);
        when(scope.restrictedAlertMapIds(staff,now)).thenReturn(Set.of(map));
    }
    @Test void hintsAreScopedDeduplicatedAndExpire() {
        feed.preview(hint);feed.preview(hint);
        verify(events,times(1)).publishEvent(new RestrictedObservations.Changed(false));
        assertEquals(List.of(hint),feed.visible(actor));
        when(scope.restrictedAlertMapIds(staff,now)).thenReturn(Set.of(UUID.randomUUID()));
        assertTrue(feed.visible(actor).isEmpty());
        when(clock.instant()).thenReturn(now.plusSeconds(5));
        when(scope.restrictedAlertMapIds(staff,now.plusSeconds(5))).thenReturn(Set.of(map));
        assertTrue(feed.visible(actor).isEmpty());
    }
    @Test void confirmationSuppressesLatePreviewAndRefreshesInbox(){
        feed.preview(hint);
        feed.confirmed(new RestrictedObservations.Confirmed(robot,map,zone,UUID.randomUUID(),staff,now));
        feed.preview(hint);
        assertTrue(feed.visible(actor).isEmpty());
        verify(events).publishEvent(new RestrictedObservations.Changed(true));
    }
    @Test void onlyOriginatingRobotCanClearAndOldPostsCannotResurrect(){
        feed.preview(hint);
        feed.withdraw(new RestrictedObservations.Cleared(UUID.randomUUID(),hint.observationId()));
        assertEquals(List.of(hint),feed.visible(actor));
        feed.withdraw(new RestrictedObservations.Cleared(robot,hint.observationId()));
        feed.preview(hint);
        assertTrue(feed.visible(actor).isEmpty());
    }
}
