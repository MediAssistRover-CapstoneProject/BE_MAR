package com.mediassistrover.backend.mqtt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.validation.*;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SpeechDispatchContractTest {
    @Test void legacyPiGetsTheExistingTwoPhaseCommand() throws Exception {
        assertFalse(dispatch(false).has("startMode"));
    }

    @Test void capablePiGetsOneCommitWithTheOriginalSpeech() throws Exception {
        var command=dispatch(true);
        assertEquals("ACCEPT_AND_START",command.path("startMode").asText());
        assertFalse(command.has("navigationContext"));
        assertEquals("SPEAK",command.at("/step/params/action").asText());
        assertFalse(command.at("/step/params/data/text").asText().isBlank());
        // Used by pi/tools/test_speech.py with MAR_BE_SPEECH_FIXTURE.
        var dir=Files.createDirectories(Path.of("target","contracts"));
        new ObjectMapper().writer().with(com.fasterxml.jackson.core.json.JsonWriteFeature.ESCAPE_NON_ASCII)
                .writeValue(dir.resolve("speech-command.json").toFile(),command);
    }

    private JsonNode dispatch(boolean supportsStart) throws Exception {
        var codec=new ObjectMapper();
        var template=codec.readTree(Path.of("src/main/resources/static/speech-workflow.json").toFile());
        var js=template.at("/graph/steps/0");
        var step=Step.builder().stepId(UUID.randomUUID()).stepCode(js.path("stepCode").asText()).stepType(StepType.INTERACT)
                 .paramsJson(js.path("paramsJson")).inputMappingJson(js.path("inputMappingJson")).build();
        ObjectNode params=(ObjectNode)step.getParamsJson().deepCopy();
        ObjectNode data=(ObjectNode)step.getInputMappingJson().path("data").deepCopy();
        data.put("text",template.at("/workflow/defaultInputsJson/speech_text").asText());
        data.put("language_code",template.at("/workflow/defaultInputsJson/language_code").asText());
        params.set("data",data);
        var id=UUID.randomUUID();var robot=Robot.builder().robotId(id).build();
        var job=Job.builder().jobId(UUID.randomUUID()).robot(robot).beOrchestrated(true).status(JobStatus.RUNNING).build();
        var s=JobStep.builder().jobStepId(UUID.randomUUID()).step(step).jobTask(JobTask.builder().job(job).build())
                .status(JobStepStatus.PENDING).stepCodeSnapshot(step.getStepCode()).stepTypeSnapshot("INTERACT").resolvedInputsJson(params)
                .visitNo(1).operationKey(UUID.randomUUID().toString()).timeoutSecSnapshot(js.path("timeoutSec").asInt()).build();
        job.setSelectedJobStep(s);
        var prop=new MqttProperties();prop.setRobotIds(Set.of(id));prop.setEnabledStepTypes(Set.of("INTERACT"));
        prop.setEnabled(true);prop.setDispatchEnabled(true);
        var hello=codec.createObjectNode();hello.putArray("enabledStepTypes").add("INTERACT");
        if (supportsStart) hello.putArray("capabilities").add("speak-start-commit-v1");
        var session=new RobotMqttSession();session.setRobotId(id);session.setHelloJson(hello);session.setTransportSessionId(UUID.randomUUID());
        var sessions=mock(RobotMqttSessionRepository.class); when(sessions.lock(id)).thenReturn(Optional.of(session));
        var robots=mock(RobotRepository.class);when(robots.findByIdForUpdate(id)).thenReturn(Optional.of(robot));
        var registry=mock(MqttSessionRegistry.class);when(registry.fresh(session)).thenReturn(true);
        var rollout=mock(MqttRolloutService.class);when(rollout.dispatchAllowed()).thenReturn(true);
        var policy=mock(StepExecutionPolicy.class);when(policy.requiresMqtt(step)).thenReturn(true);
        var outbox=mock(RobotCommandOutboxRepository.class);
        var service=new MqttStepDispatchService(prop,policy,registry,sessions,outbox,null,robots,
                mock(StepInputContractValidator.class),mock(StepInputScopeValidator.class),new MqttContractValidator(),new MqttWire(),Clock.systemUTC(),
                null,null,mock(com.mediassistrover.backend.mapping.MappingLifecycleService.class),null,rollout,null,
                mock(org.springframework.context.ApplicationEventPublisher.class));
        service.dispatch(s);
        var captor=org.mockito.ArgumentCaptor.forClass(RobotCommandOutbox.class);
        verify(outbox).save(captor.capture());
        return captor.getValue().getPayloadJson();
    }
}
