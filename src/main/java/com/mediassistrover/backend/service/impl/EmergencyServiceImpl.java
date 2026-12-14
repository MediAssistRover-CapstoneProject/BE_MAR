package com.mediassistrover.backend.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.dto.emergency.request.EmergencyRequests.*;
import com.mediassistrover.backend.dto.emergency.response.EmergencyResponses.*;
import com.mediassistrover.backend.dto.pi.request.PiEnvelope;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.*;
import com.mediassistrover.backend.service.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

@Service @RequiredArgsConstructor @Transactional(readOnly=true)
public class EmergencyServiceImpl implements EmergencyService {
    private final EmergencyIncidentRepository incidentRepository; private final ServiceRequestRepository requestRepository;
    private final RobotRepository robotRepository; private final FacilityMapRepository mapRepository;
    private final EndpointRepository endpointRepository; private final AccountRepository accountRepository;
    private final AlertRepository alertRepository; private final AlertRecipientRepository recipientRepository;
    private final AlertService alertService;
    private final JobRepository jobRepository; private final AuditService auditService;
    private final ObjectMapper objectMapper; private final Clock clock;
    private final OrchestrationWorkService wakeups;
    private final com.mediassistrover.backend.mqtt.MqttWire wire;
    private final com.mediassistrover.backend.validation.DeviceResourceScopePolicy deviceScope;
    private final com.mediassistrover.backend.storage.MediaReferenceValidator mediaReferences;
    private final com.mediassistrover.backend.validation.StaffOperationalScopePolicy staffScope;
    private final EmergencyFlowService emergencyFlow;
    private final com.mediassistrover.backend.media.MediaSessionService mediaSessions;
    private final PatrolInterruptionEvents patrolInterruptions;
    private final JobCancellationService cancellation;
    private final com.mediassistrover.backend.mapper.RequestJobMapper jobMapper;

    @Override @Transactional
    public Map<String,Object> cancelFall(UUID id,String reason,AccountPrincipal actor,RequestMetadata metadata) {
        Account account=staffScope.requireCurrentStaffOrAdmin(actor);
        // All active staff may cancel falls; no assignment/view-scope escalation for other APIs.
        EmergencyIncident incident=incidentForUpdate(id);
        if(!incident.isSuspectedFall())throw new BusinessRuleException("Only fall incidents support this cancellation");
        boolean terminal=Set.of(EmergencyIncidentStatus.RESOLVED,EmergencyIncidentStatus.CLOSED,EmergencyIncidentStatus.FALSE_ALARM).contains(incident.getStatus());
        if(!terminal) {
            Instant now=clock.instant();incident.setStatus(EmergencyIncidentStatus.CLOSED);
            incident.setClosedAt(now);incident.setResolvedByAccount(account);incident.setResolutionNote(reason);
            for(var alert:alertRepository.findByIncidentIncidentId(id))alert.setStatus(AlertStatus.CLOSED);
            cancelIncidentJobs(id,account,reason,metadata);
            auditService.record(account,"FALL_CANCELLED","EmergencyIncident",id,null,Map.of("reason",reason,"status","CLOSED"),metadata);
            releasePatrolHold(incident);
        }
        var related=requestRepository.findByRelatedIncidentId(id).map(request->jobRepository.findByServiceRequestServiceRequestId(request.getServiceRequestId()))
                .orElseGet(List::of).stream().map(jobMapper::toResponse).toList();
        return Map.of("incident",response(incident),"jobs",related);
    }

    private void cancelIncidentJobs(UUID incidentId,Account actor,String reason,RequestMetadata metadata) {
        requestRepository.findByRelatedIncidentId(incidentId).ifPresent(found->{
            var request=requestRepository.lockById(found.getServiceRequestId()).orElseThrow();
            request.setStatus(ServiceRequestStatus.CANCELLED);request.setCancelledAt(clock.instant());
            for(var candidate:jobRepository.findByServiceRequestServiceRequestId(request.getServiceRequestId())) {
                Job job=jobRepository.lockById(candidate.getJobId()).orElseThrow();
                if(!Set.of(JobStatus.SUCCEEDED,JobStatus.FAILED).contains(job.getStatus()))cancellation.cancel(job,actor,reason,metadata);
            }
        });
    }


    @Override @Transactional public SosResponse createSos(PiEnvelope<SosPayload> e,DevicePrincipal actor,RequestMetadata md){
        Robot authenticated=deviceScope.requireCurrentDevice(actor);validateEnvelope(e,actor);
        Robot robot=robotRepository.findByIdForUpdate(authenticated.getRobotId()).orElseThrow(()->new ResourceNotFoundException("Robot not found"));
        if(robot.getDeviceSecretHash()==null||robot.getDeviceTokenVersion()!=actor.tokenVersion()||!robot.getRobotCode().equals(actor.robotCode()))throw new org.springframework.security.access.AccessDeniedException("Device session is no longer valid");
        String key=operationKey(e);ServiceRequest previous=requestRepository.findByIdempotencyKey(key).orElse(null);if(previous!=null)return existing(previous,e);
        SosPayload p=e.payload();if((p.xM()==null)!=(p.yM()==null))throw new BusinessRuleException("xM and yM must both be provided or both be null");FacilityMap map=p.mapId()==null?robot.getCurrentMap():map(p.mapId());Endpoint endpoint=p.endpointId()==null?null:endpoint(p.endpointId());if(endpoint!=null&&(map==null||!endpoint.getMap().getMapId().equals(map.getMapId())))throw new BusinessRuleException("Emergency endpoint must belong to incident map");
        ObjectNode data=objectMapper.createObjectNode()
                .put("source_payload_hash",wire.canonicalHash(objectMapper.valueToTree(p)));
        var created=emergencyFlow.create(new EmergencyFlowService.Command(key,robot,map,endpoint,null,
                "SOS",p.severity(),p.description(),p.xM(),p.yM(),e.occurredAt(),
                RequestSourceType.ROBOT_UI,data,"EMERGENCY_SOS_CREATED",md));
        return new SosResponse(response(created.incident()),created.request().getServiceRequestId(),
                created.alert().getAlertId(),created.job()==null?null:created.job().getJobId());
    }
    @Override
    public DeviceIncidentStatusResponse getDeviceIncident(UUID id, DevicePrincipal actor) {
        EmergencyIncident value = incident(id);
        deviceScope.requireIncidentOwner(value, actor);
        ServiceRequest request = requestRepository.findByRelatedIncidentId(id).orElse(null);
        Alert alert = alertRepository.findByIncidentIncidentId(id).stream()
                .filter(a -> "SOS".equals(a.getNotificationType())).min(Comparator.comparing(Alert::getCreatedAt)).orElse(null);
        Job job = request == null ? null : jobRepository.findByServiceRequestServiceRequestId(request.getServiceRequestId())
                .stream().min(Comparator.comparing(Job::getQueuedAt).thenComparing(Job::getJobId)).orElse(null);
        return new DeviceIncidentStatusResponse(value.getIncidentId(), value.getRobot().getRobotId(),
                value.getMap() == null ? null : value.getMap().getMapId(),
                value.getEndpoint() == null ? null : value.getEndpoint().getEndpointId(),
                value.getSeverity(), value.getStatus(), value.getDescription(), value.getXM(), value.getYM(),
                value.getOccurredAt(), value.getAcknowledgedAt(), value.getResolvedAt(), value.getClosedAt(),
                request == null ? null : request.getServiceRequestId(), request == null ? null : request.getStatus(),
                alert == null ? null : alert.getAlertId(), alert == null ? null : alert.getStatus(),
                job == null ? null : job.getJobId(), job == null ? null : job.getStatus(), mediaSessions.sosStatus(value));
    }
    @Override public IncidentResponse get(UUID id,boolean includeDeleted,AccountPrincipal actor){EmergencyIncident value=incident(id);staffScope.requireIncidentAccess(value,actor);if(!includeDeleted&&value.getArchivedAt()!=null)throw new ResourceNotFoundException("EmergencyIncident not found: "+id);return response(value);}
    @Override public Page<IncidentResponse> list(EmergencyIncidentStatus status,EmergencyIncidentSeverity severity,String type,UUID mapId,UUID roomId,Instant from,Instant to,boolean includeDeleted,AccountPrincipal actor,Pageable p){
        staffScope.requireCurrentStaffOrAdmin(actor);validateWindow(from,to);String normalized=normalize(type);
        if(includeDeleted&&actor.role()!=Role.ADMIN)throw new org.springframework.security.access.AccessDeniedException("includeDeleted requires ADMIN");
        if(actor.role()==Role.ADMIN){List<EmergencyIncident> rows=incidentRepository.search(status,severity,normalized,mapId,roomId,from,to,Pageable.unpaged(p.getSort())).getContent().stream().filter(i->includeDeleted||i.getArchivedAt()==null).toList();int start=(int)Math.min(p.getOffset(),rows.size());int end=Math.min(start+p.getPageSize(),rows.size());return new PageImpl<>(rows.subList(start,end).stream().map(this::response).toList(),p,rows.size());}
        List<EmergencyIncident> scoped=incidentRepository.search(status,severity,normalized,mapId,roomId,from,to,Pageable.unpaged(p.getSort())).getContent().stream().filter(i->i.getArchivedAt()==null)
                .filter(i->staffScope.canAccessIncident(i,actor)).toList();
        int start=(int)Math.min(p.getOffset(),scoped.size());int end=Math.min(start+p.getPageSize(),scoped.size());
        return new PageImpl<>(scoped.subList(start,end).stream().map(this::response).toList(),p,scoped.size());
    }
    @Override @Transactional
    public IncidentResponse acknowledge(UUID id, AccountPrincipal actor, RequestMetadata metadata) {
        EmergencyIncident incident = incidentForUpdate(id);
        staffScope.requireIncidentAccess(incident, actor);
        Account account = staffScope.requireCurrentStaffOrAdmin(actor);
        if (incident.getStatus() != EmergencyIncidentStatus.OPEN) {
            if (incident.getStatus() == EmergencyIncidentStatus.ACKNOWLEDGED
                    && incident.getAcknowledgedByAccount() != null
                    && incident.getAcknowledgedByAccount().getAccountId().equals(actor.accountId()))
                return response(incident);
            throw new BusinessRuleException("Only OPEN incident can be acknowledged");
        }
        Instant now = clock.instant();
        for (Alert alert : alertRepository.findByIncidentIncidentId(id)) {
            if (alert.getStatus() != AlertStatus.OPEN) continue;
            if (alert.isRequireAck()) alertService.acknowledge(alert.getAlertId(), actor, metadata);
            else if ("SOS_ESCALATED".equals(alert.getNotificationType())) alert.setStatus(AlertStatus.CLOSED);
        }
        incident.setStatus(EmergencyIncidentStatus.ACKNOWLEDGED);
        incident.setAcknowledgedByAccount(account);
        incident.setAcknowledgedAt(now);
        mediaSessions.incidentChanged(incident);
        audit(account, "EMERGENCY_ACKNOWLEDGED", incident, metadata);
        return response(incident);
    }
    @Override @Transactional
    public IncidentResponse confirm(UUID id, AccountPrincipal actor, RequestMetadata metadata) {
        EmergencyIncident incident = incidentForUpdate(id);
        staffScope.requireIncidentAccess(incident, actor);
        Account account = staffScope.requireCurrentStaffOrAdmin(actor);
        if (incident.getArchivedAt() != null || !incident.supportsResponderConfirmation())
            throw new BusinessRuleException("An active SOS or suspected fall incident is required");
        if (actor.role() != Role.ADMIN && !incident.isSosResponder(actor.accountId()))
            throw new org.springframework.security.access.AccessDeniedException("Only the assigned SOS responder can confirm");
        if (incident.getStatus() == EmergencyIncidentStatus.IN_PROGRESS) return response(incident);
        if (!Set.of(EmergencyIncidentStatus.OPEN, EmergencyIncidentStatus.ACKNOWLEDGED).contains(incident.getStatus()))
            throw new BusinessRuleException("Only OPEN or ACKNOWLEDGED incidents can be confirmed");
        if (incident.isSuspectedFall()) mediaSessions.requireActiveFallReview(incident, actor);
        if (incident.getStatus() == EmergencyIncidentStatus.OPEN) acknowledge(id, actor, metadata);
        startHandling(incident, actor, account, metadata);
        audit(account, incident.isSuspectedFall() ? "FALL_CONFIRMED" : "SOS_CONFIRMED", incident, metadata);
        return response(incident);
    }

    @Override @Transactional
    public IncidentResponse start(UUID id, AccountPrincipal actor, RequestMetadata metadata) {
        EmergencyIncident incident = incidentForUpdate(id);
        staffScope.requireIncidentAccess(incident, actor);
        Account account = staffScope.requireCurrentStaffOrAdmin(actor);
        if (incident.isSuspectedFall())
            throw new BusinessRuleException("Confirm the suspected fall before starting handling");
        startHandling(incident, actor, account, metadata);
        return response(incident);
    }

    private void startHandling(EmergencyIncident incident, AccountPrincipal actor, Account account, RequestMetadata metadata) {
        if (incident.getStatus() != EmergencyIncidentStatus.ACKNOWLEDGED)
            throw new BusinessRuleException("Only ACKNOWLEDGED incident can start handling");
        if (actor.role() != Role.ADMIN && (incident.getAcknowledgedByAccount() == null
                || !incident.getAcknowledgedByAccount().getAccountId().equals(actor.accountId())))
            throw new org.springframework.security.access.AccessDeniedException("Incident was acknowledged by another Staff account");
        incident.setStatus(EmergencyIncidentStatus.IN_PROGRESS);
        audit(account, "EMERGENCY_HANDLING_STARTED", incident, metadata);
    }
    @Override @Transactional public IncidentResponse resolve(UUID id,Resolution r,AccountPrincipal actor,RequestMetadata md){mediaReferences.validateEvidenceJson(r.evidence(),"evidence");EmergencyIncident i=incidentForUpdate(id);staffScope.requireIncidentAccess(i,actor);Account account=staffScope.requireCurrentStaffOrAdmin(actor);if(i.getStatus()!=EmergencyIncidentStatus.IN_PROGRESS)throw new BusinessRuleException("Only IN_PROGRESS incident can be resolved");if(actor.role()!=Role.ADMIN&&!i.getAcknowledgedByAccount().getAccountId().equals(actor.accountId()))throw new org.springframework.security.access.AccessDeniedException("Incident is assigned to another Staff account");i.setStatus(EmergencyIncidentStatus.RESOLVED);i.setResolvedByAccount(account);i.setResolvedAt(Instant.now(clock));i.setResolutionNote(r.resolutionNote());i.setResolutionEvidenceJson(r.evidence()==null||r.evidence().isNull()?null:r.evidence().deepCopy());for(Alert a:alertRepository.findByIncidentIncidentId(id))if(a.getStatus()==AlertStatus.ACKNOWLEDGED)a.setStatus(AlertStatus.RESOLVED);Map<String,Object> details=new LinkedHashMap<>();details.put("status",i.getStatus().name());details.put("resolutionNote",r.resolutionNote());if(r.evidence()!=null&&!r.evidence().isNull())details.put("evidence",r.evidence());auditService.record(account,"EMERGENCY_RESOLVED","EmergencyIncident",id,null,details,md);releasePatrolHold(i);return response(i);}
    @Override @Transactional public IncidentResponse close(UUID id,AccountPrincipal actor,RequestMetadata md){EmergencyIncident i=incidentForUpdate(id);staffScope.requireIncidentAccess(i,actor);Account account=staffScope.requireCurrentStaffOrAdmin(actor);if(i.getStatus()!=EmergencyIncidentStatus.RESOLVED)throw new BusinessRuleException("Only RESOLVED incident can be closed");i.setStatus(EmergencyIncidentStatus.CLOSED);i.setClosedAt(Instant.now(clock));for(Alert a:alertRepository.findByIncidentIncidentId(id))if(a.getStatus()==AlertStatus.RESOLVED)a.setStatus(AlertStatus.CLOSED);audit(account,"EMERGENCY_CLOSED",i,md);releasePatrolHold(i);return response(i);}
    @Override @Transactional public IncidentResponse falseAlarm(UUID id,Resolution r,AccountPrincipal actor,RequestMetadata md){mediaReferences.validateEvidenceJson(r.evidence(),"evidence");EmergencyIncident i=incidentForUpdate(id);staffScope.requireIncidentAccess(i,actor);Account account=staffScope.requireCurrentStaffOrAdmin(actor);if(!Set.of(EmergencyIncidentStatus.OPEN,EmergencyIncidentStatus.ACKNOWLEDGED).contains(i.getStatus()))throw new BusinessRuleException("Only OPEN or ACKNOWLEDGED incident can be marked false alarm");if(i.getAcknowledgedByAccount()!=null&&actor.role()!=Role.ADMIN&&!i.getAcknowledgedByAccount().getAccountId().equals(actor.accountId()))throw new org.springframework.security.access.AccessDeniedException("Incident is assigned to another Staff account");i.setStatus(EmergencyIncidentStatus.FALSE_ALARM);i.setResolvedByAccount(account);i.setResolvedAt(Instant.now(clock));i.setClosedAt(i.getResolvedAt());i.setResolutionNote(r.resolutionNote());i.setResolutionEvidenceJson(r.evidence()==null||r.evidence().isNull()?null:r.evidence().deepCopy());for(Alert a:alertRepository.findByIncidentIncidentId(id))a.setStatus(AlertStatus.CLOSED);cancelIncidentJobs(id,account,r.resolutionNote(),md);Map<String,Object> details=new LinkedHashMap<>();details.put("reason",r.resolutionNote());if(r.evidence()!=null&&!r.evidence().isNull())details.put("evidence",r.evidence());auditService.record(account,"EMERGENCY_FALSE_ALARM","EmergencyIncident",id,null,details,md);releasePatrolHold(i);return response(i);}
    @Override @Transactional public IncidentResponse archive(UUID id,String reason,AccountPrincipal actor,RequestMetadata md){EmergencyIncident i=incidentForUpdate(id);staffScope.requireIncidentAccess(i,actor);Account account=staffScope.requireCurrentStaffOrAdmin(actor);if(!Set.of(EmergencyIncidentStatus.CLOSED,EmergencyIncidentStatus.FALSE_ALARM).contains(i.getStatus()))throw new BusinessRuleException("Only CLOSED or FALSE_ALARM incident can be archived");i.setArchivedAt(Instant.now(clock));auditService.record(account,"EMERGENCY_ARCHIVED","EmergencyIncident",id,null,Map.of("reason",reason),md);return response(i);}
    @Override public com.mediassistrover.backend.dto.common.DeletionContracts.DeletionImpactResponse deletionImpact(UUID id,AccountPrincipal actor){EmergencyIncident i=incident(id);staffScope.requireIncidentAccess(i,actor);if(actor.role()!=Role.ADMIN)throw new org.springframework.security.access.AccessDeniedException("Only ADMIN can inspect incident deletion impact");List<Alert> alerts=alertRepository.findByIncidentIncidentId(id);long requests=requestRepository.findByRelatedIncidentId(id).isPresent()?1:0;List<String> blockers=new ArrayList<>();if(!Set.of(EmergencyIncidentStatus.CLOSED,EmergencyIncidentStatus.FALSE_ALARM).contains(i.getStatus()))blockers.add("Incident must be CLOSED or FALSE_ALARM");if(alerts.stream().anyMatch(a->a.getStatus()!=AlertStatus.CLOSED))blockers.add("Incident has Alert that is not CLOSED");if(requests>0)blockers.add("Incident is still referenced by ServiceRequest");return new com.mediassistrover.backend.dto.common.DeletionContracts.DeletionImpactResponse(id,"EmergencyIncident",blockers.isEmpty(),blockers,Map.of("alerts",(long)alerts.size(),"serviceRequests",requests));}
    @Override @Transactional public com.mediassistrover.backend.dto.common.DeletionContracts.HardDeleteResponse forceDelete(UUID id,String reason,AccountPrincipal actor,RequestMetadata md){EmergencyIncident i=incidentForUpdate(id);staffScope.requireIncidentAccess(i,actor);Account account=staffScope.requireCurrentStaffOrAdmin(actor);if(actor.role()!=Role.ADMIN)throw new org.springframework.security.access.AccessDeniedException("Only ADMIN can hard-delete incident");var impact=deletionImpact(id,actor);if(!impact.canHardDelete())throw new BusinessRuleException(String.join(", ",impact.blockers()));long recipients=0;long alerts=0;for(Alert alert:alertRepository.findByIncidentIncidentId(id)){recipients+=recipientRepository.deleteByAlertAlertId(alert.getAlertId());alertRepository.delete(alert);alerts++;}incidentRepository.delete(i);var deleted=Map.of("EmergencyIncident",1L,"Alert",alerts,"AlertRecipient",recipients);auditService.record(account,"EMERGENCY_FORCE_DELETED","EmergencyIncident",id,null,Map.of("reason",reason,"deleted",deleted),md);return new com.mediassistrover.backend.dto.common.DeletionContracts.HardDeleteResponse(id,"EmergencyIncident",deleted);}
    private void releasePatrolHold(EmergencyIncident incident) {
        if (incident.getRobot() == null) return;
        mediaSessions.incidentChanged(incident);
        patrolInterruptions.release(incident.getRobot().getRobotId(), "INCIDENT", incident.getIncidentId());
    }
    private SosResponse existing(ServiceRequest request,PiEnvelope<SosPayload> e){if(request.getRequestType()!=ServiceRequestType.EMERGENCY_SOS||request.getRequestedRobot()==null||!request.getRequestedRobot().getRobotId().equals(e.robotId()))throw new ConflictException("SOS operation key belongs to another request");if(request.getRequestDataJson().has("source_payload_hash") && !request.getRequestDataJson().path("source_payload_hash").asText().equals(wire.canonicalHash(objectMapper.valueToTree(e.payload()))))throw new ConflictException("SOS operation key reused with different payload");EmergencyIncident i=incident(request.getRelatedIncidentId());Alert a=alertRepository.findByOperationKey(operationKey(e)).orElseThrow();Job j=jobRepository.findByServiceRequestServiceRequestId(request.getServiceRequestId()).stream().findFirst().orElse(null);return new SosResponse(response(i),request.getServiceRequestId(),a.getAlertId(),j==null?null:j.getJobId());}
    private void validateEnvelope(PiEnvelope<?> e,DevicePrincipal actor){if(!"1.0".equals(e.protocolVersion())||!"EMERGENCY_SOS".equals(e.messageType()))throw new BusinessRuleException("Invalid SOS protocol or messageType");if(!actor.robotId().equals(e.robotId()))throw new BusinessRuleException("Envelope robotId does not match device token");if(e.jobId()!=null||e.jobStepId()!=null)throw new BusinessRuleException("SOS request must not specify jobId/jobStepId");if(e.occurredAt().isAfter(Instant.now(clock).plusSeconds(300)))throw new BusinessRuleException("occurredAt is too far in the future");}
    private String operationKey(PiEnvelope<?> e){UUID hash=UUID.nameUUIDFromBytes(e.operationKey().getBytes(StandardCharsets.UTF_8));return "SOS:"+e.robotId()+":"+hash;}
    private IncidentResponse response(EmergencyIncident i){return new IncidentResponse(i.getIncidentId(),i.getRobot()==null?null:i.getRobot().getRobotId(),i.getMap()==null?null:i.getMap().getMapId(),i.getEndpoint()==null?null:i.getEndpoint().getEndpointId(),i.getAcknowledgedByAccount()==null?null:i.getAcknowledgedByAccount().getAccountId(),i.getResolvedByAccount()==null?null:i.getResolvedByAccount().getAccountId(),i.getIncidentType(),i.getSeverity(),i.getStatus(),i.getDescription(),i.getXM(),i.getYM(),i.getOccurredAt(),i.getAcknowledgedAt(),i.getResolvedAt(),i.getClosedAt(),i.getDetectionEvent()==null?null:i.getDetectionEvent().getEvidenceRef(),i.getResolutionNote(),i.getResolutionEvidenceJson(),i.getRowVersion(),
                i.getSosResponder()==null?null:i.getSosResponder().getAccountId(),i.getSosRoutingStatus(),i.getSosEscalatedAt());}
    private void audit(Account account,String action,EmergencyIncident i,RequestMetadata md){auditService.record(account,action,"EmergencyIncident",i.getIncidentId(),null,Map.of("status",i.getStatus().name()),md);}
    private void validateWindow(Instant from,Instant to){if(from!=null&&to!=null&&!from.isBefore(to))throw new BusinessRuleException("from must be before to");}
    private String normalize(String value){return value==null||value.isBlank()?null:value.trim();}
    private EmergencyIncident incident(UUID id){return incidentRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("EmergencyIncident not found: "+id));}private EmergencyIncident incidentForUpdate(UUID id){return incidentRepository.lockById(id).orElseThrow(()->new ResourceNotFoundException("EmergencyIncident not found: "+id));}private Robot robot(UUID id){return robotRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Robot not found: "+id));}private FacilityMap map(UUID id){return mapRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Map not found: "+id));}private Endpoint endpoint(UUID id){return endpointRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Endpoint not found: "+id));}private Account account(UUID id){return accountRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Account not found: "+id));}
}
