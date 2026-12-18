package com.mediassistrover.backend.service;
import com.mediassistrover.backend.dto.alert.response.AlertResponses.AlertResponse;
import com.mediassistrover.backend.security.AccountPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.event.EventListener;
@Service @RequiredArgsConstructor @Slf4j
public class StaffNoticeStream {
 private final AlertService alerts;private final StaffMeService me;
 private final RestrictedObservations observations;
 private final com.mediassistrover.backend.repository.RevokedTokenRepository revoked;
 // At most one refresh in progress and one queued. Re-read authorized rows
 // on the worker, never hold up a robot transaction on a phone connection.
 private final ExecutorService immediate=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
     new ArrayBlockingQueue<>(1),Thread.ofPlatform().daemon().name("staff-notice-",0).factory(),
     new ThreadPoolExecutor.DiscardPolicy());
 private final AtomicBoolean refreshInbox=new AtomicBoolean();
 private static final long KEEP_ALIVE_NANOS=TimeUnit.SECONDS.toNanos(15);
 private record Client(AccountPrincipal actor,SseEmitter emitter,boolean includePatrol,Snapshot snapshot) {
  private Client(AccountPrincipal actor,SseEmitter emitter,boolean includePatrol) {
   this(actor,emitter,includePatrol,new Snapshot());
  }
 }
 private static final class Snapshot {
  private List<AlertResponse> rows;
  private List<RestrictedObservations.Hint> previews;
  private long lastSentAt;
 }
 private final List<Client> clients=new CopyOnWriteArrayList<>();
 public SseEmitter subscribe(AccountPrincipal actor,boolean includePatrol){me.requireActiveProfile(actor);
  if(clients.stream().filter(c->c.actor().accountId().equals(actor.accountId())).count()>=8)throw new com.mediassistrover.backend.exception.BusinessRuleException("Too many notification streams");
  var emitter=new SseEmitter(0L);var client=new Client(actor,emitter,includePatrol);clients.add(client);
  emitter.onCompletion(()->clients.remove(client));emitter.onTimeout(()->clients.remove(client));emitter.onError(e->clients.remove(client));
  try{send(client,true);}catch(Exception e){disconnect(client,e);throw new com.mediassistrover.backend.exception.BusinessRuleException("Unable to open notification stream");}
  return emitter;
 }
 @EventListener public void changed(RestrictedObservations.Changed event){
  if(clients.isEmpty())return;
  if(event.refreshInbox())refreshInbox.set(true);
  immediate.execute(()->{
   boolean inbox=refreshInbox.getAndSet(false);
   for(var c:clients)if(c.includePatrol())try{send(c,inbox);}catch(Exception e){disconnect(c,e);}
  });
 }
 @org.springframework.scheduling.annotation.Scheduled(fixedDelay=2000) public void refresh(){for(var c:clients)try{
  send(c,true);
 }catch(Exception e){disconnect(c,e);}}
 private void send(Client c,boolean inbox)throws IOException{
  Snapshot snapshot=c.snapshot();
  synchronized(snapshot){
   if(c.actor().tokenExpiresAt()!=null&&!c.actor().tokenExpiresAt().isAfter(java.time.Instant.now()))throw new IllegalStateException("Token expired");
   if(c.actor().jti()!=null && revoked.existsByJti(c.actor().jti()))throw new IllegalStateException("Token revoked");
   me.requireActiveProfile(c.actor());
   if(c.includePatrol()){
    var hints=observations.visible(c.actor());
    if(!hints.equals(snapshot.previews)){
     c.emitter().send(SseEmitter.event().name("restricted-observations").data(hints));
     snapshot.previews=hints;
    }
   }
   if(!inbox)return;
   var rows=alerts.staffInbox(c.actor(),c.includePatrol());
   long now=System.nanoTime();
   if(!rows.equals(snapshot.rows)){
    c.emitter().send(SseEmitter.event().name("alerts").data(rows));
    snapshot.rows=rows;
    snapshot.lastSentAt=now;
   }else if(now-snapshot.lastSentAt>=KEEP_ALIVE_NANOS){
    c.emitter().send(SseEmitter.event().comment("keep-alive"));
    snapshot.lastSentAt=now;
   }
  }
 }
 private void disconnect(Client c,Exception e){
  clients.remove(c);log.warn("Staff notification stream closed for account {}: {}",c.actor().accountId(),e.getClass().getSimpleName());
  c.emitter().completeWithError(e);
 }
 @jakarta.annotation.PreDestroy public void close(){immediate.shutdownNow();clients.forEach(c->c.emitter().complete());clients.clear();}
}
