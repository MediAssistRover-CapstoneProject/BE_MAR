package com.mediassistrover.backend.speech;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.impl.JobStepInputResolverImpl;
import com.mediassistrover.backend.validation.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListenerFactory;
import org.springframework.transaction.support.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArrivalSpeechPrewarmerTest {
    final ObjectMapper json=new ObjectMapper();
    final JobStepRepository visits=mock(JobStepRepository.class);
    final StepTransitionRepository transitions=mock(StepTransitionRepository.class);
    final JobNavigationSelectionRepository selections=mock(JobNavigationSelectionRepository.class);
    final OpenAiTtsService speech=mock(OpenAiTtsService.class);
    final AbstractPlatformTransactionManager transactions=new AbstractPlatformTransactionManager() {
        protected Object doGetTransaction(){return new Object();}
        protected void doBegin(Object transaction,TransactionDefinition def){}
        protected void doCommit(DefaultTransactionStatus status){}
        protected void doRollback(DefaultTransactionStatus status){}
    };
    final JobStepInputResolverImpl resolver=new JobStepInputResolverImpl(visits,json,
            new StepInputContractValidator(new WorkflowJsonValidator()),mock(StepInputScopeValidator.class),null,null);
    final ArrivalSpeechPrewarmer prewarmer=new ArrivalSpeechPrewarmer(visits,transitions,selections,resolver,speech,transactions);
    final UUID moveId=UUID.randomUUID();
    final String endpoint=UUID.randomUUID().toString();
    final Workflow workflow=Workflow.builder().workflowId(UUID.randomUUID()).schemaVersion(3).build();
    final ObjectNode input=json.createObjectNode().put("endpoint_id",endpoint).put("arrival_text","Đã đến lễ tân.");
    final Job job=Job.builder().jobId(UUID.randomUUID()).status(JobStatus.RUNNING)
            .schemaVersion(3).workflow(workflow).inputJson(input).build();
    final ObjectNode destination=json.createObjectNode();
    final Step source=Step.builder().stepId(UUID.randomUUID()).stepType(StepType.MOVE)
            .workflow(workflow).inputMappingJson(destination).build();
    final JobStep move=JobStep.builder().jobStepId(moveId).step(source).stepTypeSnapshot("MOVE")
            .jobTask(JobTask.builder().job(job).build()).status(JobStepStatus.RUNNING)
            .resolvedInputsJson(json.createObjectNode().put("endpoint_id",endpoint)).build();
    final ObjectNode mapping=json.createObjectNode();
    final ObjectNode data=mapping.putObject("data");
    final Step arrival=Step.builder().stepId(UUID.randomUUID()).stepCode("ARRIVAL").stepType(StepType.INTERACT)
            .enabled(true).timeoutSec(90).maxAttempts(1).workflow(workflow).inputMappingJson(mapping)
            .paramsJson(json.createObjectNode().put("action","SPEAK").put("prompt_key","ARRIVAL")).build();
    final StepTransition route=StepTransition.builder().defaultTransition(true)
            .fromStep(source).toStep(arrival).outcome(TransitionOutcome.SUCCESS).build();

    ArrivalSpeechPrewarmerTest(){
        destination.putObject("endpoint_id").put("$ref","/inputs/endpoint_id");
        data.putObject("text").put("$ref","/inputs/arrival_text");
        job.setSelectedJobStep(move);
        when(visits.findById(moveId)).thenReturn(Optional.of(move));
        when(visits.findByJobId(job.getJobId())).thenReturn(List.of(move));
        when(transitions.findByFromStepStepIdAndOutcomeOrderByPriorityAsc(source.getStepId(),
                TransitionOutcome.SUCCESS)).thenReturn(List.of(route));
    }
    @AfterEach void close(){prewarmer.close();}

    @Test void onlyAfterCommitAndOffTheTransactionThread(){
        try(var ctx=new AnnotationConfigApplicationContext()){
            ctx.registerBean(TransactionalEventListenerFactory.class);
            ctx.getBeanFactory().registerSingleton("prewarmer",prewarmer);
            ctx.refresh();
            var event=new ArrivalSpeechPrewarmer.MoveStarted(moveId);
            var tx=new TransactionTemplate(transactions);
            var origin=Thread.currentThread();
            var thread=new java.util.concurrent.atomic.AtomicReference<Thread>();
            var txActive=new java.util.concurrent.atomic.AtomicBoolean(true);
            when(speech.prewarm(anyString(),anyString(),anyInt())).thenAnswer(call->{
                thread.set(Thread.currentThread());
                txActive.set(TransactionSynchronizationManager.isActualTransactionActive());
                return "READY";
            });
            tx.executeWithoutResult(status->{ctx.publishEvent(event);status.setRollbackOnly();});
            tx.executeWithoutResult(status->{ctx.publishEvent(event);verifyNoInteractions(visits,speech);});
            verify(speech,timeout(3000)).prewarm("Đã đến lễ tân.","vi",150);
            assertNotNull(thread.get());
            assertNotSame(origin,thread.get());
            assertFalse(txActive.get());
            verify(visits,times(1)).findById(moveId);
        }
    }
    @Test void resolvedDeliveryTextAndRateMatchSpeechDispatch(){
        input.put("delivery_arrival_text","At the receiving station.");
        data.putObject("text").put("$ref","/inputs/delivery_arrival_text");
        data.put("speed_wpm",135).put("language_code","en").put("volume",70);
        prewarmer.prepare(moveId);
        verify(speech).prewarm("At the receiving station.","en",135);
        assertSame(move,job.getSelectedJobStep());
        verify(visits,never()).save(any());
    }
    @Test void fallbackUsesBoundSelectorInsteadOfOriginalDestination(){
        destination.putObject("endpoint_id").put("$ref","/outputs/GROUP_TARGET_SELECT/data/endpoint_id");
        data.putObject("text").put("$ref","/outputs/GROUP_TARGET_SELECT/data/arrival_text");
        ObjectNode result=json.createObjectNode();
        ObjectNode target=result.putObject("data").put("endpoint_id",endpoint).put("arrival_text","Đã đến điểm dự phòng.");
        var selector=JobStep.builder().stepCodeSnapshot("GROUP_TARGET_SELECT").status(JobStepStatus.SUCCEEDED)
                .resultJson(result).build();
        when(visits.findByJobId(job.getJobId())).thenReturn(List.of(selector,move));
        when(selections.findByMoveJobStepJobStepId(moveId)).thenReturn(Optional.of(
                JobNavigationSelection.builder().selectorJobStep(selector).moveJobStep(move).build()));
        prewarmer.prepare(moveId);
        verify(speech).prewarm("Đã đến điểm dự phòng.","vi",150);
        target.put("endpoint_id",UUID.randomUUID().toString());
        prewarmer.prepare(moveId);
        target.put("endpoint_id",endpoint);
        data.putObject("text").put("$ref","/inputs/arrival_text");
        prewarmer.prepare(moveId);
        verifyNoMoreInteractions(speech);
    }
    @Test void cancellationChangedTargetAndInactiveVisitsNeverWarm(){
        job.setCancelRequestedAt(Instant.now());prewarmer.prepare(moveId);
        job.setCancelRequestedAt(null);move.setInterruptionReason("STOP");prewarmer.prepare(moveId);
        move.setInterruptionReason(null);job.setSelectedJobStep(null);prewarmer.prepare(moveId);
        job.setSelectedJobStep(move);move.setStatus(JobStepStatus.SUCCEEDED);prewarmer.prepare(moveId);
        move.setStatus(JobStepStatus.RUNNING);input.put("endpoint_id",UUID.randomUUID().toString());prewarmer.prepare(moveId);
        verifyNoInteractions(speech);
    }
    @Test void skipsConditionalOrNonSpeechNextStepAndUnknownOutputs(){
        route.setDefaultTransition(false);prewarmer.prepare(moveId);
        route.setDefaultTransition(true);arrival.setEnabled(false);prewarmer.prepare(moveId);
        arrival.setEnabled(true);arrival.setStepType(StepType.CONTROL_HARDWARE);prewarmer.prepare(moveId);
        arrival.setStepType(StepType.INTERACT);data.putObject("text").put("$ref","/outputs/MOVE/new_text");
        prewarmer.prepare(moveId);
        verifyNoInteractions(speech);
    }
}
