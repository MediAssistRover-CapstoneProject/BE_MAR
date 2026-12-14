package com.mediassistrover.backend.service;

import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.security.AccountPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

@Service @RequiredArgsConstructor
public class RobotRealtimeEventStream {
    public record Changed(UUID robotId) { }
    private record Subscription(AccountPrincipal actor,SseEmitter emitter,boolean guidance) { }
    private final NavigationGuidanceService navigation;
    // One lookup per active robot, shared across admin tabs, never on the MQTT thread.
    private final ConcurrentMap<UUID,Long> guidanceDue=new ConcurrentHashMap<>();
    private final Set<UUID> guidanceQueued=ConcurrentHashMap.newKeySet();
    private final Set<UUID> finalGuidance=ConcurrentHashMap.newKeySet();
    private final RobotRealtimeViewService snapshots;
    private final Clock clock;
    private final ConcurrentMap<UUID,CopyOnWriteArrayList<Subscription>> subscribers=new ConcurrentHashMap<>();
    private final java.util.Set<UUID> queued=ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingState=ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<UUID,com.mediassistrover.backend.mqtt.NavigationLivePoseService.Pose> latestPoses=new ConcurrentHashMap<>();
    private final Set<UUID> poseQueued=ConcurrentHashMap.newKeySet();
    private final ExecutorService poses=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(256),
            task->{var thread=new Thread(task,"mar-live-pose");thread.setDaemon(true);return thread;},new ThreadPoolExecutor.AbortPolicy());
    private final ExecutorService updates=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(256),
            task->{var thread=new Thread(task,"mar-robot-ui");thread.setDaemon(true);return thread;},new ThreadPoolExecutor.AbortPolicy());

    public SseEmitter subscribe(UUID robotId,AccountPrincipal actor,boolean guidance) {
        snapshots.snapshot(robotId);
        long ttl=actor.tokenExpiresAt()==null?300_000:Math.min(300_000,Duration.between(Instant.now(clock),actor.tokenExpiresAt()).toMillis());
        SseEmitter emitter=new SseEmitter(Math.max(1,ttl));
        Subscription subscription=new Subscription(actor,emitter,
                guidance && actor.role()==com.mediassistrover.backend.enums.Role.ADMIN);
        subscribers.compute(robotId,(id,current)->{var list=current==null?new CopyOnWriteArrayList<Subscription>():current;
            if(list.size()>=64)throw new BusinessRuleException("Too many robot realtime subscriptions");list.add(subscription);return list;});
        Runnable remove=()->unsubscribe(robotId,subscription);
        emitter.onCompletion(remove);emitter.onTimeout(remove);emitter.onError(error->remove.run());enqueue(robotId);return emitter;
    }
    private void unsubscribe(UUID robot,Subscription subscription){
        subscribers.computeIfPresent(robot,(id,list)->{
            list.remove(subscription);
            if(list.stream().noneMatch(Subscription::guidance)){
                guidanceDue.remove(id);
                finalGuidance.remove(id);
            }
            return list.isEmpty()?null:list;
        });
    }
    @TransactionalEventListener(phase=TransactionPhase.AFTER_COMMIT)
    public void changed(Changed event){snapshots.invalidate(event.robotId());enqueue(event.robotId());}
    /** Periodic state event doubles as SSE keepalive and exposes heartbeat/pose freshness transitions. */
    public void heartbeat(){subscribers.keySet().forEach(this::enqueue);}
    @org.springframework.context.event.EventListener
    public void pose(com.mediassistrover.backend.mqtt.NavigationLivePoseService.Pose event){
        if(!subscribers.containsKey(event.robotId()))return;
        latestPoses.put(event.robotId(),event);enqueuePose(event.robotId());
        if(guidanceDue.containsKey(event.robotId()))enqueueGuidance(event.robotId());
    }
    private void enqueuePose(UUID robot){
        if(!poseQueued.add(robot))return;
        try{poses.execute(()->{
            try{var value=latestPoses.remove(robot);if(value!=null)
                for(var subscription:subscribers.getOrDefault(robot,new CopyOnWriteArrayList<>()))send(robot,subscription,"robot-pose",value.value());
            }finally{poseQueued.remove(robot);if(latestPoses.containsKey(robot))enqueuePose(robot);}
        });}catch(RejectedExecutionException ignored){poseQueued.remove(robot);latestPoses.remove(robot);}
    }
    private boolean wantsGuidance(UUID robot) {
        var list=subscribers.get(robot);
        return list!=null && list.stream().anyMatch(Subscription::guidance);
    }
    private void enqueueGuidance(UUID robot) {
        if(!wantsGuidance(robot)){guidanceDue.remove(robot);finalGuidance.remove(robot);return;}
        Long due=guidanceDue.get(robot);
        if(!finalGuidance.contains(robot) && (due==null || System.nanoTime()-due<0))return;
        if(!guidanceQueued.add(robot))return;
        try {updates.execute(()->{
            try {
                boolean finished=finalGuidance.remove(robot);
                if(!wantsGuidance(robot))return;
                if(guidanceDue.computeIfPresent(robot,(id,old)->System.nanoTime()+650_000_000L)==null && !finished)return;
                var result=navigation.view(robot);
                if(finalGuidance.contains(robot))return;
                for(var sub:subscribers.getOrDefault(robot,new CopyOnWriteArrayList<>()))
                    if(sub.guidance())send(robot,sub,"robot-guidance",result);
            } catch(RuntimeException ignored){
                // The next pose or periodic state update can retry this display-only query.
            } finally {
                guidanceQueued.remove(robot);
                // MOVE can end while a tracking query is in flight. Retain the
                // final ARRIVED/STOPPED lookup even if there is no next pose.
                if(finalGuidance.contains(robot))enqueueGuidance(robot);
            }
        });} catch(RejectedExecutionException ignored){guidanceQueued.remove(robot);}
    }
    private void enqueue(UUID robotId) {
        if(!subscribers.containsKey(robotId))return;
        pendingState.add(robotId);
        if(!queued.add(robotId))return;
        try {updates.execute(()->{
            pendingState.remove(robotId);
            try {
                // One snapshot per robot, independent of viewer count; never query DB or
                // write to a browser on the MQTT/transaction completion thread.
                var value=snapshots.snapshot(robotId);
                for(var subscription:subscribers.getOrDefault(robotId,new CopyOnWriteArrayList<>()))send(robotId,subscription,value);
                if("MOVE".equals(value.selectedStepType()) && value.navigationPlan()!=null
                        && value.selectedJobStepId()!=null
                        && value.selectedJobStepId().toString().equals(value.navigationPlan().path("jobStepId").asText())
                        && wantsGuidance(robotId)){
                    guidanceDue.putIfAbsent(robotId,System.nanoTime());
                    enqueueGuidance(robotId);
                } else {
                    if(guidanceDue.remove(robotId)!=null)finalGuidance.add(robotId);
                    if(finalGuidance.contains(robotId))enqueueGuidance(robotId);
                }
            } catch(RuntimeException ignored) {
                // Next committed state/keepalive retries. No robot command is affected.
            } finally {
                queued.remove(robotId);
                if(pendingState.remove(robotId))enqueue(robotId);
            }
        });} catch(RejectedExecutionException ignored) {queued.remove(robotId);pendingState.remove(robotId);}
    }
    private void send(UUID robotId,Subscription subscription,RobotRealtimeSnapshotService.Snapshot value){send(robotId,subscription,"robot-state",value);}
    private void send(UUID robotId,Subscription subscription,String name,Object value){synchronized(subscription){try{
        if(subscription.actor().tokenExpiresAt()!=null&&!subscription.actor().tokenExpiresAt().isAfter(Instant.now(clock)))throw new IllegalStateException("Expired subscription");
        subscription.emitter().send(SseEmitter.event().name(name).data(value));
    }catch(Exception ex){unsubscribe(robotId,subscription);subscription.emitter().complete();}}}
    @jakarta.annotation.PreDestroy public void destroy(){updates.shutdownNow();poses.shutdownNow();latestPoses.clear();subscribers.values().forEach(list->list.forEach(s->s.emitter().complete()));subscribers.clear();}
}
