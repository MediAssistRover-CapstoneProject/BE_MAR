package com.mediassistrover.backend.speech;

import com.fasterxml.jackson.databind.JsonNode;
import com.mediassistrover.backend.entity.JobStep;
import com.mediassistrover.backend.entity.Step;
import com.mediassistrover.backend.enums.JobStatus;
import com.mediassistrover.backend.enums.JobStepStatus;
import com.mediassistrover.backend.enums.StepType;
import com.mediassistrover.backend.enums.TransitionOutcome;
import com.mediassistrover.backend.repository.JobNavigationSelectionRepository;
import com.mediassistrover.backend.repository.JobStepRepository;
import com.mediassistrover.backend.repository.StepTransitionRepository;
import com.mediassistrover.backend.service.JobStepInputResolver;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Best-effort cache fill. Never selects a workflow step or publishes audio to the robot. */
@Service
@Slf4j
@ConditionalOnProperty(prefix="app.tts", name={"enabled","arrival-prewarm"}, havingValue="true")
public class ArrivalSpeechPrewarmer {
    public record MoveStarted(UUID jobStepId) {}
    private record Speech(String text, String language, int speedWpm) {}

    private final JobStepRepository visits;
    private final StepTransitionRepository transitions;
    private final JobNavigationSelectionRepository selections;
    private final JobStepInputResolver resolver;
    private final OpenAiTtsService speech;
    private final TransactionTemplate read;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8),r -> Thread.ofPlatform().daemon().name("arrival-speech").unstarted(r));

    public ArrivalSpeechPrewarmer(JobStepRepository visits, StepTransitionRepository transitions,
                                  JobNavigationSelectionRepository selections, JobStepInputResolver resolver,
                                  OpenAiTtsService speech, PlatformTransactionManager transactions) {
        this.visits=visits;
        this.transitions=transitions;
        this.selections=selections;
        this.resolver=resolver;
        this.speech=speech;
        this.read=new TransactionTemplate(transactions);
        read.setReadOnly(true);
    }

    @TransactionalEventListener(phase=TransactionPhase.AFTER_COMMIT)
    public void moveStarted(MoveStarted event) {
        try {
            worker.execute(() -> prepare(event.jobStepId()));
        } catch (RejectedExecutionException busy) {
            log.debug("ARRIVAL_TTS_SKIPPED move={} reason=BUSY",event.jobStepId());
        }
    }

    void prepare(UUID moveId) {
        long started=System.nanoTime();
        try {
            // Re-read after dequeue. The job may have been cancelled or advanced.
            Speech cue=read.execute(status -> resolve(moveId));
            if(cue==null)return;
            String result=speech.prewarm(cue.text(),cue.language(),cue.speedWpm());
            log.info("ARRIVAL_TTS move={} result={} elapsed_ms={}",moveId,result,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
        } catch (RuntimeException failure) {
            // Never log workflow text or a provider response.
            log.warn("ARRIVAL_TTS_SKIPPED move={} reason={}",moveId,failure.getClass().getSimpleName());
        }
    }

    private Speech resolve(UUID moveId) {
        JobStep move=visits.findById(moveId).orElse(null);
        if(move==null || !"MOVE".equals(move.getStepTypeSnapshot()) || move.getStatus()!=JobStepStatus.RUNNING
                || move.getInterruptionReason()!=null)return null;
        var job=move.getJobTask().getJob();
        if(job.getStatus()!=JobStatus.RUNNING || job.getSelectedJobStep()==null
                || !moveId.equals(job.getSelectedJobStep().getJobStepId())
                || job.getCancelRequestedAt()!=null || job.getSuspendRequestedAt()!=null || job.stopOutstanding())
            return null;

        var routes=transitions.findByFromStepStepIdAndOutcomeOrderByPriorityAsc(
                move.getStep().getStepId(),TransitionOutcome.SUCCESS);
        if(routes.size()!=1 || !routes.getFirst().isDefaultTransition())return null;
        Step next=routes.getFirst().getToStep();
        if(next==null || !next.isEnabled() || next.getStepType()!=StepType.INTERACT
                || !"SPEAK".equals(next.getParamsJson().path("action").asText())
                || next.getInputMappingJson().has("action"))return null;

        // Only immutable job inputs, literals and the committed selector output
        // bound to this MOVE are knowable before the MOVE result exists.
        String endpoint=move.getResolvedInputsJson().path("endpoint_id").asText("");
        if(endpoint.isBlank())return null;
        String endpointRef=move.getStep().getInputMappingJson().at("/endpoint_id/$ref").asText("");
        String groupText=null;
        String groupRef=null;
        if(endpointRef.startsWith("/outputs/")) {
            var selection=selections.findByMoveJobStepJobStepId(moveId).orElse(null);
            if(selection==null)return null;
            JobStep selector=selection.getSelectorJobStep();
            String prefix="/outputs/"+selector.getStepCodeSnapshot()+"/data/";
            if(!endpointRef.equals(prefix+"endpoint_id") || selector.getStatus()!=JobStepStatus.SUCCEEDED
                    || selector.getResultJson()==null || !endpoint.equals(selector.getResultJson().at("/data/endpoint_id").asText()))
                return null;
            groupRef=prefix+"arrival_text";
            groupText=selector.getResultJson().at("/data/arrival_text").asText("");
            if(groupText.isBlank() || !groupRef.equals(next.getInputMappingJson().at("/data/text/$ref").asText()))
                return null;
        } else if(!endpointRef.isEmpty() && (!endpointRef.startsWith("/inputs/")
                || !endpoint.equals(job.getInputJson().at(endpointRef.substring("/inputs".length())).asText())))
            return null;
        if(!known(next.getParamsJson(),groupRef) || !known(next.getInputMappingJson(),groupRef))return null;

        // Resolve exactly as dispatch does. INTERACT has no hardware or MOVE binding side effects.
        var preview=JobStep.builder().step(next).jobTask(move.getJobTask()).build();
        var params=resolver.resolve(preview);
        JsonNode data=params.path("data");
        String text=data.path("text").asText("");
        if(!"SPEAK".equals(params.path("action").asText()) || text.isBlank()
                || groupText!=null && !groupText.equals(text))return null;
        return new Speech(text,data.path("language_code").asText("vi"),data.path("speed_wpm").asInt(150));
    }

    private static boolean known(JsonNode node,String groupRef) {
        return node.findValuesAsText("$ref").stream().allMatch(ref ->
                ref.startsWith("/inputs/") || ref.equals(groupRef));
    }

    @PreDestroy public void close() {worker.shutdownNow();}
}
