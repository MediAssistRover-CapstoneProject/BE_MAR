package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.mqtt.MqttWire;
import com.mediassistrover.backend.mqtt.NavigationLivePoseService;
import com.mediassistrover.backend.security.AccountPrincipal;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RobotRealtimeGuidanceTest {
    private final UUID robot=UUID.randomUUID(),step=UUID.randomUUID();
    private final MqttWire wire=new MqttWire();
    private final Clock clock=Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"),ZoneOffset.UTC);
    private final NavigationGuidanceService navigation=mock(NavigationGuidanceService.class);
    private final RobotRealtimeViewService snapshots=mock(RobotRealtimeViewService.class);
    private final RobotRealtimeEventStream stream=new RobotRealtimeEventStream(navigation,snapshots,clock);
    private final Queue<Runnable> tasks=new ArrayDeque<>();

    @BeforeEach void setup(){
        // Drive both queues deterministically, including a state change during a lookup.
        var pool=mock(ExecutorService.class);
        doAnswer(call->{tasks.add(call.getArgument(0));return null;}).when(pool).execute(any(Runnable.class));
        ReflectionTestUtils.setField(stream,"updates",pool);
        ReflectionTestUtils.setField(stream,"poses",pool);
    }
    @AfterEach void close(){stream.destroy();}
    private void drain(){
        int count=0;
        while(!tasks.isEmpty()){assertTrue(++count<20);tasks.remove().run();}
    }
    private void state(String stepType,UUID planned){
        var value=new RobotRealtimeSnapshotService.Snapshot(clock.instant(),null,true,true,.1,true,null,
                UUID.randomUUID(),step,stepType,"STEP",null,wire.object().put("state","READY"),
                planned==null?null:wire.object().put("jobStepId",planned.toString()),List.of());
        when(snapshots.snapshot(robot)).thenReturn(value);
    }
    private SseEmitter subscribe(Role role,boolean guidance){
        var actor=new AccountPrincipal(UUID.randomUUID(),"test","",role,AccountStatus.ACTIVE,1,"test",clock.instant().plusSeconds(60),null);
        try(var ignored=mockConstruction(SseEmitter.class)){return stream.subscribe(robot,actor,guidance);}
    }
    private boolean received(SseEmitter emitter,ObjectNode guidance) throws IOException {
        var sent=ArgumentCaptor.forClass(SseEmitter.SseEventBuilder.class);
        verify(emitter,atLeastOnce()).send(sent.capture());
        return sent.getAllValues().stream().anyMatch(event->event.build().stream().anyMatch(item->item.getData()==guidance));
    }
    @Test void noLookupForStaffOrAdminWithoutOptIn(){
        state("MOVE",step);
        subscribe(Role.STAFF,true);subscribe(Role.ADMIN,false);drain();
        stream.pose(new NavigationLivePoseService.Pose(robot,wire.object()));
        stream.heartbeat();drain();
        verifyNoInteractions(navigation);
    }
    @Test void tabsShareOneLookupAndOnlyOptedInAdminsReceiveIt() throws IOException {
        state("MOVE",step);
        var route=wire.object().put("state","TRACKING");
        when(navigation.view(robot)).thenReturn(route);
        var staff=subscribe(Role.STAFF,true);var off=subscribe(Role.ADMIN,false);
        var a=subscribe(Role.ADMIN,true);var b=subscribe(Role.ADMIN,true);
        drain();
        verify(navigation,times(1)).view(robot);
        assertTrue(received(a,route));assertTrue(received(b,route));
        assertFalse(received(staff,route));assertFalse(received(off,route));
    }
    @Test void idlePoseOrUnrelatedPlanDoesNotStartQueries(){
        state(null,null);subscribe(Role.ADMIN,true);drain();
        for(var plan:Arrays.asList(null,UUID.randomUUID())){
            state("MOVE",plan);
            stream.heartbeat();drain();
            stream.pose(new NavigationLivePoseService.Pose(robot,wire.object()));drain();
        }
        state("WAIT",step);stream.heartbeat();drain();
        verifyNoInteractions(navigation);
    }
    @Test void finalArrivalSurvivesAnInFlightTrackingQueryWithoutContinuedIdlePolling() throws IOException {
        state("MOVE",step);
        var route=wire.object().put("state","TRACKING");
        var arrival=wire.object().put("state","ARRIVED");
        when(navigation.view(robot)).thenAnswer(call->{
            state("WAIT",null);
            stream.changed(new RobotRealtimeEventStream.Changed(robot));
            tasks.remove().run();
            return route;
        }).thenReturn(arrival);
        var viewer=subscribe(Role.ADMIN,true);drain();
        stream.heartbeat();stream.pose(new NavigationLivePoseService.Pose(robot,wire.object()));drain();
        verify(navigation,times(2)).view(robot);
        assertTrue(received(viewer,arrival));assertFalse(received(viewer,route));
    }
}
