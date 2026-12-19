package com.mediassistrover.backend.mqtt;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.validation.MqttContractValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MoveStartAcknowledgementTest {
    private final Clock clock=Clock.fixed(Instant.parse("2026-12-17T04:00:00Z"),ZoneOffset.UTC);
    private final UUID robot=UUID.randomUUID(), jobId=UUID.randomUUID(), step=UUID.randomUUID();
    private final UUID producer=UUID.randomUUID(), sessionId=UUID.randomUUID(), message=UUID.randomUUID(), command=UUID.randomUUID();
    private final MqttWire wire=new MqttWire();
    private final MqttContractValidator contracts=new MqttContractValidator();
    private final RobotMqttInboxRepository inbox=mock(RobotMqttInboxRepository.class);
    private final MqttRuntimeEvents runtime=mock(MqttRuntimeEvents.class);
    private final MqttPublicationPlans plans=mock(MqttPublicationPlans.class);
    private final PahoMqttTransport transport=mock(PahoMqttTransport.class);
    private final MqttDurablePublisher publisher=new MqttDurablePublisher(plans,transport,wire,contracts);
    private final CompletableFuture<Void> puback=new CompletableFuture<>();
    private final MqttInboundRouter router;
    private final List<String> phases=new ArrayList<>();
    private boolean failCommit, failPublish;
    private final AbstractPlatformTransactionManager transactions=new AbstractPlatformTransactionManager() {
        protected Object doGetTransaction(){return new Object();}
        protected void doBegin(Object transaction,TransactionDefinition definition){}
        protected void doCommit(DefaultTransactionStatus status){
            if(failCommit)throw new TransactionSystemException("Commit failed");
            phases.add("commit");
        }
        protected void doRollback(DefaultTransactionStatus status){phases.add("rollback");}
        protected void doCleanupAfterCompletion(Object transaction){phases.add("cleanup");}
    };

    MoveStartAcknowledgementTest() {
        var properties=new MqttProperties();
        properties.setEnabled(true);
        properties.setRobotIds(Set.of(robot));
        var jobs=mock(JobRepository.class);
        var robots=mock(RobotRepository.class);
        var sessions=mock(RobotMqttSessionRepository.class);
        var registry=mock(MqttSessionRegistry.class);
        var session=new RobotMqttSession();
        session.setProducerSessionId(producer);
        session.setTransportSessionId(sessionId);
        when(jobs.lockById(jobId)).thenReturn(Optional.of(Job.builder().jobId(jobId).build()));
        when(robots.findByIdForUpdate(robot)).thenReturn(Optional.of(Robot.builder().robotId(robot).build()));
        when(sessions.lock(robot)).thenReturn(Optional.of(session));
        when(registry.owned(session)).thenReturn(true);
        when(inbox.insertCommittedStart(eq(message),eq(robot),eq(producer),eq(1L),eq(sessionId),
                anyString(),anyString(),anyString(),anyString(),eq(clock.instant()))).thenReturn(1);
        doAnswer(call->{phases.add("apply");return null;}).when(runtime).apply(any(),any());
        when(transport.connected()).thenReturn(true);
        when(transport.publish(anyString(),any(),anyInt())).thenAnswer(call->{
            phases.add("publish");
            if(failPublish)throw new BusinessRuleException("Transport unavailable");
            return puback;
        });
        var store=new MqttInboxStore(inbox,robots,sessions,properties,registry,wire,clock);
        var processor=new MqttInboxProcessor(inbox,jobs,robots,sessions,mock(RobotCommandOutboxRepository.class),
                registry,runtime,mock(MqttJobSafety.class),wire,clock,store,publisher);
        // Exercise the actual @Transactional method and Spring's commit/rollback callbacks.
        var interceptor=new TransactionInterceptor();
        interceptor.setTransactionManager(transactions);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy=new ProxyFactory(processor);
        proxy.addAdvice(interceptor);
        router=new MqttInboundRouter(properties,wire,contracts,registry,store,(MqttInboxProcessor)proxy.getProxy(),
                publisher,null,null,null,null);
    }

    @AfterEach void close(){publisher.destroy();}

    private void route(boolean legacy) {
        var start=wire.object().put("stepType","MOVE").put("attemptNo",1);
        start.putObject("resolvedInputs").put("map_id",UUID.randomUUID().toString())
                .put("endpoint_id",UUID.randomUUID().toString()).put("mode","NORMAL").put("max_speed_mps",0.2);
        var ack=wire.object().put("commandType","EXECUTE_STEP").put("commandId",command.toString())
                .put("accepted",true).put("status","START_REQUESTED");
        ack.set("start",start);
        var event=new MqttWire.Envelope("1.0",message,"move:1",command,robot,jobId,step,
                legacy?"STEP_STARTED":"COMMAND_ACK",clock.instant().toString(),producer,1,sessionId,legacy?start:ack);
        router.route(MqttTopics.topic(robot,"events"),wire.bytes(wire.tree(event)),1,false);
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void queuesExactlyOnceBetweenCommitAndConnectionCleanup(boolean legacy) {
        route(legacy);
        assertEquals(List.of("apply","commit","publish","cleanup"),phases);
        var expected=wire.eventAck(robot,sessionId,message,true);
        verify(transport).publish(eq(MqttTopics.topic(robot,"event-acks")),argThat(bytes->wire.parse(bytes).equals(expected)),eq(1));
        verifyNoInteractions(plans);
        puback.complete(null);
        verify(plans,timeout(2000)).eventAcknowledged(message,sessionId);
    }

    @Test void failedCommitNeverPublishes() {
        failCommit=true;
        assertThrows(TransactionSystemException.class,()->route(false));
        verifyNoInteractions(transport,plans);
    }

    @Test void failedRuntimeTransitionRollsBackWithoutAck() {
        doThrow(new IllegalStateException("Unavailable")).when(runtime).apply(any(),any());
        assertThrows(IllegalStateException.class,()->route(false));
        assertEquals(List.of("rollback","cleanup"),phases);
        verifyNoInteractions(transport,plans);
    }

    @Test void unavailableSynchronizationFallsBackToRouterAfterProxyReturns() {
        transactions.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        route(false);
        assertEquals(List.of("apply","commit","cleanup","publish"),phases);
        verifyNoInteractions(plans);
    }

    @Test void failedPublishLeavesCommittedReceiptForDurableRetry() {
        failPublish=true;
        assertDoesNotThrow(()->route(false));
        assertEquals(List.of("apply","commit","publish","cleanup"),phases);
        verifyNoInteractions(plans);
    }
}
