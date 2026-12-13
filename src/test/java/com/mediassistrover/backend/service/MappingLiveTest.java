package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.mapping.*;
import com.mediassistrover.backend.mqtt.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.validation.MqttContractValidator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Builds the fixture for Pi test_mapping_live using the backend serializer and an in-memory transport mock. */
class MappingLiveTest {
    @Test void serializeMappingControlForOfflinePiContract() throws Exception {
        var robot = UUID.fromString("11111111-1111-4111-8111-111111111111");
        var session = UUID.fromString("22222222-2222-4222-8222-222222222222");
        var jobId = UUID.fromString("33333333-3333-4333-8333-333333333333");
        var transportId = UUID.fromString("44444444-4444-4444-8444-444444444444");
        var clock = Clock.fixed(Instant.parse("2026-10-14T10:00:00Z"), ZoneOffset.UTC);
        var wire = new MqttWire();
        var jobs = mock(JobRepository.class);
        var sessions = mock(MappingSessionRepository.class);
        var links = mock(RobotMqttSessionRepository.class);
        var registry = mock(MqttSessionRegistry.class);
        var settings = mock(MqttProperties.class);
        var mapping = mock(MappingProperties.class);
        var transport = mock(PahoMqttTransport.class);
        var step = JobStep.builder().status(JobStepStatus.RUNNING).stepTypeSnapshot("WAIT")
                .resolvedInputsJson(wire.object().put("event_type","MAPPING_SAVE_REQUESTED")).build();
        when(jobs.lockById(jobId)).thenReturn(Optional.of(Job.builder().jobId(jobId).status(JobStatus.RUNNING)
                .selectedJobStep(step).build()));
        when(sessions.findByJobId(jobId)).thenReturn(Optional.of(MappingSession.builder().sessionId(session)
                .jobId(jobId).robotId(robot).state("MAPPING").potentiallyOpen(true).build()));
        var link = new RobotMqttSession();
        link.setTransportSessionId(transportId);
        link.setHelloJson(wire.object().put("mappingEnabled",true));
        when(links.findById(robot)).thenReturn(Optional.of(link));
        when(registry.fresh(link)).thenReturn(true);
        when(settings.manages(robot)).thenReturn(true);
        when(settings.isDispatchEnabled()).thenReturn(true);
        when(mapping.isEnabled()).thenReturn(true);
        when(transport.connected()).thenReturn(true);
        when(transport.publish(anyString(),any(byte[].class),eq(0))).thenReturn(CompletableFuture.completedFuture(null));
        var service = new MappingControlService(jobs,sessions,links,registry,settings,mapping,transport,wire,
                new MqttContractValidator(),clock);
        var receipt = service.send(jobId,new MappingControlService.Request(session,0.05,0.0,400));
        var bytes = ArgumentCaptor.forClass(byte[].class);
        verify(transport).publish(anyString(),bytes.capture(),eq(0));
        var message = wire.parse(bytes.getValue());
        assertEquals(receipt.commandId().toString(),message.path("commandId").asText());
        assertEquals("MAPPING_CONTROL",message.path("messageType").asText());
        var output = Path.of("target","mapping-control-fixture.json");
        Files.createDirectories(output.getParent());
        Files.write(output,bytes.getValue());
    }
}
