package com.mediassistrover.backend.controller.emergency;
import com.mediassistrover.backend.dto.common.PageResponse;
import com.mediassistrover.backend.dto.common.DeletionContracts.LifecycleActionRequest;
import com.mediassistrover.backend.dto.common.DeletionContracts.DeletionImpactResponse;
import com.mediassistrover.backend.dto.common.DeletionContracts.HardDeleteResponse;
import com.mediassistrover.backend.dto.emergency.request.EmergencyRequests.Resolution;
import com.mediassistrover.backend.dto.emergency.response.EmergencyResponses.IncidentResponse;
import com.mediassistrover.backend.enums.EmergencyIncidentStatus;
import com.mediassistrover.backend.enums.EmergencyIncidentSeverity;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.EmergencyService;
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
import java.time.Instant;
import java.util.UUID;
@RestController @RequestMapping("/api/v1/emergency-incidents") @RequiredArgsConstructor @Validated
@PreAuthorize("hasAnyRole('ADMIN','STAFF')") @Tag(name="Emergency Incidents")
public class EmergencyController {
    private final EmergencyService service;
    @PostMapping("/{id}/cancel")
    @io.swagger.v3.oas.annotations.Operation(summary="Close a fall incident and cancel its response jobs over MQTT")
    public Object cancel(@PathVariable UUID id,@Valid @RequestBody com.mediassistrover.backend.dto.job.request.JobRequests.CancelJobRequest body,
            @AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        return service.cancelFall(id,body.reason(),actor,RequestMetadataFactory.from(request));
    }

    private final com.mediassistrover.backend.service.SosResponseRouteService responseRoutes;
    private final com.mediassistrover.backend.service.NavigationPathArchive paths;
    private final com.mediassistrover.backend.service.DeletionPolicy deletionPolicy;
    @GetMapping public PageResponse<IncidentResponse> list(@RequestParam(required=false)EmergencyIncidentStatus status,
            @RequestParam(required=false)EmergencyIncidentSeverity severity,@RequestParam(required=false)String type,
            @RequestParam(required=false)UUID mapId,@RequestParam(required=false)UUID roomId,
            @RequestParam(required=false)Instant from,@RequestParam(required=false)Instant to,
            @RequestParam(defaultValue="false")boolean includeDeleted,@RequestParam(defaultValue="0")@Min(0)int page,@RequestParam(defaultValue="20")@Min(1)@Max(100)int size,
            @AuthenticationPrincipal AccountPrincipal actor){return PageResponse.from(service.list(status,severity,type,mapId,roomId,from,to,includeDeleted,actor,PageRequest.of(page,size,Sort.by(Sort.Direction.DESC,"occurredAt"))));}
    @GetMapping("/{id}") public IncidentResponse get(@PathVariable UUID id,@RequestParam(defaultValue="false")boolean includeDeleted,@AuthenticationPrincipal AccountPrincipal actor){return service.get(id,includeDeleted,actor);}
    @PostMapping("/{id}/confirm")
    @io.swagger.v3.oas.annotations.Operation(summary="Confirm an SOS or suspected fall and start handling",
            description="Admin or assigned SOS responder. The first fall confirmation requires an active camera review by the same account. Repeated confirmation returns the current IN_PROGRESS incident.")
    public IncidentResponse confirm(@PathVariable UUID id, @AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest request) {
        return service.confirm(id, actor, RequestMetadataFactory.from(request));
    }
    @GetMapping("/{id}/location")
    @io.swagger.v3.oas.annotations.Operation(summary="View the saved location of a suspected fall")
    public com.mediassistrover.backend.service.SosResponseRouteService.Response location(
            @PathVariable UUID id, @AuthenticationPrincipal AccountPrincipal actor) {
        return responseRoutes.preview(id, actor);
    }
    @GetMapping("/{id}/response-route")
    @io.swagger.v3.oas.annotations.Operation(summary="Shortest grid route from the SOS room to a confirmed incident, in centimetres",
            description="SOS uses the recorded incident position. A suspected fall requires a recorded RGB-D patient location and may use a nearby walkable cell. The robot viewpoint is a map marker.")
    public com.mediassistrover.backend.service.SosResponseRouteService.Response responseRoute(
            @PathVariable UUID id, @AuthenticationPrincipal AccountPrincipal actor) {
        var route = responseRoutes.route(id, actor);
        paths.saveResponse(id, route);
        return route;
    }
    @GetMapping("/{id}/response-route/saved")
    public com.fasterxml.jackson.databind.JsonNode savedResponseRoute(@PathVariable UUID id,
            @AuthenticationPrincipal AccountPrincipal actor) {
        return paths.responseRoute(id, actor);
    }
    @PostMapping("/{id}/acknowledge") public IncidentResponse acknowledge(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.acknowledge(id,actor,RequestMetadataFactory.from(request));}
    @PostMapping("/{id}/start") public IncidentResponse start(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.start(id,actor,RequestMetadataFactory.from(request));}
    @PostMapping("/{id}/resolve") public IncidentResponse resolve(@PathVariable UUID id,@Valid @RequestBody Resolution body,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.resolve(id,body,actor,RequestMetadataFactory.from(request));}
    @PostMapping("/{id}/close") public IncidentResponse close(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.close(id,actor,RequestMetadataFactory.from(request));}
    @PostMapping("/{id}/false-alarm") public IncidentResponse falseAlarm(@PathVariable UUID id,@Valid @RequestBody Resolution body,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.falseAlarm(id,body,actor,RequestMetadataFactory.from(request));}
    @DeleteMapping("/{id}") public IncidentResponse archive(@PathVariable UUID id,@Valid @RequestBody LifecycleActionRequest body,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.archive(id,body.reason(),actor,RequestMetadataFactory.from(request));}
    @GetMapping("/{id}/deletion-impact") @PreAuthorize("hasRole('ADMIN')") public DeletionImpactResponse impact(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor){return service.deletionImpact(id,actor);}
    @DeleteMapping("/{id}/force") @PreAuthorize("hasRole('ADMIN')") public HardDeleteResponse force(@PathVariable UUID id,@RequestHeader("X-Confirm-Hard-Delete")Boolean confirmed,@Valid @RequestBody LifecycleActionRequest body,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){deletionPolicy.requireHardDeleteConfirmation(confirmed);return service.forceDelete(id,body.reason(),actor,RequestMetadataFactory.from(request));}
}
