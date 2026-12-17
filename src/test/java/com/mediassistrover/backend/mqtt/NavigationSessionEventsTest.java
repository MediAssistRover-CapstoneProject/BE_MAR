package com.mediassistrover.backend.mqtt;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.MapStatus;
import com.mediassistrover.backend.enums.RobotStatus;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.mapping.MapBundleService;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NavigationSessionEventsTest {
    private final Clock clock=Clock.fixed(Instant.parse("2026-12-13T12:00:00Z"),ZoneOffset.UTC);
    private final UUID robotId=UUID.randomUUID(),mapId=UUID.randomUUID();
    private final MqttWire wire=new MqttWire();
    private final RobotMqttSessionRepository links=mock(RobotMqttSessionRepository.class);
    private final RobotNavigationSessionRepository rows=mock(RobotNavigationSessionRepository.class);
    private final ApplicationEventPublisher events=mock(ApplicationEventPublisher.class);
    private final MapBundleService bundles=mock(MapBundleService.class);
    private final NavigationSessionService navigation;
    private final JobRepository jobs=mock(JobRepository.class);
    private final RobotCommandOutboxRepository commands=mock(RobotCommandOutboxRepository.class);

    NavigationSessionEventsTest(){
        var robots=mock(RobotRepository.class);
        var maps=mock(FacilityMapRepository.class);
        var robot=Robot.builder().robotId(robotId).status(RobotStatus.IDLE).build();
        var map=FacilityMap.builder().mapId(mapId).status(MapStatus.ACTIVE).assetHash("b".repeat(64)).frameId("map").build();
        when(robots.findByIdForUpdate(robotId)).thenReturn(Optional.of(robot));
        when(maps.findById(mapId)).thenReturn(Optional.of(map));
        when(bundles.navigationSafe(mapId)).thenReturn(true);
        navigation=new NavigationSessionService(rows,null,robots,maps,links,mock(RobotNavigationProfileRepository.class),
                jobs,commands,null,bundles,wire,clock,null,events);
    }

    @Test void recoveryDispatchHoldIsIndependentOfPoseAndNeverAllowsMove(){
        var session=UUID.randomUUID();
        var link=localizedSession(session);
        link.setDispatchReady(false);
        assertTrue(navigation.localized(robotId,link));
        var blocked=assertThrows(BusinessRuleException.class,()->navigation.requireReadyContext(robotId,session,mapId));
        assertTrue(blocked.getMessage().startsWith("MQTT_DISPATCH_NOT_READY"));
        assertFalse(blocked.getMessage().contains("pose"));

        var localization=(com.fasterxml.jackson.databind.node.ObjectNode)link.getHeartbeatJson().at("/telemetry/localization");
        localization.put("ready",false).put("reason","SCAN_MATCH_LOW");
        var both=assertThrows(BusinessRuleException.class,()->navigation.requireReadyContext(robotId,session,mapId));
        assertTrue(both.getMessage().startsWith("MQTT_DISPATCH_NOT_READY"));
        assertTrue(both.getMessage().contains("pose"));
        link.setDispatchReady(true);
        var unverified=assertThrows(BusinessRuleException.class,()->navigation.requireReadyContext(robotId,session,mapId));
        assertTrue(unverified.getMessage().startsWith("NAVIGATION_SESSION_NOT_LOCALIZED"));
        localization.put("ready",true).put("reason","LOCALIZED");
        assertDoesNotThrow(()->navigation.requireReadyContext(robotId,session,mapId));
    }

    @Test void missingClosedOrExpiredMqttHeartbeatIsNotAPoseError(){
        var session=UUID.randomUUID();
        var link=localizedSession(session);
        org.junit.jupiter.api.function.Executable check=()->navigation.requireReadyContext(robotId,session,mapId);
        link.setLastHeartbeatAt(clock.instant().minusSeconds(5));
        assertTrue(assertThrows(BusinessRuleException.class,check).getMessage().startsWith("MQTT_DISPATCH_NOT_READY"));
        link.setLastHeartbeatAt(clock.instant());
        link.setClosed(true);
        assertTrue(assertThrows(BusinessRuleException.class,check).getMessage().startsWith("MQTT_DISPATCH_NOT_READY"));
        when(links.findById(robotId)).thenReturn(Optional.empty());
        assertTrue(assertThrows(BusinessRuleException.class,check).getMessage().startsWith("MQTT_DISPATCH_NOT_READY"));
    }

    private RobotMqttSession localizedSession(UUID session){
        var row=new RobotNavigationSession();row.setRobotId(robotId);row.setSessionId(session);
        row.setMap(FacilityMap.builder().mapId(mapId).frameId("map").build());row.setMapAssetHash("b".repeat(64));
        row.setProducerSessionId(UUID.randomUUID());row.setExpiresAt(clock.instant().plusSeconds(300));
        row.setInitializationMode("SEED");row.setInitializationRevision(2);
        when(rows.findById(robotId)).thenReturn(Optional.of(row));
        var link=new RobotMqttSession();link.setRobotId(robotId);link.setProducerSessionId(row.getProducerSessionId());
        link.setTransportSessionId(UUID.randomUUID());link.setHandshakeAcked(true);link.setLastHeartbeatAt(clock.instant());
        link.setDispatchReady(true);
        var context=navigation.commandContext(robotId,"profile");
        link.setHelloJson(wire.object().set("navigationSession",context));
        var beat=wire.object().put("status","IDLE").putNull("activeJobStepId");
        var telemetry=beat.putObject("telemetry");
        telemetry.set("localization",context.deepCopy().put("ready",true).put("age_sec",.1));
        telemetry.putObject("map_pose").put("fresh",true).put("age_sec",.1).putObject("value")
                .put("navigation_session_id",session.toString()).put("initialization_revision",2);
        link.setHeartbeatJson(beat);when(links.findById(robotId)).thenReturn(Optional.of(link));
        return link;
    }

    @Test void globalRetryRequiresStoppedCommandAndCannotRepeatOrOverwriteManualSeed(){
        UUID producer=UUID.randomUUID(),transport=UUID.randomUUID(),session=UUID.randomUUID();
        var row=new RobotNavigationSession();row.setRobotId(robotId);row.setSessionId(session);
        row.setMap(FacilityMap.builder().mapId(mapId).frameId("map").build());row.setMapAssetHash("b".repeat(64));
        row.setProducerSessionId(producer);row.setExpiresAt(clock.instant().plusSeconds(300));
        row.setInitializationMode("GLOBAL");row.setInitializationRevision(1);
        when(rows.findById(robotId)).thenReturn(Optional.of(row));
        var link=new RobotMqttSession();link.setRobotId(robotId);link.setProducerSessionId(producer);
        link.setTransportSessionId(transport);link.setHandshakeAcked(true);link.setLastHeartbeatAt(clock.instant());
        var context=wire.object().put("session_id",session.toString()).put("map_id",mapId.toString())
                .put("map_asset_hash",row.getMapAssetHash()).put("initialization_revision",1);
        link.setHelloJson(wire.object().set("navigationSession",context));
        var beat=wire.object().put("status","IDLE").putNull("activeJobStepId");
        var telemetry=beat.putObject("telemetry");
        var speed=telemetry.putObject("odom_speed").put("age_sec",.1).put("value",0);
        var loc=telemetry.putObject("localization").put("scan_bootstrap",true).put("ready",false)
                .put("reason","POSE_RESEED_REQUIRED").put("age_sec",.1)
                .put("session_id",session.toString()).put("initialization_revision",1);
        link.setHeartbeatJson(beat);when(links.findById(robotId)).thenReturn(Optional.of(link));
        var step=new JobStep();step.setStepTypeSnapshot("MOVE");step.setOperationKey("attempt");
        step.setJobStepId(UUID.randomUUID());step.setEndedAt(clock.instant().minusSeconds(1));
        step.setStatus(com.mediassistrover.backend.enums.JobStepStatus.FAILED);
        var job=new Job();job.setRobot(Robot.builder().robotId(robotId).build());job.setJobId(UUID.randomUUID());
        job.setStatus(com.mediassistrover.backend.enums.JobStatus.RUNNING);
        job.setSelectedJobStep(step);job.setMap(row.getMap());job.setErrorCode("WAIT_LOCALIZATION");
        var cmd=RobotCommandOutbox.builder().jobId(job.getJobId()).robotId(robotId).operationKey("attempt")
                .state("COMPLETED").sendAttempts(1).physicalStopConfirmed(false)
                .payloadJson(wire.object().put("transportSessionId",transport.toString()).set("navigationContext",context)).build();
        when(jobs.findByRobotRobotIdAndStatusIn(eq(robotId),any())).thenReturn(List.of(job));
        when(commands.findByJobStepId(step.getJobStepId())).thenReturn(Optional.of(cmd));
        assertFalse(navigation.requestStoppedSearch(job,link,context));
        cmd.setPhysicalStopConfirmed(true);speed.put("value",.08);
        assertFalse(navigation.requestStoppedSearch(job,link,context));
        speed.put("value",0);row.setInitializationMode("SEED");
        assertFalse(navigation.requestStoppedSearch(job,link,context));
        row.setInitializationMode("GLOBAL");loc.put("scan_bootstrap",false);
        assertFalse(navigation.requestStoppedSearch(job,link,context));
        loc.put("scan_bootstrap",true);
        assertTrue(navigation.requestStoppedSearch(job,link,context));
        assertEquals(2,row.getInitializationRevision());
        assertFalse(navigation.requestStoppedSearch(job,link,context));
        assertFalse(navigation.localized(robotId,link));
        verify(events).publishEvent(new NavigationSessionService.AuthorizationChanged(robotId));
    }

    @Test void legacyCreateWaitsForManualPose(){
        var request=new NavigationSessionService.Create(mapId,300,null);
        var initial=navigation.create(robotId,request);
        assertEquals("MANUAL",initial.at("/initialization/mode").asText());
        assertEquals(0,initial.at("/initialization/revision").asLong());
    }

    @Test void automaticSessionMayBeCorrectedByHandButDoesNotAuthorizeMovement(){
        var opened=navigation.create(robotId,new NavigationSessionService.Create(mapId,300,"GLOBAL"));
        assertEquals("WAITING_FOR_PI",opened.path("state").asText());
        assertEquals("GLOBAL",opened.at("/initialization/mode").asText());
        assertEquals(1,opened.at("/initialization/revision").asLong());
        var saved=ArgumentCaptor.forClass(RobotNavigationSession.class);
        verify(rows).saveAndFlush(saved.capture());
        when(rows.findById(robotId)).thenReturn(Optional.of(saved.getValue()));
        UUID session=saved.getValue().getSessionId();
        var corrected=navigation.initialize(robotId,new NavigationSessionService.Initialize(session,"SEED",.35,.4,.8));
        verify(bundles).requireFreePoint(mapId,.35,.4);
        assertEquals("SEED",corrected.at("/initialization/mode").asText());
        assertEquals(2,corrected.at("/initialization/revision").asLong());
        assertEquals(.35,corrected.at("/initialization/pose/x_m").asDouble());
        assertEquals("WAITING_FOR_PI",corrected.path("state").asText());
        var global=navigation.initialize(robotId,new NavigationSessionService.Initialize(session,"GLOBAL",null,null,null));
        assertEquals(3,global.at("/initialization/revision").asLong());
        assertTrue(global.at("/initialization/pose").isNull());
        assertEquals("CLOSED",navigation.close(robotId,session).path("state").asText());
        navigation.close(robotId,session);
        verify(events,times(4)).publishEvent(new NavigationSessionService.AuthorizationChanged(robotId));
        verify(events,times(4)).publishEvent(new NavigationLivePoseService.Closed(robotId));
        verify(events,times(4)).publishEvent(new RobotRealtimeEventStream.Changed(robotId));
    }

    @Test void queuedRefreshReadsLatestRevisionAndRejectsUnownedOrStaleLinks(){
        var session=new RobotMqttSession();
        session.setRobotId(robotId);
        session.setTransportSessionId(UUID.randomUUID());
        session.setProducerSessionId(UUID.randomUUID());
        session.setHelloReceivedAt(clock.instant());
        session.setHandshakeAcked(true);
        var props=new MqttProperties();props.setEnabled(true);
        var transport=mock(PahoMqttTransport.class);
        when(transport.connected()).thenReturn(true);
        var registry=mock(MqttSessionRegistry.class);
        when(registry.owned(session)).thenReturn(true);
        var scheduler=new MqttMaintenanceScheduler(props,transport,null,null,links,registry,null,null,wire,clock,
                navigation,mock(QrVerificationService.class),mock(FaceAuthService.class));
        var queue=new ArrayDeque<Runnable>();
        ReflectionTestUtils.setField(scheduler,"heartbeatExecutor",(Executor)queue::add);
        navigation.create(robotId,new NavigationSessionService.Create(mapId,300,"GLOBAL"));
        var saved=ArgumentCaptor.forClass(RobotNavigationSession.class);
        verify(rows).saveAndFlush(saved.capture());
        var row=saved.getValue();row.setProducerSessionId(session.getProducerSessionId());
        var hello=wire.object();
        hello.putObject("navigationSession").put("session_id",row.getSessionId().toString())
                .put("map_id",mapId.toString()).put("map_asset_hash",row.getMapAssetHash());
        session.setHelloJson(hello);
        when(rows.findById(robotId)).thenReturn(Optional.of(row));
        when(links.findById(robotId)).thenReturn(Optional.of(session));
        var changed=new NavigationSessionService.AuthorizationChanged(robotId);
        scheduler.navigationChanged(changed);
        scheduler.navigationChanged(changed);
        assertEquals(1,queue.size());
        var heartbeat=wire.object();
        heartbeat.putObject("telemetry").putObject("localization").put("ready",true).put("reason","READY")
                .put("initialization_revision",1).put("session_id",row.getSessionId().toString());
        session.setHeartbeatJson(heartbeat);session.setLastHeartbeatAt(clock.instant());
        var corrected=navigation.initialize(robotId,new NavigationSessionService.Initialize(row.getSessionId(),"SEED",.4,.3,.1));
        assertEquals("LOCALIZING",corrected.path("state").asText());
        assertFalse(corrected.at("/localization/ready").asBoolean());
        assertEquals("LOCALIZATION_REVISION_NOT_CONFIRMED",corrected.at("/localization/reason").asText());
        queue.remove().run();
        var bytes=ArgumentCaptor.forClass(byte[].class);
        verify(transport).publish(eq(MqttTopics.topic(robotId,"event-acks")),bytes.capture(),eq(1));
        var message=wire.parse(bytes.getValue());
        assertEquals("SERVER_HEARTBEAT",message.path("messageType").asText());
        assertEquals("OPEN",message.at("/navigationSession/state").asText());
        assertEquals(2,message.at("/navigationSession/initialization/revision").asLong());
        clearInvocations(transport);
        session.setHandshakeAcked(false);
        scheduler.navigationChanged(changed);queue.remove().run();
        session.setHandshakeAcked(true);
        when(registry.owned(session)).thenReturn(false);
        scheduler.navigationChanged(changed);queue.remove().run();
        when(registry.owned(session)).thenReturn(true);
        session.setLastHeartbeatAt(clock.instant().minusSeconds(16));
        scheduler.navigationChanged(changed);queue.remove().run();
        verify(transport,never()).publish(anyString(),any(),anyInt());
        session.setLastHeartbeatAt(clock.instant());
        row.setClosedAt(clock.instant());
        scheduler.navigationChanged(changed);queue.remove().run();
        verify(transport).publish(anyString(),bytes.capture(),eq(1));
        assertEquals("CLOSED",wire.parse(bytes.getValue()).at("/navigationSession/state").asText());
    }
}
