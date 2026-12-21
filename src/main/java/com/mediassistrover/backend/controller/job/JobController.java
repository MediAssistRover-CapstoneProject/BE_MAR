package com.mediassistrover.backend.controller.job;
import com.mediassistrover.backend.dto.common.PageResponse;
import com.mediassistrover.backend.dto.common.DeletionContracts.*;
import com.mediassistrover.backend.dto.job.request.JobRequests.*;
import com.mediassistrover.backend.dto.job.response.JobResponses.*;
import com.mediassistrover.backend.enums.JobStatus;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.JobService;
import com.mediassistrover.backend.util.RequestMetadataFactory;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
import java.time.Instant;
import com.mediassistrover.backend.dto.job.request.WorkflowEventRequest;
import com.mediassistrover.backend.dto.job.response.WorkflowEventResponse;
@RestController @RequestMapping("/api/v1/jobs") @RequiredArgsConstructor @Validated
@PreAuthorize("hasAnyRole('ADMIN','STAFF')") @Tag(name="Jobs")
public class JobController {
    private final com.mediassistrover.backend.service.JobUiEventStream uiEvents;
    @GetMapping(value="/{id}/stream",produces=org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter stream(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor){return uiEvents.subscribe(id,actor);}
    private final JobService service; private final com.mediassistrover.backend.service.WorkflowEventService workflowEventService;
    private final com.mediassistrover.backend.service.NavigationPathArchive paths;
    @GetMapping("/{id}/planned-paths")
    public java.util.List<com.mediassistrover.backend.service.NavigationPathArchive.MovePlans> plannedPaths(
            @PathVariable UUID id, @RequestParam(defaultValue="0") @Min(0) int page,
            @RequestParam(defaultValue="20") @Min(1) @Max(50) int size, @AuthenticationPrincipal AccountPrincipal actor) {
        return paths.movePlans(id, page, size, actor);
    }
    private final com.mediassistrover.backend.service.PatrolJobControlService patrolControl;
    private final com.mediassistrover.backend.service.DeletionPolicy deletionPolicy;
    private final com.mediassistrover.backend.service.DeliverySosHandoverService deliverySosHandover;
    @GetMapping("/{id}/delivery-sos-handover")
    public com.mediassistrover.backend.service.DeliverySosHandoverService.View deliverySosHandover(
            @PathVariable UUID id, @AuthenticationPrincipal AccountPrincipal actor) {
        return deliverySosHandover.view(id, actor);
    }
    @GetMapping public PageResponse<JobResponse> list(@RequestParam(required=false)JobStatus status,@RequestParam(required=false)UUID workflowId,@RequestParam(required=false)UUID requestId,@RequestParam(required=false)UUID robotId,@RequestParam(required=false)Instant from,@RequestParam(required=false)Instant to,@RequestParam(defaultValue="false")boolean includeDeleted,@RequestParam(defaultValue="0")@Min(0)int page,@RequestParam(defaultValue="20")@Min(1)@Max(100)int size,@AuthenticationPrincipal AccountPrincipal a){return PageResponse.from(service.list(status,workflowId,requestId,robotId,from,to,includeDeleted,a,PageRequest.of(page,size,Sort.by(Sort.Direction.DESC,"queuedAt"))));}
    @GetMapping("/{id}") public JobDetailResponse get(@PathVariable UUID id,@RequestParam(defaultValue="false")boolean includeDeleted,@AuthenticationPrincipal AccountPrincipal a){return service.get(id,includeDeleted,a);}
    @GetMapping("/{id}/events") public PageResponse<JobEventResponse> events(@PathVariable UUID id,@RequestParam(defaultValue="0")@Min(0)int page,@RequestParam(defaultValue="50")@Min(1)@Max(200)int size,@AuthenticationPrincipal AccountPrincipal a){return PageResponse.from(service.events(id,a,PageRequest.of(page,size,Sort.by(Sort.Direction.ASC,"occurredAt"))));}
    @io.swagger.v3.oas.annotations.Operation(summary="Request terminal job cancellation", description="Returns CANCELLED immediately. stopStatus tracks MQTT/Pi stop independently; pending or uncertain stops retain robot ownership. Cancelling a suspended patrol disables automatic resume.")
    @PostMapping("/{id}/cancel") public JobResponse cancel(@PathVariable UUID id,@Valid @RequestBody CancelJobRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){return service.cancel(id,b,a,RequestMetadataFactory.from(r));}
    @PostMapping("/{id}/cancel/recover") @PreAuthorize("hasRole('ADMIN')")
    @io.swagger.v3.oas.annotations.Operation(summary="Cancel and request automatic Pi stop reconciliation",
        description="Returns the current Job and stopStatus. BE continues reconciliation through MQTT after Pi reconnects. Poll GET /jobs/{id} or subscribe to the job stream. Cargo clearance may require a separate staff confirmation.")
    public JobResponse recoverCancellation(@PathVariable UUID id,@Valid @RequestBody CancelJobRequest b,
            @AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r) {
        return service.recoverCancellation(id,b,a,RequestMetadataFactory.from(r));
    }
    @io.swagger.v3.oas.annotations.Operation(summary="Suspend a patrol job without losing progress",description="Returns SUSPENDING until physical stop is confirmed. Keeps the same jobId.")
    @PostMapping("/{id}/suspend") public JobDetailResponse suspend(@PathVariable UUID id,@Valid @RequestBody CancelJobRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){return patrolControl.suspend(id,b.reason(),a,RequestMetadataFactory.from(r));}
    @io.swagger.v3.oas.annotations.Operation(summary="Release manual patrol hold or acknowledge unresolved navigation fall review",description="Requires a reason. An ordinary MOVE must be stopped and waiting for FALL_REVIEW. Active incidents and other holds still prevent resuming. Navigation and MQTT readiness are rechecked.")
    @PostMapping("/{id}/resume") public JobDetailResponse resume(@PathVariable UUID id,@Valid @RequestBody CancelJobRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){return patrolControl.resume(id,b.reason(),a,RequestMetadataFactory.from(r));}
    @DeleteMapping("/{id}") public JobResponse archive(@PathVariable UUID id,@Valid @RequestBody LifecycleActionRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){return service.archive(id,b.reason(),a,RequestMetadataFactory.from(r));}
    @GetMapping("/{id}/deletion-impact") public DeletionImpactResponse impact(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal a){return service.deletionImpact(id,a);}
    @DeleteMapping("/{id}/force") @PreAuthorize("hasRole('ADMIN')") public HardDeleteResponse force(@PathVariable UUID id,@RequestHeader("X-Confirm-Hard-Delete")Boolean confirmed,@Valid @RequestBody LifecycleActionRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){deletionPolicy.requireHardDeleteConfirmation(confirmed);return service.forceDelete(id,b.reason(),a,RequestMetadataFactory.from(r));}
    @PostMapping("/{id}/reconcile") @PreAuthorize("hasAnyRole('ADMIN','STAFF')") public JobResponse reconcile(@PathVariable UUID id,@Valid @RequestBody ReconcileJobRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){return service.reconcile(id,b,a,RequestMetadataFactory.from(r));}
    @PostMapping("/{id}/events") @PreAuthorize("hasAnyRole('ADMIN','STAFF')") public WorkflowEventResponse publishEvent(@PathVariable UUID id,@Valid @RequestBody WorkflowEventRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){return workflowEventService.publish(id,b,a,RequestMetadataFactory.from(r));}
    @PostMapping("/{id}/assign-robot") @PreAuthorize("hasRole('ADMIN')") public JobResponse assignRobot(@PathVariable UUID id,@Valid @RequestBody AssignRobotRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){return service.assignRobot(id,b.robotId(),a,RequestMetadataFactory.from(r));}
    @PostMapping("/{id}/assign-staff") @PreAuthorize("hasRole('ADMIN')") public JobResponse assignStaff(@PathVariable UUID id,@Valid @RequestBody AssignStaffRequest b,@AuthenticationPrincipal AccountPrincipal a,HttpServletRequest r){return service.assignStaff(id,b.staffAccountId(),a,RequestMetadataFactory.from(r));}
}
