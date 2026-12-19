package com.mediassistrover.backend.config;

import com.mediassistrover.backend.service.JobSuspensionService.VoicePatrolStop;
import com.mediassistrover.backend.service.WorkflowOrchestratorService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.event.TransactionalEventListenerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.util.UUID;

import static org.mockito.Mockito.*;

class VoicePatrolOrchestrationTest {
    @Test void stopIsDeliveredOnlyAfterCommitAndShutdownLeavesTheDurablePathAlone() {
        var orchestrator=mock(WorkflowOrchestratorService.class);
        var scheduler=new WorkflowOrchestrationScheduler(null,orchestrator,null,null,null,null,null);
        var stop=new VoicePatrolStop(UUID.randomUUID(),UUID.randomUUID());
        var ready=new com.mediassistrover.backend.service.OrchestrationWorkService.Requested(UUID.randomUUID());
        try (var context=new AnnotationConfigApplicationContext()) {
            context.registerBean(TransactionalEventListenerFactory.class);
            context.registerBean(WorkflowOrchestrationScheduler.class,()->scheduler);
            context.refresh();
            for(int outcome:new int[]{TransactionSynchronization.STATUS_ROLLED_BACK,TransactionSynchronization.STATUS_COMMITTED}) {
                TransactionSynchronizationManager.setActualTransactionActive(true);
                TransactionSynchronizationManager.initSynchronization();
                try {
                    context.publishEvent(stop);
                    context.publishEvent(ready);
                    verifyNoInteractions(orchestrator);
                    TransactionSynchronizationUtils.triggerAfterCompletion(outcome);
                } finally {
                    TransactionSynchronizationManager.clearSynchronization();
                    TransactionSynchronizationManager.setActualTransactionActive(false);
                }
            }
            verify(orchestrator,timeout(1500)).advanceVoiceStop(stop);
            verify(orchestrator,timeout(1500)).advance(ready.jobId());
            scheduler.stopVoiceExecutor();
            scheduler.onVoiceStop(stop);
            scheduler.onRequested(ready);
            verifyNoMoreInteractions(orchestrator);
        }
    }
}
