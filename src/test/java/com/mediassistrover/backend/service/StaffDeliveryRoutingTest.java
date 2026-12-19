package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.dto.delivery.request.DeliveryRequests;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.mapper.RequestJobMapper;
import com.mediassistrover.backend.mqtt.MqttRolloutService;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.impl.*;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.*;
import org.mockito.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StaffDeliveryRoutingTest {
 @Mock ServiceRequestRepository requests;
 @Mock DeliveryRequestRepository deliveries;
 @Mock DeliveryItemRepository items;
 @Mock FacilityMapRepository maps;
 @Mock RoomRepository rooms;
 @Mock EndpointRepository endpoints;
 @Mock EndpointGroupRepository groups;
 @Mock AccountRepository accounts;
 @Mock RequestJobMapper mapper;
 @Mock AuditService audit;
 @Mock StaffOperationalScopePolicy scope;
 @Mock StaffDutyService duty;
 @Mock FaceAuthService faceAuth;
 @Mock DeliveryAuthenticationPolicy deliveryAuthenticationPolicy;
 @Mock WorkflowRepository workflows;
 @Mock StepRepository workflowSteps;
 @Mock ObjectProvider<FaceAuthService> face;
 @Spy ObjectMapper json=new ObjectMapper();
 @Spy Clock clock=Clock.fixed(Instant.parse("2026-11-10T01:00:00Z"),ZoneOffset.UTC);
 @InjectMocks DeliveryServiceImpl service;
 @InjectMocks JobExecutionServiceImpl execution;
 AutoCloseable mocks;
 Account sender,receiver;Shift shift;FacilityMap map;Endpoint pickup,target;Room room;AccountPrincipal actor;
 @BeforeEach void setup(){mocks=MockitoAnnotations.openMocks(this);
 sender=Account.builder().accountId(UUID.randomUUID()).role(Role.STAFF).status(AccountStatus.ACTIVE).build();
 receiver=Account.builder().accountId(UUID.randomUUID()).fullName("Receiver").role(Role.STAFF).status(AccountStatus.ACTIVE).build();actor=AccountPrincipal.fromAccount(sender);
 var floor=Floor.builder().floorId(UUID.randomUUID()).active(true).build();map=FacilityMap.builder().mapId(UUID.randomUUID()).floor(floor).status(MapStatus.ACTIVE).build();room=Room.builder().roomId(UUID.randomUUID()).roomCode("102").floor(floor).active(true).build();
 pickup=Endpoint.builder().endpointId(UUID.randomUUID()).map(map).active(true).accessible(true).build();target=Endpoint.builder().endpointId(UUID.randomUUID()).map(map).room(room).active(true).accessible(true).build();
 room.getEndpoints().add(target);
 shift=Shift.builder().shiftId(UUID.randomUUID()).room(room).staffProfile(StaffProfile.builder().account(receiver).build()).build();
 when(duty.require(shift.getShiftId(),receiver.getAccountId())).thenReturn(shift);when(duty.target(shift,map.getMapId())).thenReturn(target);
 when(maps.findById(map.getMapId())).thenReturn(Optional.of(map));when(rooms.findById(room.getRoomId())).thenReturn(Optional.of(room));
 when(endpoints.findById(pickup.getEndpointId())).thenReturn(Optional.of(pickup));when(endpoints.findById(target.getEndpointId())).thenReturn(Optional.of(target));
 when(accounts.findById(sender.getAccountId())).thenReturn(Optional.of(sender));when(accounts.findById(receiver.getAccountId())).thenReturn(Optional.of(receiver));
 when(requests.saveAndFlush(any())).thenAnswer(i->{ServiceRequest r=i.getArgument(0);r.setServiceRequestId(UUID.randomUUID());return r;});
 when(deliveries.save(any())).thenAnswer(i->{DeliveryRequest d=i.getArgument(0);d.setServiceRequestId(d.getServiceRequest().getServiceRequestId());return d;});
 when(items.findByDeliveryRequestServiceRequestIdOrderByItemCodeAsc(any())).thenReturn(List.of());
 }
 @AfterEach void close() throws Exception{mocks.close();}
 DeliveryRequests.Create input(){return new DeliveryRequests.Create(map.getMapId(),null,UUID.randomUUID(),pickup.getEndpointId(),UUID.randomUUID(),null,sender.getAccountId(),receiver.getAccountId(),TargetMode.ENDPOINT,"Forged name",null,true,null,null,null,List.of(new DeliveryRequests.Item("X","Parcel","GENERAL",1,"item",false,null,null)),50,null,json.createObjectNode().put("receiver_shift_id",UUID.randomUUID().toString()),shift.getShiftId());}
 @Test void serverOverridesForgedDestinationWithCheckedInRoom(){service.create(input(),"test-key",actor,null);var captured=ArgumentCaptor.forClass(DeliveryRequest.class);verify(deliveries).save(captured.capture());
 var d=captured.getValue();assertSame(room,d.getDeliveryRoom());assertSame(target,d.getDeliveryEndpoint());assertSame(shift,d.getReceiverShift());assertEquals("Receiver",d.getRecipientName());assertEquals(shift.getShiftId().toString(),d.getServiceRequest().getRequestDataJson().path("receiver_shift_id").asText());}
 @Test void checkedOutReceiverCannotCreateRequest(){when(duty.require(any(),any())).thenThrow(new BusinessRuleException("Receiver checked out"));assertThrows(BusinessRuleException.class,()->service.create(input(),"key",actor,null));verify(requests,never()).saveAndFlush(any());}
 @Test void submittingDraftRevalidatesAttendanceBeforeCreatingJob(){var request=ServiceRequest.builder().serviceRequestId(UUID.randomUUID()).requestType(ServiceRequestType.DELIVERY).build();
 var d=DeliveryRequest.builder().serviceRequest(request).receiverShift(shift).expectedReceiverAccount(receiver).map(map).deliveryRoom(room).deliveryEndpoint(target).build();when(deliveries.findById(request.getServiceRequestId())).thenReturn(Optional.of(d));when(duty.require(any(),any())).thenThrow(new BusinessRuleException("Shift ended"));
 assertThrows(BusinessRuleException.class,()->execution.createForRequest(request));}
 @Test void submittingDraftRejectsChangedEndpoint(){var request=ServiceRequest.builder().serviceRequestId(UUID.randomUUID()).requestType(ServiceRequestType.DELIVERY).build();
 var d=DeliveryRequest.builder().serviceRequest(request).receiverShift(shift).expectedReceiverAccount(receiver).map(map).deliveryRoom(room).deliveryEndpoint(Endpoint.builder().endpointId(UUID.randomUUID()).build()).build();when(deliveries.findById(request.getServiceRequestId())).thenReturn(Optional.of(d));
 assertThrows(BusinessRuleException.class,()->execution.createForRequest(request));}
 DeliveryRequests.Create importantInput(DeliveryAuthenticationMethod method){var r=input();return new DeliveryRequests.Create(r.mapId(),r.pickupRoomId(),r.deliveryRoomId(),r.pickupEndpointId(),r.deliveryEndpointId(),r.deliveryGroupId(),r.expectedSenderAccountId(),r.expectedReceiverAccountId(),r.targetMode(),r.recipientName(),r.recipientContact(),r.requiresConfirmation(),r.temperatureRequirement(),r.deliveryDeadline(),"Giay to quan trong",List.of(new DeliveryRequests.Item("X","Parcel","GENERAL",1,"item",true,null,null)),r.priority(),r.note(),r.data(),r.receiverShiftId(),method);}
 @Test void importantGoodsDefaultToFaceAndPersistPolicy(){var r=importantInput(null);assertEquals(DeliveryAuthenticationMethod.FACE_VERIFICATION,r.authenticationMethod());service.create(r,"important",actor,null);
  var saved=ArgumentCaptor.forClass(DeliveryRequest.class);verify(deliveries).save(saved.capture());assertEquals(DeliveryAuthenticationMethod.FACE_VERIFICATION,saved.getValue().getAuthenticationMethod());verify(faceAuth).requireDelivery(DeliveryAuthenticationMethod.FACE_VERIFICATION,sender.getAccountId(),receiver.getAccountId());}
 @Test void directApiCannotDowngradeImportantGoodsToQr(){assertThrows(BusinessRuleException.class,()->service.create(importantInput(DeliveryAuthenticationMethod.QR_CODE),"downgrade",actor,null));verify(requests,never()).saveAndFlush(any());verifyNoInteractions(faceAuth);}
 @Test void unavailableFaceDoesNotCreateAnImportantQrFallback(){doThrow(new BusinessRuleException("FACE_DISABLED")).when(faceAuth).requireDelivery(DeliveryAuthenticationMethod.FACE_VERIFICATION,sender.getAccountId(),receiver.getAccountId());assertThrows(BusinessRuleException.class,()->service.create(importantInput(null),"unavailable",actor,null));verify(requests,never()).saveAndFlush(any());}
 @Test void persistedSensitiveItemCannotUseAnOldQrPolicy(){var d=DeliveryRequest.builder().serviceRequestId(UUID.randomUUID()).authenticationMethod(DeliveryAuthenticationMethod.QR_CODE).build();when(items.findByDeliveryRequestServiceRequestIdOrderByItemCodeAsc(d.getServiceRequestId())).thenReturn(List.of(DeliveryItem.builder().sensitive(true).build()));var policy=new DeliveryAuthenticationPolicy(items);assertThrows(BusinessRuleException.class,()->policy.require(d));d.setAuthenticationMethod(DeliveryAuthenticationMethod.FACE_VERIFICATION);assertEquals(DeliveryAuthenticationMethod.FACE_VERIFICATION,policy.require(d));assertEquals(DeliveryAuthenticationMethod.QR_CODE,policy.methodFor(d,AuthVerificationPurpose.DELIVERY_SENDER));assertEquals(DeliveryAuthenticationMethod.FACE_VERIFICATION,policy.methodFor(d,AuthVerificationPurpose.DELIVERY_RECEIVER));}
 @Test void senderAndReceiverKeepTheirProofMethodsAndOnlySosUsesStaffConfirmation(){
  for (var method:DeliveryAuthenticationMethod.values()) {
   var graph=new StaffQrDeliveryWorkflowFactory(json).build(method).graph();
   var auth=graph.steps().stream().filter(s->s.stepType()==StepType.AUTHENTICATE).toList();
   assertEquals(3,auth.size());
   assertEquals("QR_CODE",auth.get(0).paramsJson().path("method").asText());
   assertEquals("DELIVERY_SENDER",auth.get(0).paramsJson().path("purpose").asText());
   assertEquals(method.name(),auth.get(1).paramsJson().path("method").asText());
   assertEquals("DELIVERY_RECEIVER",auth.get(1).paramsJson().path("purpose").asText());
   assertEquals("AUTH_SOS",auth.get(2).stepCode());
   assertEquals("STAFF_CONFIRMATION",auth.get(2).paramsJson().path("method").asText());
   assertEquals("DELIVERY_SOS",auth.get(2).paramsJson().path("purpose").asText());
   var speech=graph.steps().stream().filter(s->"SPEAK_ARRIVAL_SOS".equals(s.stepCode())).findFirst().orElseThrow();
   assertEquals(DeliverySosHandoverService.ARRIVAL_TEXT,speech.paramsJson().at("/data/text").asText());
   assertFalse(speech.paramsJson().at("/data/text").asText().contains("QR"));
   var unlock=graph.steps().stream().filter(s->"UNLOCK_SOS".equals(s.stepCode())).findFirst().orElseThrow();
   var grant=unlock.inputMappingJson().path("authorization");
   assertEquals("STAFF_VERIFIED",grant.path("mode").asText());
   assertEquals("DELIVERY_SOS",grant.path("purpose").asText());
   for (String field:List.of("verification_id","actor_account_id","valid_until"))
    assertEquals("/outputs/AUTH_SOS/"+field,grant.path(field).path("$ref").asText());
  }
 }

 @Test void resolvedStaffConfirmationIsScopedToSosEvenWhenPublishedDefinitionStillSaysQr(){
  var validator=new com.mediassistrover.backend.validation.StepInputContractValidator(
      new com.mediassistrover.backend.validation.WorkflowJsonValidator());
  var params=json.createObjectNode().put("purpose","DELIVERY_SOS").put("method","QR_CODE")
      .put("service_request_id",UUID.randomUUID().toString());
  var step=Step.builder().stepCode("AUTH_SOS").stepType(StepType.AUTHENTICATE).timeoutSec(300)
      .workflow(Workflow.builder().schemaVersion(3).build()).paramsJson(params).inputMappingJson(json.createObjectNode()).build();
  var resolved=params.deepCopy().put("method","STAFF_CONFIRMATION");
  assertDoesNotThrow(()->validator.validateResolved(step,resolved));
  assertEquals("QR_CODE",step.getParamsJson().path("method").asText());
  step.setStepCode("AUTH_RECEIVER");
  assertThrows(BusinessRuleException.class,()->validator.validateResolved(step,resolved));
  step.setStepCode("AUTH_SOS");
  for (String purpose:List.of("DELIVERY_RECEIVER","DELIVERY_SENDER")) {
   var other=resolved.deepCopy().put("purpose",purpose);
   step.setParamsJson(other);
   assertThrows(BusinessRuleException.class,()->validator.validateTemplate(step));
   assertThrows(BusinessRuleException.class,()->validator.validateResolved(step,other));
  }
 }

 private Workflow publishedDelivery(DeliveryAuthenticationMethod method, boolean legacy, Instant publishedAt) {
  var definition=new StaffQrDeliveryWorkflowFactory(json).build(method);
  var workflow=Workflow.builder().workflowId(UUID.randomUUID()).serviceType("DELIVERY").schemaVersion(3)
      .status(WorkflowStatus.PUBLISHED).acceptsNewJobs(true).publishedAt(publishedAt)
      .inputUiJson(definition.workflow().inputUiJson()).inputSchemaJson(definition.workflow().inputSchemaJson()).build();
  var steps=definition.graph().steps().stream().map(s->Step.builder().workflow(workflow).enabled(true)
      .stepCode(s.stepCode()).stepType(s.stepType()).inputMappingJson(s.inputMappingJson())
      .paramsJson(legacy && "AUTH_SOS".equals(s.stepCode())
          ? json.createObjectNode().put("method","QR_CODE").put("purpose","DELIVERY_SOS") : s.paramsJson()).build()).toList();
  when(workflowSteps.findByWorkflowWorkflowIdOrderBySequenceNoAsc(workflow.getWorkflowId())).thenReturn(steps);
  return workflow;
 }

 @Test void selectsPublishedStaffConfirmationBeforeLegacyQrWithoutDowngradingReceiver(){
  when(face.getObject()).thenReturn(faceAuth);
  var policy=new MqttRolloutService.State(MqttRolloutService.Mode.MQTT_ONLY,false,1L,clock.instant(),null);
  for (var method:DeliveryAuthenticationMethod.values()) {
   var request=ServiceRequest.builder().serviceRequestId(UUID.randomUUID()).requestType(ServiceRequestType.DELIVERY).build();
   var cargo=DeliveryRequest.builder().serviceRequest(request).expectedReceiverAccount(receiver).expectedSenderAccount(sender)
       .authenticationMethod(method).targetMode(TargetMode.ENDPOINT_GROUP).build();
   when(deliveries.findById(request.getServiceRequestId())).thenReturn(Optional.of(cargo));
   var legacy=publishedDelivery(method,true,clock.instant());
   var current=publishedDelivery(method,false,clock.instant().minusSeconds(10));
   var missingSosFlag=publishedDelivery(method,false,clock.instant());
   missingSosFlag.setInputUiJson(json.createObjectNode());
   var wrong=publishedDelivery(method==DeliveryAuthenticationMethod.QR_CODE
       ? DeliveryAuthenticationMethod.FACE_VERIFICATION : DeliveryAuthenticationMethod.QR_CODE,false,clock.instant());
   when(workflows.findByStatusAndAcceptsNewJobsTrueOrderByWorkflowCodeAscVersionNoDesc(WorkflowStatus.PUBLISHED))
       .thenReturn(List.of(legacy,wrong,missingSosFlag)).thenReturn(List.of(legacy,current,wrong,missingSosFlag));
   assertSame(legacy,ReflectionTestUtils.invokeMethod(execution,"deliveryWorkflow",request,policy));
   assertSame(current,ReflectionTestUtils.invokeMethod(execution,"deliveryWorkflow",request,policy));
  }
 }

 @Test void bothDeliveryModesReturnOnTimeoutOrExplicitReceiverDeclineAndRequireLockedHandover(){
  for(var method:DeliveryAuthenticationMethod.values()){
   var definition=new StaffQrDeliveryWorkflowFactory(json).build(method);
   var graph=definition.graph();
   var workflow=Workflow.builder().schemaVersion(3).inputSchemaJson(definition.workflow().inputSchemaJson())
       .defaultInputsJson(definition.workflow().defaultInputsJson()).outputMappingJson(json.createObjectNode()).build();
   var jsonValidator=new com.mediassistrover.backend.validation.WorkflowJsonValidator();
   var inputValidator=new com.mediassistrover.backend.validation.StepInputContractValidator(jsonValidator);
   var stepValidator=new com.mediassistrover.backend.validation.WorkflowStepContractValidator(inputValidator,
       mock(com.mediassistrover.backend.validation.StepInputScopeValidator.class));
   assertDoesNotThrow(()->stepValidator.validate(workflow,graph.steps().stream().map(s->Step.builder()
       .workflow(workflow).stepType(s.stepType()).stepCode(s.stepCode()).timeoutSec(s.timeoutSec())
       .maxAttempts(s.maxAttempts()).retryDelaySec(s.retryDelaySec()).retryCodesJson(s.retryCodesJson())
       .paramsJson(s.paramsJson()).inputMappingJson(s.inputMappingJson()).build()).toList()));
   var handover=graph.transitions().stream().filter(t->"PREPARE_SOS".equals(t.toStepCode())).toList();
   assertEquals(2,handover.size());
   assertTrue(handover.stream().allMatch(t -> "AUTH_RECEIVER".equals(t.fromStepCode())));
   assertTrue(handover.stream().anyMatch(t -> t.outcome()==TransitionOutcome.FAILURE && !t.defaultTransition()
       && "/error/errorCode".equals(t.conditionJson().path("path").asText())
       && DeliveryReceiverDecision.DECLINED.equals(t.conditionJson().path("value").asText())));
   assertEquals("AUTH_RECEIVER",handover.getFirst().fromStepCode());
   assertEquals(TransitionOutcome.TIMEOUT,handover.getFirst().outcome());
   assertEquals(30,graph.steps().stream().filter(s->"AUTH_RECEIVER".equals(s.stepCode())).findFirst().orElseThrow().timeoutSec());
   assertEquals(120,graph.steps().stream().filter(s->"AUTH_SENDER".equals(s.stepCode())).findFirst().orElseThrow().timeoutSec());
   assertEquals(300,graph.steps().stream().filter(s->"AUTH_SOS".equals(s.stepCode())).findFirst().orElseThrow().timeoutSec());
   for (String code:List.of("MOVE_SOS","ARRIVAL_SOS","AUTH_SOS","UNLOCK_SOS","LOCK_SOS")) {
    var failure=graph.transitions().stream().filter(t->code.equals(t.fromStepCode()) && t.outcome()==TransitionOutcome.FAILURE).findFirst().orElseThrow();
    assertEquals(TerminalStatus.RECOVERY_REQUIRED,failure.terminalStatus());
   }
   var verified=graph.transitions().stream().filter(t->"VERIFY_SOS".equals(t.fromStepCode()) && !t.defaultTransition()).findFirst().orElseThrow();
   assertEquals(TerminalStatus.FAILED,verified.terminalStatus());
  }
 }

 @Test void sosRecoveryReleasesOnlyItsOwnJobAfterVerifiedHandover(){
  var f=new CargoFixture();
  f.delivery.setSosArrivedAt(clock.instant());
  f.delivery.setSosHandoverJobId(f.job.getJobId());
  assertTrue(f.policy.requiresReconciliation(f.job));
  f.delivery.setSosRecoveredAt(clock.instant());
  f.delivery.setSosRecoveredBy(sender);
  assertFalse(f.policy.requiresReconciliation(f.job));
  assertNull(f.delivery.getDeliveredAt());
  f.delivery.setSosHandoverJobId(UUID.randomUUID());
  assertTrue(f.policy.requiresReconciliation(f.job));
 }

 @Test void sosArrivalRequiresPhysicalStopBeforePublishingAnAlert(){
  var f=new CargoFixture();
  f.delivery.setMap(map);
  f.delivery.setSosHandoverEndpoint(target);
  f.delivery.setSosHandoverJobId(f.job.getJobId());
  when(deliveries.lockById(f.request.getServiceRequestId())).thenReturn(Optional.of(f.delivery));
  var task=JobTask.builder().job(f.job).build();
  var move=JobStep.builder().jobStepId(UUID.randomUUID()).jobTask(task).stepCodeSnapshot("MOVE_SOS")
      .operationKey("test-move").executionSequenceNo(1L).selectedAt(clock.instant()).status(JobStepStatus.SUCCEEDED)
      .resolvedInputsJson(json.createObjectNode().put("endpoint_id",target.getEndpointId().toString()))
      .resultJson(json.createObjectNode().put("reached",true)).build();
  var arrival=JobStep.builder().jobTask(task).stepCodeSnapshot("ARRIVAL_SOS").executionSequenceNo(2L).build();
  var commands=f.commands;
  var command=RobotCommandOutbox.builder().jobId(f.job.getJobId()).robotId(f.robot.getRobotId()).operationKey(move.getOperationKey())
      .state("COMPLETED").sendAttempts(1).physicalStopConfirmed(false).build();
  when(commands.findByJobStepId(move.getJobStepId())).thenReturn(Optional.of(command));
  var steps=mock(JobStepRepository.class);
  when(steps.findByJobId(f.job.getJobId())).thenReturn(List.of(move));
  var routing=mock(SosResponderRouting.class);
  when(routing.resolve(eq(map),any(),isNull())).thenReturn(new SosResponderRouting.Assignment(
      EmergencyIncident.SosRoutingStatus.ASSIGNED,sender,room.getRoomId(),room.getRoomName(),"READY"));
  var alerts=mock(AlertService.class);
  var handover=new DeliverySosHandoverService(deliveries,mock(JobRepository.class),steps,commands,endpoints,
      mock(EndpointGroupMemberRepository.class),routing,alerts,scope,json,clock);
  assertThrows(BusinessRuleException.class,()->handover.execute(arrival));
  assertNull(f.delivery.getSosArrivedAt());
  verifyNoInteractions(alerts);
  command.setPhysicalStopConfirmed(true);
  assertEquals(target.getEndpointId().toString(),handover.execute(arrival).path("endpoint_id").asText());
  assertEquals(clock.instant(),f.delivery.getSosArrivedAt());
  handover.execute(arrival);
  var recipients=json.createArrayNode().add(sender.getAccountId().toString());
  verify(alerts,times(1)).createSystemAlert(anyString(),eq("DELIVERY_SOS_HANDOVER_ARRIVED"),eq(AlertSeverity.WARNING),
      anyString(),any(),isNull(),eq(f.request),eq(arrival),isNull(),eq(false),eq(AlertAckPolicy.ANY),isNull(),
      eq(recipients));
 }
 @Test void arrivalAudioCannotReplayMoveOrBypassStaffVerification(){
  for(var method:DeliveryAuthenticationMethod.values()){
   var definition=new StaffQrDeliveryWorkflowFactory(json).build(method);var graph=definition.graph();
   assertTrue(definition.workflow().defaultInputsJson().path("pickup_arrival_text").asText().contains("QR"));
   assertEquals(method==DeliveryAuthenticationMethod.QR_CODE,
       definition.workflow().defaultInputsJson().path("delivery_arrival_text").asText().contains("QR"));
   for(String stage:List.of("SENDER","RECEIVER")){
    var moved=graph.transitions().stream().filter(t->t.fromStepCode().equals("MOVE_"+stage)&&t.outcome()==TransitionOutcome.SUCCESS).findFirst().orElseThrow();
    assertEquals("ARRIVAL_"+stage,moved.toStepCode());
    var arrival=graph.steps().stream().filter(s->s.stepCode().equals("ARRIVAL_"+stage)).findFirst().orElseThrow();
    assertEquals("SPEAK",arrival.paramsJson().path("action").asText());
    assertEquals("/inputs/"+(stage.equals("SENDER")?"pickup_arrival_text":"delivery_arrival_text"),arrival.inputMappingJson().at("/data/text/$ref").asText());
    var routes=graph.transitions().stream().filter(t->t.fromStepCode().equals("ARRIVAL_"+stage)).toList();
    assertEquals(3,routes.size());assertTrue(routes.stream().allMatch(t->("AUTH_"+stage).equals(t.toStepCode())&&t.terminalStatus()==null));
   }
   assertEquals("ANNOUNCE_RECEIVER",graph.transitions().stream().filter(t->t.fromStepCode().equals("VERIFY_RECEIVER")&&!t.defaultTransition()).findFirst().orElseThrow().toStepCode());
   assertTrue(graph.transitions().stream().filter(t->t.fromStepCode().equals("ANNOUNCE_RECEIVER")).allMatch(t->t.toStepCode()==null&&t.terminalStatus()==TerminalStatus.SUCCEEDED));
  }
 }

 private class ReceiverVisit {
  final CargoFixture f = new CargoFixture();
  final JobRepository jobs = mock(JobRepository.class);
  final JobStepRepository steps = mock(JobStepRepository.class);
  final JobEventRepository events = mock(JobEventRepository.class);
  final OrchestrationWorkService work = mock(OrchestrationWorkService.class);
  final DeliveryReceiverDecision decisions = new DeliveryReceiverDecision(jobs,steps,deliveries,scope,events,work,json,clock);
  final AccountPrincipal recipient = AccountPrincipal.fromAccount(receiver);
  final JobTask task = JobTask.builder().job(f.job).build();
  final JobStep auth = JobStep.builder().jobStepId(UUID.randomUUID()).jobTask(task).stepCodeSnapshot("AUTH_RECEIVER")
      .step(Step.builder().stepType(StepType.AUTHENTICATE).stepId(UUID.randomUUID())
          .paramsJson(json.createObjectNode().put("purpose","DELIVERY_RECEIVER")).build())
      .selectedAt(clock.instant()).executionSequenceNo(2L).status(JobStepStatus.RUNNING)
      .startedAt(clock.instant().minusSeconds(29)).timeoutSecSnapshot(30).build();

  ReceiverVisit() {
   f.job.setWorkflow(Workflow.builder().maxDurationSec(3600).inputUiJson(json.createObjectNode()
       .put("deliverySosHandover",true).put("receiverMayDecline",true)).build());
   f.job.setStartedAt(clock.instant().minusSeconds(80));
   f.job.setSelectedJobStep(auth);
   f.job.setMap(map);
   f.delivery.setMap(map);
   f.delivery.setExpectedReceiverAccount(receiver);
   f.delivery.setPickedUpAt(clock.instant().minusSeconds(50));
   f.delivery.setPickupCompartmentConfirmedAt(clock.instant().minusSeconds(49));
   when(scope.requireCurrentStaffOrAdmin(recipient)).thenReturn(receiver);
   when(scope.requireCurrentStaffOrAdmin(actor)).thenReturn(sender);
   when(jobs.lockById(f.job.getJobId())).thenReturn(Optional.of(f.job));
   when(steps.lockById(auth.getJobStepId())).thenReturn(Optional.of(auth));
   when(deliveries.lockById(f.request.getServiceRequestId())).thenReturn(Optional.of(f.delivery));
  }

  void decline() { decisions.decline(f.job.getJobId(),auth.getJobStepId(),"  Sai khoa  ",recipient); }

  StepTransition next(DeliveryAuthenticationMethod method) {
   var graph = new StaffQrDeliveryWorkflowFactory(json).build(method).graph();
   var routes = mock(StepTransitionRepository.class);
   for (var outcome : TransitionOutcome.values()) {
    var entries = graph.transitions().stream().filter(t -> "AUTH_RECEIVER".equals(t.fromStepCode()) && t.outcome()==outcome)
        .map(t -> StepTransition.builder().defaultTransition(t.defaultTransition()).conditionJson(t.conditionJson())
            .toStep(t.toStepCode()==null ? null : Step.builder().stepCode(t.toStepCode()).build())
            .terminalStatus(t.terminalStatus()).build()).toList();
    when(routes.findByFromStepStepIdAndOutcomeOrderByPriorityAsc(auth.getStep().getStepId(),outcome)).thenReturn(entries);
   }
   return new WorkflowRuntimeTransitionServiceImpl(routes).resolve(auth);
  }
 }

 @Test void onlyTheReceiverCanDeclineAndTheSameVisitCanBeReplayedOnceWithoutNewEvents() {
  var v = new ReceiverVisit();
  assertThrows(org.springframework.security.access.AccessDeniedException.class,
      () -> v.decisions.decline(v.f.job.getJobId(),v.auth.getJobStepId(),"Sai khoa",actor));
  v.decline();
  v.decline();
  assertEquals(JobStepStatus.FAILED,v.auth.getStatus());
  assertEquals("Sai khoa",v.auth.getErrorDetailsJson().path("reason").asText());
  assertEquals(receiver.getAccountId().toString(),v.auth.getErrorDetailsJson().path("actorId").asText());
  assertEquals(clock.instant(),v.auth.getEndedAt());
  verify(v.events).save(any());
  verify(v.work).request(v.f.job);
  assertThrows(com.mediassistrover.backend.exception.ConflictException.class,
      () -> v.decisions.decline(v.f.job.getJobId(),v.auth.getJobStepId(),"Khác",v.recipient));
 }

 @Test void declineCannotOverrideSuccessfulVerificationOrExpiredVisitOrCancellation() {
  var v = new ReceiverVisit();
  v.auth.setStatus(JobStepStatus.SUCCEEDED);
  assertThrows(com.mediassistrover.backend.exception.ConflictException.class,v::decline);
  v.auth.setStatus(JobStepStatus.RUNNING);
  v.auth.setStartedAt(clock.instant().minusSeconds(30));
  assertThrows(com.mediassistrover.backend.exception.ConflictException.class,v::decline);
  v.auth.setStartedAt(clock.instant());
  v.f.job.setCancelRequestedAt(clock.instant());
  assertThrows(com.mediassistrover.backend.exception.ConflictException.class,v::decline);
  verifyNoInteractions(v.events,v.work);
 }

 @Test void realTransitionEvaluatorSeparatesDeclineTimeoutSuccessAndTechnicalFailure() {
  for (var method : DeliveryAuthenticationMethod.values()) {
   var v = new ReceiverVisit();
   v.decline();
   assertEquals("PREPARE_SOS",v.next(method).getToStep().getStepCode());
   v.auth.setErrorDetailsJson(json.createObjectNode().put("errorCode","DEVICE_ERROR"));
   assertNull(v.next(method).getToStep());
   v.auth.setStatus(JobStepStatus.TIMED_OUT);
   assertEquals("PREPARE_SOS",v.next(method).getToStep().getStepCode());
   v.auth.setStatus(JobStepStatus.SUCCEEDED);
   assertNull(v.next(method).getToStep(), "An empty authentication result cannot unlock");
   v.auth.setResultJson(json.createObjectNode().put("verified",true));
   assertEquals("UNLOCK_RECEIVER",v.next(method).getToStep().getStepCode());
   var graph = new StaffQrDeliveryWorkflowFactory(json).build(method).graph();
   var speech = graph.transitions().stream().filter(t -> "SPEAK_ARRIVAL_SOS".equals(t.fromStepCode())).toList();
   assertEquals(3,speech.size());
   assertTrue(speech.stream().allMatch(t->"AUTH_SOS".equals(t.toStepCode())));
  }
 }

 @Test void sealedParcelCanReturnAfterDeclineButNeverAfterAnUnlockWasSent() {
  var v = new ReceiverVisit();
  v.decline();
  var f = v.f;
  var seal = JobStep.builder().stepCodeSnapshot("VERIFY_SENDER").status(JobStepStatus.SUCCEEDED)
      .selectedAt(clock.instant()).executionSequenceNo(1L).resultJson(json.createObjectNode().put("locked",true)).build();
  var prepare = JobStep.builder().jobTask(v.task).stepCodeSnapshot("PREPARE_SOS").executionSequenceNo(3L).build();
  when(v.steps.findByJobId(f.job.getJobId())).thenReturn(List.of(seal,v.auth,prepare));
  var routing = mock(SosResponderRouting.class);
  when(routing.resolve(eq(map),any(),isNull())).thenReturn(new SosResponderRouting.Assignment(
      EmergencyIncident.SosRoutingStatus.ASSIGNED,sender,room.getRoomId(),"SOS","READY"));
  when(endpoints.findByRoomRoomIdOrderByEndpointCodeAsc(room.getRoomId())).thenReturn(List.of(target));
  var handover = new DeliverySosHandoverService(deliveries,v.jobs,v.steps,f.commands,endpoints,
      mock(EndpointGroupMemberRepository.class),routing,mock(AlertService.class),scope,json,clock);
  var payload = json.createObjectNode();
  payload.putObject("step").put("stepCode","UNLOCK_RECEIVER");
  var sent = RobotCommandOutbox.builder().payloadJson(payload).sendAttempts(1).build();
  when(f.commands.findByJobIdOrderByCreatedAt(f.job.getJobId())).thenReturn(List.of(sent));
  assertThrows(BusinessRuleException.class, () -> handover.execute(prepare));
  assertNull(f.delivery.getSosHandoverJobId());
  sent.setSendAttempts(0);
  assertEquals(target.getEndpointId().toString(),handover.execute(prepare).path("endpoint_id").asText());
  assertEquals(f.job.getJobId(),f.delivery.getSosHandoverJobId());
  assertNull(f.delivery.getDeliveredAt());
 }

 @Test void senderCanReviewReturnReasonAndSosReceiptWithoutMarkingTheOrderDelivered() {
  var v = new ReceiverVisit();
  var f = v.f;
  v.decline();
  var id = f.job.getJobId();
  when(v.jobs.findById(id)).thenReturn(Optional.of(f.job));
  when(scope.canAccessJob(f.job,actor)).thenReturn(true);
  when(v.steps.findFirstByJobTaskJobJobIdAndStepCodeSnapshotAndSelectedAtIsNotNullOrderByExecutionSequenceNoDesc(
      id,"AUTH_RECEIVER")).thenReturn(Optional.of(v.auth));
  var handover = new DeliverySosHandoverService(deliveries,v.jobs,v.steps,f.commands,endpoints,
      mock(EndpointGroupMemberRepository.class),mock(SosResponderRouting.class),mock(AlertService.class),scope,json,clock);
  f.job.setStatus(JobStatus.FAILED);
  f.delivery.setSosHandoverJobId(id);
  f.delivery.setSosArrivedAt(clock.instant());
  f.delivery.setSosRecoveredAt(clock.instant());
  f.delivery.setSosRecoveredBy(sender);
  var view = handover.view(id,actor);
  assertEquals("RECOVERED_AT_SOS",view.status());
  assertFalse(view.canDecline());
  assertEquals(List.of("PICKED_UP","RECEIVER_DECLINED","SOS_ARRIVED","SOS_RECOVERED"),
      view.history().stream().map(DeliverySosHandoverService.Milestone::kind).toList());
  assertEquals("Sai khoa",view.history().get(1).reason());
  assertNull(f.delivery.getDeliveredAt());
 }

 @Test void staleSessionWrongPolicyOrMissingScannerCannotStartSosDelivery() {
  var registry = mock(com.mediassistrover.backend.mqtt.MqttSessionRegistry.class);
  var dispatch = mock(com.mediassistrover.backend.mqtt.MqttStepDispatchService.class,CALLS_REAL_METHODS);
  var f = new CargoFixture();
  var id = f.robot.getRobotId();
  org.springframework.test.util.ReflectionTestUtils.setField(dispatch,"registry",registry);
  org.springframework.test.util.ReflectionTestUtils.setField(dispatch,"sessions",f.sessions);
  assertFalse(dispatch.supportsDeliverySos(id));
  when(f.sessions.findById(id)).thenReturn(Optional.of(f.session));
  var hello = json.createObjectNode().put("unlockPolicy","DISABLED");
  var caps = hello.putArray("capabilities").add("secure-unlock-v1").add("delivery-sos-handover-v1");
  f.session.setHelloJson(hello);
  when(registry.fresh(f.session)).thenReturn(true);
  assertFalse(dispatch.supportsDeliverySos(id));
  hello.put("unlockPolicy","STAFF_VERIFIED");
  assertFalse(dispatch.supportsDeliverySos(id));
  caps.add("staff-qr-scan-v1");
  assertTrue(dispatch.supportsDeliverySos(id));
  when(registry.fresh(f.session)).thenReturn(false);
  assertFalse(dispatch.supportsDeliverySos(id));
 }

 private final class CargoFixture {
  final RobotCommandOutboxRepository commands=mock(RobotCommandOutboxRepository.class);
  final RobotRepository robots=mock(RobotRepository.class);
  final RobotMqttSessionRepository sessions=mock(RobotMqttSessionRepository.class);
  final com.mediassistrover.backend.mqtt.MqttConnectionState connection=new com.mediassistrover.backend.mqtt.MqttConnectionState();
  final Robot robot=Robot.builder().robotId(UUID.randomUUID()).status(RobotStatus.BUSY).build();
  final ServiceRequest request=ServiceRequest.builder().serviceRequestId(UUID.randomUUID()).requestType(ServiceRequestType.DELIVERY)
          .status(ServiceRequestStatus.IN_PROGRESS).build();
  final Job job=Job.builder().jobId(UUID.randomUUID()).serviceRequest(request).robot(robot).beOrchestrated(true).schemaVersion(3)
          .status(JobStatus.RUNNING).contextJson(json.createObjectNode()).build();
  final DeliveryRequest delivery=DeliveryRequest.builder().serviceRequestId(request.getServiceRequestId()).serviceRequest(request)
          .pickupPayloadConfirmedAt(clock.instant()).build();
  final RobotMqttSession session=new RobotMqttSession();
  final AlertRepository notices=mock(AlertRepository.class);
  final DeliveryReleasePolicy policy=new DeliveryReleasePolicy(deliveries,commands,robots,sessions,connection,audit,json,clock,event->{},notices);
  CargoFixture(){
   when(deliveries.findById(request.getServiceRequestId())).thenReturn(Optional.of(delivery));
   when(robots.findByIdForUpdate(robot.getRobotId())).thenReturn(Optional.of(robot));
   connection.connectedNow();session.setOwnerInstanceId(connection.instanceId());session.setConnectionId(connection.connectionId());
   session.setHandshakeAccepted(true);session.setHandshakeAcked(true);session.setTransportSessionId(UUID.randomUUID());
   session.setHelloReceivedAt(clock.instant().minusSeconds(2));session.setLastHeartbeatAt(clock.instant());
   var hello=json.createObjectNode();hello.putArray("states");session.setHelloJson(hello);
   var heartbeat=json.createObjectNode().put("status","IDLE").putNull("activeJobStepId");
   heartbeat.putObject("telemetry").putObject("odom_speed").put("value",0).put("age_sec",0.1);session.setHeartbeatJson(heartbeat);
   when(sessions.lock(robot.getRobotId())).thenReturn(Optional.of(session));
  }
 }

 @Test void loadedOrOpenedDeliveryRetainsRobotUntilTheReceiverHandoverIsComplete(){
  var f=new CargoFixture();assertTrue(f.policy.requiresReconciliation(f.job));
  f.delivery.setDeliveredAt(clock.instant());assertTrue(f.policy.requiresReconciliation(f.job));
  f.delivery.setDeliveryPayloadConfirmedAt(clock.instant());f.delivery.setDeliveryCompartmentConfirmedAt(clock.instant());
  assertFalse(f.policy.requiresReconciliation(f.job));
  f.delivery.setDeliveredAt(null);f.delivery.setDeliveryPayloadConfirmedAt(null);f.delivery.setDeliveryCompartmentConfirmedAt(null);
  f.delivery.setPickupPayloadConfirmedAt(null);
  var unlock=json.createObjectNode();unlock.putObject("step").put("stepType","CONTROL_HARDWARE").putObject("params").put("action","UNLOCK_COMPARTMENT");
  var command=RobotCommandOutbox.builder().commandType("EXECUTE_STEP").sendAttempts(1).state("COMPLETED")
          .physicalStopConfirmed(true).payloadJson(unlock).build();
  when(f.commands.findByJobIdOrderByCreatedAt(f.job.getJobId())).thenReturn(List.of(command));
  assertTrue(f.policy.requiresReconciliation(f.job),"A stopped UNLOCK does not prove the cart remained empty");
  command.setSendAttempts(0);assertFalse(f.policy.requiresReconciliation(f.job));
 }

 @Test void cargoRecoveryRequiresExplicitConfirmationAndCommittedStopThenKeepsNormalMilestones(){
  var f=new CargoFixture();
  var yes=new com.mediassistrover.backend.dto.job.request.JobRequests.DeliveryRecoveryConfirmation(true,true,true);
  assertThrows(BusinessRuleException.class,()->f.policy.confirmCleared(f.job,null,sender,null));
  assertThrows(BusinessRuleException.class,()->f.policy.confirmCleared(f.job,
          new com.mediassistrover.backend.dto.job.request.JobRequests.DeliveryRecoveryConfirmation(false,true,true),sender,null));
  var command=RobotCommandOutbox.builder().commandType("EXECUTE_STEP").sendAttempts(1).state("STARTED").physicalStopConfirmed(false).build();
  when(f.commands.findByJobIdOrderByCreatedAt(f.job.getJobId())).thenReturn(List.of(command));
  assertThrows(BusinessRuleException.class,()->f.policy.confirmCleared(f.job,yes,sender,null));
  command.setState("COMPLETED");command.setPhysicalStopConfirmed(true);
  var notice=Alert.builder().status(AlertStatus.ACKNOWLEDGED).build();
  when(f.notices.findActiveDeliverySosNotices(f.request.getServiceRequestId(),f.job.getJobId())).thenReturn(List.of(notice));
  f.policy.confirmCleared(f.job,yes,sender,null);f.job.setReconciledByAccount(sender);f.job.setReconciledAt(clock.instant());
  assertEquals(AlertStatus.CLOSED,notice.getStatus());
  assertFalse(f.policy.requiresReconciliation(f.job));assertNull(f.delivery.getDeliveredAt());assertNull(f.delivery.getDeliveryPayloadConfirmedAt());
  assertTrue(f.job.getContextJson().path("delivery_recovery").path("cargo_removed").asBoolean());
  verify(audit).record(eq(sender),eq("DELIVERY_CARGO_RECOVERY_CONFIRMED"),eq("Job"),eq(f.job.getJobId()),isNull(),anyMap(),isNull());
 }

 @Test void staleMovingOrForeignPiCannotClearCargoWithAStaffFlag(){
  var f=new CargoFixture();var yes=new com.mediassistrover.backend.dto.job.request.JobRequests.DeliveryRecoveryConfirmation(true,true,true);
  f.session.setLastHeartbeatAt(clock.instant().minusSeconds(20));
  assertThrows(BusinessRuleException.class,()->f.policy.confirmCleared(f.job,yes,sender,null));
  f.session.setLastHeartbeatAt(clock.instant());
  ((com.fasterxml.jackson.databind.node.ObjectNode)f.session.getHeartbeatJson().at("/telemetry/odom_speed")).put("value",0.1);
  assertThrows(BusinessRuleException.class,()->f.policy.confirmCleared(f.job,yes,sender,null));
  ((com.fasterxml.jackson.databind.node.ObjectNode)f.session.getHeartbeatJson().at("/telemetry/odom_speed")).put("value",0);
  f.session.setConnectionId(UUID.randomUUID());
  assertThrows(BusinessRuleException.class,()->f.policy.confirmCleared(f.job,yes,sender,null));
  assertFalse(f.job.getContextJson().has("delivery_recovery"));
 }

 @Test void settledRecoveryCannotAutomaticallyFailAndReleaseLoadedDelivery(){
  var f=new CargoFixture();f.job.setStatus(JobStatus.RECOVERY_REQUIRED);
  var safety=mock(com.mediassistrover.backend.mqtt.MqttJobSafety.class,CALLS_REAL_METHODS);
  org.springframework.test.util.ReflectionTestUtils.setField(safety,"deliveryRelease",f.policy);
  safety.failSettledRecovery(f.job);
  assertEquals(JobStatus.RECOVERY_REQUIRED,f.job.getStatus());assertEquals(RobotStatus.ERROR,f.robot.getStatus());
  assertNull(f.job.getReconciledAt());assertEquals(ServiceRequestStatus.RECOVERY_REQUIRED,f.request.getStatus());
 }

 @Test void stoppedSosReturnFinishesTripButHoldsCargoUntilItIsRecovered(){
  var f=new CargoFixture();
  var step=JobStep.builder().jobStepId(UUID.randomUUID()).operationKey("return-1").jobTask(JobTask.builder().job(f.job).build())
          .stepTypeSnapshot("MOVE").stepCodeSnapshot("MOVE_SOS").status(JobStepStatus.FAILED).errorCode("NAV_ABORTED").build();
  f.job.setSelectedJobStep(step);
  var cmdId=UUID.randomUUID();
  var result=json.createObjectNode().put("messageId",UUID.randomUUID().toString()).put("correlationId",cmdId.toString())
          .put("robotId",f.robot.getRobotId().toString()).put("jobId",f.job.getJobId().toString())
          .put("jobStepId",step.getJobStepId().toString()).put("operationKey","wrong").put("messageType","STEP_ERROR");
  result.putObject("payload").put("status","FAILED").put("physicalStopConfirmed",true);
  var payload=json.createObjectNode();payload.putObject("step").put("stepType","MOVE");
  var command=RobotCommandOutbox.builder().commandId(cmdId).jobStepId(step.getJobStepId()).operationKey("return-1")
          .robotId(f.robot.getRobotId()).jobId(f.job.getJobId()).state("COMPLETED").physicalStopConfirmed(true)
          .sendAttempts(1).commandType("EXECUTE_STEP").payloadJson(payload).resultEnvelopeJson(result).build();
  when(f.commands.findByJobIdOrderByCreatedAt(f.job.getJobId())).thenReturn(List.of(command));
  assertFalse(f.policy.stoppedReturn(f.job));
  result.put("operationKey","return-1");
  assertTrue(f.policy.stoppedReturn(f.job));
  var orchestrator=mock(WorkflowOrchestratorService.class,CALLS_REAL_METHODS);
  Map.ofEntries(Map.entry("deliveryRelease",f.policy),Map.entry("mapping",mock(com.mediassistrover.backend.mapping.MappingLifecycleService.class)),
          Map.entry("steps",mock(JobStepRepository.class)),Map.entry("tasks",mock(JobTaskRepository.class)),
          Map.entry("events",mock(JobEventRepository.class)),Map.entry("updates",mock(org.springframework.context.ApplicationEventPublisher.class)),
          Map.entry("json",json),Map.entry("clock",clock))
          .forEach((key,value)->org.springframework.test.util.ReflectionTestUtils.setField(orchestrator,key,value));
  org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator,"finish",f.job,TerminalStatus.FAILED);
  assertEquals(JobStatus.FAILED,f.job.getStatus());
  assertTrue(f.job.stopOutstanding());assertNotNull(f.job.getStopConfirmedAt());
  assertEquals(RobotStatus.ERROR,f.robot.getStatus());
  assertEquals(ServiceRequestStatus.RECOVERY_REQUIRED,f.request.getStatus());
  assertEquals("NAV_ABORTED",step.getErrorCode());
 }

 @Test void failedLoadedDeliveryBecomesRecoveryInsteadOfReturningRobotToTheQueue(){
  var f=new CargoFixture();var orchestrator=mock(WorkflowOrchestratorService.class,CALLS_REAL_METHODS);
  Map.ofEntries(Map.entry("deliveryRelease",f.policy),Map.entry("mapping",mock(com.mediassistrover.backend.mapping.MappingLifecycleService.class)),
          Map.entry("steps",mock(JobStepRepository.class)),Map.entry("tasks",mock(JobTaskRepository.class)),
          Map.entry("events",mock(JobEventRepository.class)),Map.entry("updates",mock(org.springframework.context.ApplicationEventPublisher.class)),
          Map.entry("json",json),Map.entry("clock",clock))
          .forEach((key,value)->org.springframework.test.util.ReflectionTestUtils.setField(orchestrator,key,value));
  org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator,"finish",f.job,TerminalStatus.FAILED);
  assertEquals(JobStatus.RECOVERY_REQUIRED,f.job.getStatus());assertEquals(RobotStatus.ERROR,f.robot.getStatus());assertNull(f.job.getEndedAt());
 }

 @Test void workflowCannotManufactureTheStaffCargoRecoveryRecord(){
  var f=new CargoFixture();var step=JobStep.builder().jobTask(JobTask.builder().job(f.job).build()).build();
  var inputs=json.createObjectNode();inputs.putArray("operations").addObject().put("path","/vars/delivery_recovery")
          .put("operation","SET").putObject("value").put("cargo_removed",true);
  assertThrows(BusinessRuleException.class,()->new SetContextStepHandler(json).execute(step,inputs));
  assertTrue(f.policy.requiresReconciliation(f.job));
 }

 @Test void jobRecoveryRejectsNoteAloneAndReleasesCargoOnlyWithFreshStructuredEvidence(){
  var f=new CargoFixture();f.job.setStatus(JobStatus.RECOVERY_REQUIRED);f.robot.setStatus(RobotStatus.ERROR);
  var jobs=mock(JobRepository.class);var service=mock(JobServiceImpl.class,CALLS_REAL_METHODS);
  when(jobs.lockById(f.job.getJobId())).thenReturn(Optional.of(f.job));
  Map.ofEntries(Map.entry("jobRepository",jobs),Map.entry("deliveryRelease",f.policy),Map.entry("mqttCommands",f.commands),
          Map.entry("robotRepository",f.robots),Map.entry("robotSessions",f.sessions),Map.entry("staffScope",scope),
          Map.entry("accountRepository",accounts),Map.entry("mapping",mock(com.mediassistrover.backend.mapping.MappingLifecycleService.class)),
          Map.entry("eventRepository",mock(JobEventRepository.class)),Map.entry("mapper",mock(RequestJobMapper.class)),
          Map.entry("updates",mock(org.springframework.context.ApplicationEventPublisher.class)),
          Map.entry("handover",mock(DeliverySosHandoverService.class)),
          Map.entry("auditService",audit),Map.entry("objectMapper",json),Map.entry("clock",clock))
          .forEach((key,value)->org.springframework.test.util.ReflectionTestUtils.setField(service,key,value));
  var outcome=com.mediassistrover.backend.dto.job.request.JobRequests.ReconcileOutcome.RESUME_AS_FAILED;
  assertThrows(BusinessRuleException.class,()->service.reconcile(f.job.getJobId(),
          new com.mediassistrover.backend.dto.job.request.JobRequests.ReconcileJobRequest("handled",outcome),actor,null));
  assertEquals(JobStatus.RECOVERY_REQUIRED,f.job.getStatus());assertEquals(RobotStatus.ERROR,f.robot.getStatus());
  var confirmation=new com.mediassistrover.backend.dto.job.request.JobRequests.DeliveryRecoveryConfirmation(true,true,true);
  service.reconcile(f.job.getJobId(),new com.mediassistrover.backend.dto.job.request.JobRequests.ReconcileJobRequest("goods removed and cart secured",outcome,confirmation),actor,null);
  assertEquals(JobStatus.FAILED,f.job.getStatus());assertEquals(RobotStatus.STARTING,f.robot.getStatus());assertTrue(f.session.isClosed());
  assertEquals(ServiceRequestStatus.FAILED,f.request.getStatus());assertFalse(f.policy.requiresReconciliation(f.job));
  assertNull(f.delivery.getDeliveredAt());
 }
}
