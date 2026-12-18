package com.mediassistrover.backend.service;

import com.mediassistrover.backend.repository.RevokedTokenRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListenerFactory;
import org.springframework.transaction.support.*;

import java.time.*;
import java.util.*;
import static org.mockito.Mockito.*;

class StaffNoticeStreamTest {
    private final AlertService alerts=mock(AlertService.class);
    private final StaffMeService me=mock(StaffMeService.class);
    private final RevokedTokenRepository revoked=mock(RevokedTokenRepository.class);
    private final AccountPrincipal actor=mock(AccountPrincipal.class);
    private final UUID staff=UUID.randomUUID(),robot=UUID.randomUUID(),map=UUID.randomUUID(),zone=UUID.randomUUID();

    StaffNoticeStreamTest(){
        when(actor.accountId()).thenReturn(staff);
        when(actor.jti()).thenReturn("test-session");
        when(actor.tokenExpiresAt()).thenReturn(Instant.now().plusSeconds(300));
    }

    @Test void confirmedRefreshesPatrolInboxOnlyAfterCommit() {
        var tx=new TransactionTemplate(new AbstractPlatformTransactionManager(){
            protected Object doGetTransaction(){return new Object();}
            protected void doBegin(Object transaction,TransactionDefinition def){}
            protected void doCommit(DefaultTransactionStatus status){}
            protected void doRollback(DefaultTransactionStatus status){}
        });
        try(var ctx=new AnnotationConfigApplicationContext()){
            ctx.registerBean(TransactionalEventListenerFactory.class);
            var now=Instant.now();
            var scope=mock(StaffOperationalScopePolicy.class);
            when(scope.restrictedAlertMapIds(staff,now)).thenReturn(Set.of(map));
            var feed=new RestrictedObservations(scope,ctx,Clock.fixed(now,ZoneOffset.UTC));
            var stream=new StaffNoticeStream(alerts,me,feed,revoked);
            ctx.getBeanFactory().registerSingleton("feed",feed);
            ctx.getBeanFactory().registerSingleton("stream",stream);
            ctx.refresh();
            try {
                stream.subscribe(actor,true);
                stream.subscribe(actor,false);
                var hint=new RestrictedObservations.Hint(UUID.randomUUID(),robot,map,zone,"area",5,
                        "SUSPECTED",now,now.plusSeconds(5),"KEN_BODY");
                tx.executeWithoutResult(status->ctx.publishEvent(hint));
                verify(scope,timeout(2000)).restrictedAlertMapIds(staff,now);
                var event=new RestrictedObservations.Confirmed(robot,map,zone,UUID.randomUUID(),staff,now);
                tx.executeWithoutResult(status->{ctx.publishEvent(event);status.setRollbackOnly();});
                tx.executeWithoutResult(status->{
                    ctx.publishEvent(event);
                    verify(alerts,times(1)).staffInbox(actor,true);
                });
                verify(alerts,timeout(2000).times(2)).staffInbox(actor,true);
                verify(alerts,times(1)).staffInbox(actor,false);
                verifyNoMoreInteractions(alerts);
            } finally { stream.close(); }
        }
    }

    @Test void revokedSessionCannotReadFurtherAlertsOrPreviews(){
        var feed=mock(RestrictedObservations.class);
        var stream=new StaffNoticeStream(alerts,me,feed,revoked);
        try {
            stream.subscribe(actor,true);
            when(revoked.existsByJti("test-session")).thenReturn(true);
            stream.refresh();
            stream.refresh();
            verify(alerts,times(1)).staffInbox(actor,true);
            verify(feed,times(1)).visible(actor);
            verify(revoked,times(2)).existsByJti("test-session");
        } finally { stream.close(); }
    }
}
