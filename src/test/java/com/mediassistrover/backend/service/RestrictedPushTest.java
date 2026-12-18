package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.ai.RestrictedIntrusionAlertService;
import com.mediassistrover.backend.entity.Alert;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestrictedPushTest {
    final UUID staff=UUID.randomUUID(),zone=UUID.randomUUID(),robot=UUID.randomUUID(),
            map=UUID.randomUUID(),alert=UUID.randomUUID();
    final Instant now=Instant.parse("2026-12-17T07:15:00Z");
    final Clock clock=mock(Clock.class);
    final StaffOperationalScopePolicy scope=mock(StaffOperationalScopePolicy.class);
    final RestrictedPushTransport transport=mock(RestrictedPushTransport.class);
    final RevokedTokenRepository revoked=mock(RevokedTokenRepository.class);
    final AlertRepository alerts=mock(AlertRepository.class);
    final RestrictedPush push=new RestrictedPush(clock,mock(StaffMeService.class),scope,revoked,alerts,transport);
    final AccountPrincipal actor=mock(AccountPrincipal.class);
    final RestrictedObservations.Confirmed event=new RestrictedObservations.Confirmed(robot,map,zone,alert,staff,now);
    final String token="ExpoPushToken[local-test-only]";
    @BeforeEach void setup(){
        when(transport.enabled()).thenReturn(true);when(clock.instant()).thenReturn(now);
        when(actor.accountId()).thenReturn(staff);when(actor.jti()).thenReturn("session");
        when(actor.tokenExpiresAt()).thenReturn(now.plusSeconds(10));
        when(scope.restrictedAlertMapIds(staff,now)).thenReturn(Set.of(map));
        when(alerts.findActiveRestrictedByRobotId(robot)).thenReturn(List.of(Alert.builder().alertId(alert)
                .notificationType(RestrictedIntrusionAlertService.TYPE).build()));
    }
    @AfterEach void close(){push.close();}
    @Test void logoutOrExpiredSessionStopsDelivery() throws Exception {
        assertTrue(push.register(actor,token));
        push.unregister(actor);push.deliver(event);
        assertTrue(push.register(actor,token));
        when(clock.instant()).thenReturn(now.plusSeconds(11));
        push.deliver(event);
        verify(transport,never()).send(any());
    }
    @Test void revokedSessionChangedShiftAndClosedAlertAreIgnored() throws Exception {
        assertTrue(push.register(actor,token));
        when(scope.restrictedAlertMapIds(staff,now)).thenReturn(Set.of());
        push.deliver(event);
        when(scope.restrictedAlertMapIds(staff,now)).thenReturn(Set.of(map));
        when(alerts.findActiveRestrictedByRobotId(robot)).thenReturn(List.of());
        push.deliver(event);
        when(revoked.existsByJti("session")).thenReturn(true);
        push.deliver(event);
        verify(transport,never()).send(any());
    }
    @Test void onlyAssignedResponderAndRemoveUnregisteredDevices() throws Exception {
        assertTrue(push.register(actor,token));
        push.deliver(new RestrictedObservations.Confirmed(robot,map,zone,alert,UUID.randomUUID(),now));
        verify(transport,never()).send(any());
        when(transport.send(token)).thenReturn(RestrictedPushTransport.Result.UNREGISTERED);
        push.deliver(event);push.deliver(event);
        verify(transport,times(1)).send(token);
    }
    @Test void ticketsAreNotDeliveryReceipts() throws Exception {
        var api=new RestrictedPushTransport(new ObjectMapper(),false,"");
        try {
            assertEquals(RestrictedPushTransport.Result.REJECTED,api.send(token));
            assertEquals(RestrictedPushTransport.Result.ACCEPTED,api.ticket("{\"data\":{\"status\":\"ok\"}}"));
            assertEquals(RestrictedPushTransport.Result.UNREGISTERED,
                    api.ticket("{\"data\":[{\"details\":{\"error\":\"DeviceNotRegistered\"}}]}"));
            assertEquals(RestrictedPushTransport.Result.REJECTED,api.ticket("{}"));
        } finally {api.close();}
    }
}
