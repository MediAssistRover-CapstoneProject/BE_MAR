package com.mediassistrover.backend.service.impl;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.dto.delivery.request.DeliveryRequests.*;
import com.mediassistrover.backend.dto.delivery.response.DeliveryResponses.*;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.mapper.RequestJobMapper;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.*;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.springframework.data.domain.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

@Service @RequiredArgsConstructor @Transactional(readOnly=true)
public class DeliveryServiceImpl implements DeliveryService {
    private final ServiceRequestRepository requestRepository; private final DeliveryRequestRepository deliveryRepository;
    private final DeliveryItemRepository itemRepository; private final FacilityMapRepository mapRepository;
    private final RoomRepository roomRepository; private final EndpointRepository endpointRepository;
    private final EndpointGroupRepository groupRepository; private final AccountRepository accountRepository;
    private final EndpointGroupMemberRepository groupMembers;
    private final AuthVerificationService verificationService; private final RequestJobMapper mapper;
    private final AuditService auditService; private final ObjectMapper objectMapper; private final Clock clock;
    private final JobStepRepository jobStepRepository; private final RuntimeStepCompletionService completionService;
    private final JobRepository jobRepository;
    private final StaffOperationalScopePolicy staffScope;
    private final StaffDutyService duty;
    private final com.mediassistrover.backend.service.FaceAuthService faceAuth;

    @Override @Transactional public DeliveryResponse create(Create r,String key,AccountPrincipal actor,RequestMetadata md){
        staffScope.requireCurrentStaffOrAdmin(actor);validateKey(key);ServiceRequest existing=requestRepository.findByIdempotencyKey(key).orElse(null);
        DeliveryAuthenticationMethod required=DeliveryAuthenticationPolicy.required(r.items().stream().anyMatch(Item::sensitive));
        if(r.authenticationMethod()!=required)throw new BusinessRuleException("DELIVERY_AUTHENTICATION_POLICY_MISMATCH: important goods require face; standard goods require QR");
        if(existing!=null){checkOwner(existing,actor);if(existing.getRequestType()!=ServiceRequestType.DELIVERY)throw new ConflictException("Idempotency-Key was used for another request type");DeliveryRequest previous=delivery(existing.getServiceRequestId());if(previous.getAuthenticationMethod()!=r.authenticationMethod())throw new ConflictException("Idempotency-Key authentication method differs");return response(previous);}
        faceAuth.requireDelivery(r.authenticationMethod(),r.expectedSenderAccountId(),r.expectedReceiverAccountId());
        UUID receiverShiftId=r.receiverShiftId();Shift receiverShift=null;
        if(receiverShiftId!=null){
            if(actor.role()==Role.STAFF&&!actor.accountId().equals(r.expectedSenderAccountId()))throw new org.springframework.security.access.AccessDeniedException("The current staff member must be the sender");
            Shift shift=duty.require(receiverShiftId,r.expectedReceiverAccountId());receiverShift=shift;Endpoint target=duty.target(shift,r.mapId());
            EndpointGroup fallback=duty.fallbackGroup(shift,r.mapId());
            r=new Create(r.mapId(),r.pickupRoomId(),shift.getRoom().getRoomId(),r.pickupEndpointId(),fallback==null?target.getEndpointId():null,fallback==null?null:fallback.getEndpointGroupId(),
                r.expectedSenderAccountId(),r.expectedReceiverAccountId(),fallback==null?TargetMode.ENDPOINT:TargetMode.ENDPOINT_GROUP,shift.getStaffProfile().getAccount().getFullName(),r.recipientContact(),r.requiresConfirmation(),
                r.temperatureRequirement(),r.deliveryDeadline(),r.deliveryNote(),r.items(),r.priority(),r.note(),r.data(),receiverShiftId,r.authenticationMethod());
        }
        if(r.targetMode()==null||r.recipientName()==null||r.recipientName().isBlank())throw new BusinessRuleException("Delivery target and recipient name are required");
        FacilityMap map=map(r.mapId());Endpoint pickup=endpoint(r.pickupEndpointId());Endpoint destination=endpoint(r.deliveryEndpointId());EndpointGroup group=group(r.deliveryGroupId());
        validateMap(map,pickup,"Pickup endpoint");validateTarget(map,r.targetMode(),destination,group);
        Room pickupRoom=room(r.pickupRoomId());Room deliveryRoom=room(r.deliveryRoomId());validateRoomMap(map,pickupRoom);validateRoomMap(map,deliveryRoom);
        if(group!=null && group.getRoom()!=null) {
            var pair=groupMembers.findByEndpointGroupEndpointGroupIdOrderBySequenceNo(group.getEndpointGroupId()).stream().filter(EndpointGroupMember::isActive).toList();
            if(deliveryRoom==null || !deliveryRoom.getRoomId().equals(group.getRoom().getRoomId()) || !group.getRoom().isActive()
                    || group.getSelectionPolicy()!=SelectionPolicy.PRIORITY || pair.size()!=2
                    || pair.getFirst().getSequenceNo()!=1 || pair.get(1).getSequenceNo()!=2
                    || pair.stream().anyMatch(m->!m.getEndpoint().isActive() || !m.getEndpoint().isAccessible()
                        || !map.getMapId().equals(m.getMap().getMapId()) || !map.getMapId().equals(m.getEndpoint().getMap().getMapId())
                        || m.getEndpoint().getRoom()==null || !deliveryRoom.getRoomId().equals(m.getEndpoint().getRoom().getRoomId())))
                throw new BusinessRuleException("Delivery fallback requires two active accessible endpoints in its destination room/map");
        }
        Account expectedSender=expectedStaff(r.expectedSenderAccountId(),"Expected sender");
        Account expectedReceiver=expectedStaff(r.expectedReceiverAccountId(),"Expected receiver");
        ObjectNode data=r.data()!=null&&r.data().isObject()?((ObjectNode)r.data().deepCopy()):objectMapper.createObjectNode();
        data.remove("receiver_shift_id");if(receiverShiftId!=null)data.put("receiver_shift_id",receiverShiftId.toString());
        data.remove(List.of("delivery_endpoint_id","delivery_group_id"));
        data.put("map_id",map.getMapId().toString());data.put("pickup_endpoint_id",pickup.getEndpointId().toString());data.put("target_mode",r.targetMode().name());
        if(destination!=null)data.put("delivery_endpoint_id",destination.getEndpointId().toString());if(group!=null)data.put("delivery_group_id",group.getEndpointGroupId().toString());
        Instant now=Instant.now(clock);Account account=account(actor.accountId());
        ServiceRequest parent=requestRepository.saveAndFlush(ServiceRequest.builder().requestedByAccount(account).requestCode(code("REQ")).requestType(ServiceRequestType.DELIVERY).sourceType(RequestSourceType.STAFF_UI).priority(r.priority()).status(ServiceRequestStatus.DRAFT).requestNote(r.note()).requestDataJson(data).idempotencyKey(key).requestedAt(now).build());
        data.put("service_request_id",parent.getServiceRequestId().toString());parent.setRequestDataJson(data);
        DeliveryRequest delivery=deliveryRepository.save(DeliveryRequest.builder().authenticationMethod(r.authenticationMethod()).serviceRequest(parent).map(map).pickupRoom(pickupRoom).deliveryRoom(deliveryRoom).receiverShift(receiverShift).pickupEndpoint(pickup).deliveryEndpoint(destination).deliveryGroup(group).expectedSenderAccount(expectedSender).expectedReceiverAccount(expectedReceiver).targetMode(r.targetMode()).recipientName(r.recipientName()).recipientContact(r.recipientContact()).requiresConfirmation(true).temperatureRequirement(r.temperatureRequirement()).deliveryDeadline(r.deliveryDeadline()).deliveryNote(r.deliveryNote()).build());
        Set<String> codes=new HashSet<>();for(Item item:r.items()){String normalized=item.itemCode().trim().toUpperCase(Locale.ROOT);if(!codes.add(normalized))throw new BusinessRuleException("Duplicate delivery itemCode: "+normalized);itemRepository.save(DeliveryItem.builder().deliveryRequest(delivery).itemCode(normalized).itemName(item.itemName().trim()).itemCategory(item.itemCategory().trim().toUpperCase(Locale.ROOT)).quantity(item.quantity()).unit(item.unit().trim()).sensitive(item.sensitive()).handlingInstruction(item.handlingInstruction()).itemNote(item.itemNote()).build());}
        auditService.record(account,"DELIVERY_REQUEST_CREATED","DeliveryRequest",parent.getServiceRequestId(),null,Map.of("itemCount",r.items().size(),"expectedSenderAccountId",expectedSender.getAccountId(),"expectedReceiverAccountId",expectedReceiver.getAccountId()),md);return response(delivery);
    }
    @Override public DeliveryResponse get(UUID id,AccountPrincipal actor){DeliveryRequest d=delivery(id);staffScope.requireServiceRequestAccess(d.getServiceRequest(),actor);return response(d);}
    @Override public Page<DeliveryResponse> list(ServiceRequestStatus status,UUID senderId,UUID receiverId,UUID pickupRoomId,UUID deliveryRoomId,Instant deadlineFrom,Instant deadlineTo,Instant from,Instant to,AccountPrincipal actor,Pageable p){validateWindow(deadlineFrom,deadlineTo,"deadlineFrom","deadlineTo");validateWindow(from,to,"from","to");staffScope.requireCurrentStaffOrAdmin(actor);if(actor.role()==Role.ADMIN)return deliveryRepository.search(status,senderId,receiverId,pickupRoomId,deliveryRoomId,deadlineFrom,deadlineTo,from,to,p).map(this::response);List<DeliveryRequest> scoped=deliveryRepository.search(status,senderId,receiverId,pickupRoomId,deliveryRoomId,deadlineFrom,deadlineTo,from,to,Pageable.unpaged(p.getSort())).getContent().stream().filter(d->staffScope.canAccessServiceRequest(d.getServiceRequest(),actor)).toList();return page(scoped,p).map(this::response);}
    @Override @Transactional public DeliveryResponse confirmPickup(UUID id,Confirm r,AccountPrincipal actor,RequestMetadata md){DeliveryRequest d=deliveryRepository.lockById(id).orElseThrow(()->new ResourceNotFoundException("DeliveryRequest not found: "+id));checkOwnerOrAdmin(d.getServiceRequest(),actor);requireExpected(d.getExpectedSenderAccount(),actor,"pickup");requireLegacyConfirmation(id);if(d.getPickedUpAt()!=null)return response(d);if(d.getServiceRequest().getStatus()!=ServiceRequestStatus.IN_PROGRESS)throw new BusinessRuleException("Pickup requires IN_PROGRESS request");AuthVerification v=verificationService.requireUsable(r.verificationId(),id,AuthVerificationPurpose.DELIVERY_SENDER,actor);JobStep payload=payloadStep(v,r,"LOAD");List<ConfirmedItem> confirmed=confirmedItems(d,r);verifyItems(d,confirmed);Instant now=Instant.now(clock);Account account=account(actor.accountId());d.setSenderAccount(account);d.setPickedUpAt(now);if(payload!=null){d.setPickupCompartmentConfirmedAt(now);consumeAndComplete(v,payload,confirmed,account,actor);}auditService.record(account,"DELIVERY_PICKUP_CONFIRMED","DeliveryRequest",id,null,Map.of("verificationId",r.verificationId()),md);return response(d);}
    @Override @Transactional public DeliveryResponse confirmDelivery(UUID id,Confirm r,AccountPrincipal actor,RequestMetadata md){DeliveryRequest d=deliveryRepository.lockById(id).orElseThrow(()->new ResourceNotFoundException("DeliveryRequest not found: "+id));checkOwnerOrAdmin(d.getServiceRequest(),actor);requireExpected(d.getExpectedReceiverAccount(),actor,"delivery");requireLegacyConfirmation(id);if(d.getDeliveredAt()!=null)return response(d);if(d.getPickedUpAt()==null)throw new BusinessRuleException("Pickup must be confirmed before delivery");AuthVerification v=verificationService.requireUsable(r.verificationId(),id,AuthVerificationPurpose.DELIVERY_RECEIVER,actor);JobStep payload=payloadStep(v,r,"UNLOAD");List<ConfirmedItem> confirmed=confirmedItems(d,r);verifyItems(d,confirmed);Instant now=Instant.now(clock);Account account=account(actor.accountId());d.setReceiverAccount(account);d.setDeliveredAt(now);if(payload!=null){d.setDeliveryCompartmentConfirmedAt(now);consumeAndComplete(v,payload,confirmed,account,actor);}auditService.record(account,"DELIVERY_HANDOFF_CONFIRMED","DeliveryRequest",id,null,Map.of("verificationId",r.verificationId()),md);return response(d);}
    private DeliveryResponse response(DeliveryRequest d) {
        List<ItemResponse> items = itemRepository.findByDeliveryRequestServiceRequestIdOrderByItemCodeAsc(d.getServiceRequestId())
                .stream().map(i -> new ItemResponse(i.getDeliveryItemId(), i.getItemCode(), i.getItemName(), i.getItemCategory(),
                        i.getQuantity(), i.getUnit(), i.isSensitive(), i.getHandlingInstruction(), i.getItemNote())).toList();
        // The request still failed at its intended destination. Report custody separately.
        String handoverStatus = d.getSosHandoverJobId() != null && d.getSosRecoveredAt() != null && d.getSosRecoveredBy() != null
                ? "RECOVERED_AT_SOS" : null;
        return new DeliveryResponse(mapper.toResponse(d.getServiceRequest()), id(d.getMap()), id(d.getPickupRoom()),
                id(d.getDeliveryRoom()), id(d.getPickupEndpoint()), id(d.getDeliveryEndpoint()), gid(d.getDeliveryGroup()),
                id(d.getResolvedDeliveryEndpoint()), aid(d.getExpectedSenderAccount()), aid(d.getExpectedReceiverAccount()),
                aid(d.getSenderAccount()), aid(d.getReceiverAccount()), d.getTargetMode(), d.getRecipientName(), d.getRecipientContact(),
                d.isRequiresConfirmation(), d.getTemperatureRequirement(), d.getDeliveryDeadline(), d.getPickedUpAt(), d.getDeliveredAt(),
                d.getPickupCompartmentConfirmedAt(), d.getDeliveryCompartmentConfirmedAt(), d.getPickupPayloadConfirmedAt(),
                d.getDeliveryPayloadConfirmedAt(), d.getDeliveryNote(), d.getRowVersion(), items, d.getAuthenticationMethod(), handoverStatus);
    }
    private void requireLegacyConfirmation(UUID requestId){if(jobRepository.findByServiceRequestServiceRequestId(requestId).stream().anyMatch(j->j.isBeOrchestrated()||j.getSchemaVersion()==3))throw new LegacyExecutionRetiredException("Schema 3 delivery requires JobStep responses: PAYLOAD_CONFIRMED, DOOR_CLOSED and LOCK_CHECKED separately");}
    private JobStep payloadStep(AuthVerification v,Confirm r,String action){if(r.jobStepId()==null)return null;JobStep s=jobStepRepository.lockById(r.jobStepId()).orElseThrow(()->new ResourceNotFoundException("HANDLE_PAYLOAD JobStep not found"));if(!s.getJobTask().getJob().getJobId().equals(v.getJob().getJobId())||s.getStep().getStepType()!=StepType.HANDLE_PAYLOAD||s.getStatus()!=JobStepStatus.RUNNING)throw new BusinessRuleException("Confirmation requires the RUNNING HANDLE_PAYLOAD Step in the verified Job");if(!action.equals(s.getResolvedInputsJson().path("action").asText()))throw new BusinessRuleException("HANDLE_PAYLOAD stage does not match delivery confirmation");if(!r.compartmentClosed()||!r.compartmentLocked())throw new BusinessRuleException("Staff must confirm the compartment is physically closed and locked");return s;}
    private List<ConfirmedItem> confirmedItems(DeliveryRequest d,Confirm r){if(r.items()!=null)return r.items();return itemRepository.findByDeliveryRequestServiceRequestIdOrderByItemCodeAsc(d.getServiceRequestId()).stream().map(i->new ConfirmedItem(i.getItemCode(),i.getQuantity())).toList();}
    private void verifyItems(DeliveryRequest d,List<ConfirmedItem> confirmed){Map<String,Integer> expected=new TreeMap<>();itemRepository.findByDeliveryRequestServiceRequestIdOrderByItemCodeAsc(d.getServiceRequestId()).forEach(i->expected.put(i.getItemCode(),i.getQuantity()));Map<String,Integer> actual=new TreeMap<>();for(ConfirmedItem i:confirmed){String code=i.itemCode().trim().toUpperCase(Locale.ROOT);if(actual.put(code,i.quantity())!=null)throw new BusinessRuleException("Duplicate confirmed item: "+code);}if(!actual.equals(expected))throw new BusinessRuleException("Confirmed item codes and quantities do not match the DeliveryRequest");}
    private void consumeAndComplete(AuthVerification v,JobStep step,List<ConfirmedItem> items,Account account,AccountPrincipal actor){if(v.getUsedByJobStep()!=null&&!v.getUsedByJobStep().getJobStepId().equals(step.getJobStepId()))throw new ConflictException("Auth verification has already been consumed by another Step");v.setUsedByJobStep(step);var array=objectMapper.createArrayNode();items.forEach(i->array.add(objectMapper.createObjectNode().put("item_code",i.itemCode().trim().toUpperCase(Locale.ROOT)).put("quantity",i.quantity())));var result=objectMapper.createObjectNode().put("confirmed",true).put("verification_mode","STAFF_CONFIRMED").put("actor_user_id",account.getAccountId().toString());result.set("items",array);result.putNull("weight_kg");result.putNull("temperature_c");completionService.complete(step,result,account,actor.role()==Role.ADMIN?JobEventProducerType.ADMIN:JobEventProducerType.STAFF,"DELIVERY_PAYLOAD_CONFIRMED",null);}
    private void validateTarget(FacilityMap map,TargetMode mode,Endpoint endpoint,EndpointGroup group){if(mode==TargetMode.ENDPOINT&&(endpoint==null||group!=null)||mode==TargetMode.ENDPOINT_GROUP&&(group==null||endpoint!=null))throw new BusinessRuleException("Target mode requires exactly one matching delivery target");if(endpoint!=null){validateMap(map,endpoint,"Delivery endpoint");if(!endpoint.isActive())throw new BusinessRuleException("Delivery endpoint is inactive");}if(group!=null&&(!group.getMap().getMapId().equals(map.getMapId())||!group.isActive()))throw new BusinessRuleException("Delivery group must be active and belong to request map");}
    private void validateMap(FacilityMap map,Endpoint endpoint,String name){if(!endpoint.getMap().getMapId().equals(map.getMapId()))throw new BusinessRuleException(name+" must belong to request map");if(!endpoint.isActive())throw new BusinessRuleException(name+" is inactive");}
    private void validateRoomMap(FacilityMap map,Room room){if(room!=null&&!room.isOperationalOn(map))throw new BusinessRuleException("Room must have an active endpoint on the active delivery map");}
    private void checkOwner(ServiceRequest request,AccountPrincipal actor){if(actor.role()!=Role.ADMIN&&!Objects.equals(request.getRequestedByAccount().getAccountId(),actor.accountId()))throw new org.springframework.security.access.AccessDeniedException("Delivery request is outside your scope");}
    private void checkOwnerOrAdmin(ServiceRequest request,AccountPrincipal actor){staffScope.requireServiceRequestAccess(request,actor);}
    private void validateWindow(Instant from,Instant to,String fromName,String toName){if(from!=null&&to!=null&&!from.isBefore(to))throw new BusinessRuleException(fromName+" must be before "+toName);}
    private <T> Page<T> page(List<T> values,Pageable p){int start=(int)Math.min(p.getOffset(),values.size());int end=Math.min(start+p.getPageSize(),values.size());return new PageImpl<>(values.subList(start,end),p,values.size());}
    private void validateKey(String key){if(key==null||key.isBlank()||key.length()>150)throw new BusinessRuleException("Idempotency-Key header is required and must be at most 150 characters");}
    private String code(String prefix){return prefix+"-"+UUID.randomUUID().toString().replace("-","").substring(0,20).toUpperCase(Locale.ROOT);}
    private DeliveryRequest delivery(UUID id){return deliveryRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("DeliveryRequest not found: "+id));}
    private FacilityMap map(UUID id){return mapRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Map not found: "+id));}
    private Room room(UUID id){return id==null?null:roomRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Room not found: "+id));}
    private Endpoint endpoint(UUID id){return id==null?null:endpointRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Endpoint not found: "+id));}
    private EndpointGroup group(UUID id){return id==null?null:groupRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("EndpointGroup not found: "+id));}
    private Account account(UUID id){return accountRepository.findById(id).orElseThrow(()->new ResourceNotFoundException("Account not found: "+id));}
    private Account expectedStaff(UUID id,String label){Account value=account(id);if(value.getRole()!=Role.STAFF||value.getStatus()!=AccountStatus.ACTIVE||value.isMustChangePassword())throw new BusinessRuleException(label+" must be an active, unrestricted STAFF account");return value;}
    private void requireExpected(Account expected,AccountPrincipal actor,String stage){if(expected==null||actor.role()!=Role.STAFF||!expected.getAccountId().equals(actor.accountId()))throw new org.springframework.security.access.AccessDeniedException("Delivery "+stage+" belongs to another Staff account");}
    private UUID id(FacilityMap x){return x==null?null:x.getMapId();}private UUID id(Room x){return x==null?null:x.getRoomId();}private UUID id(Endpoint x){return x==null?null:x.getEndpointId();}private UUID gid(EndpointGroup x){return x==null?null:x.getEndpointGroupId();}private UUID aid(Account x){return x==null?null:x.getAccountId();}
}
