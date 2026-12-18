package com.mediassistrover.backend.mqtt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.validation.MqttContractValidator;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Instant;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SpeakStartTest {
    final MqttWire wire=new MqttWire();
    final Job job=Job.builder().status(JobStatus.RUNNING).build();
    final JobStep step=JobStep.builder().stepTypeSnapshot("INTERACT").status(JobStepStatus.PENDING).build();
    final ObjectNode params=wire.object().put("action","SPEAK").put("prompt_key","DEMO_SPEAK");
    final ObjectNode payload=wire.object().put("accepted",true).put("status","START_REQUESTED");
    final ObjectNode frozen=wire.object().put("startMode","ACCEPT_AND_START");
    final RobotCommandOutbox command=RobotCommandOutbox.builder().commandType("EXECUTE_STEP").state("PUBLISHED").payloadJson(frozen).build();
    final MqttRuntimeEvents runtime=mock(MqttRuntimeEvents.class,CALLS_REAL_METHODS);
    SpeakStartTest(){
        params.putObject("data").put("text","Đã tới nơi").put("language_code","vi").put("volume",100).put("speed_wpm",150);
        payload.putObject("start").put("attemptNo",1).put("stepType","INTERACT").set("resolvedInputs",params.deepCopy());
        frozen.putObject("step").put("stepType","INTERACT").set("params",params);
    }
    boolean requested(){
        return Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(runtime,"startRequested",job,step,command,payload,false));
    }
    @Test void onlyNegotiatedSpeechWithFrozenTextMayStart(){
        assertTrue(requested());
        params.withObject("/data").put("text","Other destination");
        assertThrows(BusinessRuleException.class,this::requested);
        frozen.remove("startMode");
        assertThrows(BusinessRuleException.class,this::requested);
        payload.remove("start");payload.put("status","ACCEPTED");
        assertFalse(requested());
    }
    @Test void cancelReplayOrDifferentActionCannotStart(){
        job.setCancelRequestedAt(Instant.now());assertThrows(BusinessRuleException.class,this::requested);
        job.setCancelRequestedAt(null);
        payload.put("replayed",true);assertThrows(BusinessRuleException.class,this::requested);
        payload.remove("replayed");
        params.put("action","OTHER");
        payload.withObject("/start").set("resolvedInputs",params.deepCopy());
        assertThrows(BusinessRuleException.class,this::requested);
    }
    @Test void validatesWireShapeAndExcludesUnrelatedSteps(){
        String id=UUID.randomUUID().toString();
        frozen.put("protocolVersion","1.0").put("contract","MAR-STEP-2").put("messageType","COMMAND")
            .put("commandId",id).put("correlationId",id).put("robotId",id).put("transportSessionId",id)
            .put("commandType","EXECUTE_STEP").put("expiresAt","2026-12-17T15:20:50Z");
        var action=frozen.withObject("/step");
        action.put("jobId",id).put("jobStepId",id).put("stepId",id).put("stepCode","SPEAK")
            .put("visitNo",1).put("operationKey","test").put("timeoutSec",45);
        var validator=new MqttContractValidator();
        assertDoesNotThrow(()->validator.command(frozen));
        action.put("stepType","WAIT").set("params",wire.object().put("wait_type","DURATION").put("duration_sec",3));
        assertThrows(BusinessRuleException.class,()->validator.command(frozen));
    }
}
