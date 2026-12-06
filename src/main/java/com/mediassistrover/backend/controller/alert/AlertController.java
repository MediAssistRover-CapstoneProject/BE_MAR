package com.mediassistrover.backend.controller.alert;
import com.mediassistrover.backend.dto.alert.response.AlertResponses.AlertResponse;
import com.mediassistrover.backend.dto.common.PageResponse;
import com.mediassistrover.backend.dto.common.DeletionContracts.LifecycleActionRequest;
import com.mediassistrover.backend.dto.common.DeletionContracts.DeletionImpactResponse;
import com.mediassistrover.backend.dto.common.DeletionContracts.HardDeleteResponse;
import com.mediassistrover.backend.enums.AlertStatus;
import com.mediassistrover.backend.enums.AlertSeverity;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.AlertService;
import com.mediassistrover.backend.util.RequestMetadataFactory;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.UUID;
@RestController @RequestMapping("/api/v1/alerts") @RequiredArgsConstructor @Validated
@PreAuthorize("hasAnyRole('ADMIN','STAFF')") @Tag(name="Alerts")
public class AlertController {
    private final AlertService service;
    private final com.mediassistrover.backend.service.DeletionPolicy deletionPolicy;
    @GetMapping public PageResponse<AlertResponse> list(@RequestParam(required=false)AlertStatus status,
            @RequestParam(required=false)AlertSeverity severity,@RequestParam(required=false)String type,
            @RequestParam(required=false)Instant from,@RequestParam(required=false)Instant to,@RequestParam(required=false)UUID robotId,
            @RequestParam(defaultValue="false")boolean includeDeleted,@RequestParam(defaultValue="0")@Min(0)int page,@RequestParam(defaultValue="20")@Min(1)@Max(100)int size,
            @AuthenticationPrincipal AccountPrincipal actor){
        Pageable pageable=PageRequest.of(page,size,Sort.by(Sort.Direction.DESC,"createdAt","alertId"));
        if ("BATTERY".equalsIgnoreCase(type) || robotId!=null)
            return PageResponse.from(service.listBattery(status,severity,type,robotId,from,to,includeDeleted,actor,pageable));
        return PageResponse.from(service.list(status,severity,type,from,to,includeDeleted,actor,pageable));
    }
    @GetMapping("/{id}") public AlertResponse get(@PathVariable UUID id,@RequestParam(defaultValue="false")boolean includeDeleted,@AuthenticationPrincipal AccountPrincipal actor){return service.get(id,includeDeleted,actor);}
    @PostMapping("/{id}/acknowledge") public AlertResponse acknowledge(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.acknowledge(id,actor,RequestMetadataFactory.from(request));}
    @PostMapping("/{id}/resolve") public AlertResponse resolve(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.resolve(id,actor,RequestMetadataFactory.from(request));}
    @PostMapping("/{id}/false-alarm") public AlertResponse falseAlarm(@PathVariable UUID id,
            @jakarta.validation.Valid @RequestBody LifecycleActionRequest body,@AuthenticationPrincipal AccountPrincipal actor,
            HttpServletRequest request){return service.falseAlarm(id,body.reason(),actor,RequestMetadataFactory.from(request));}
    @PostMapping("/{id}/close") public AlertResponse close(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.close(id,actor,RequestMetadataFactory.from(request));}
    @DeleteMapping("/{id}") public AlertResponse archive(@PathVariable UUID id,@jakarta.validation.Valid @RequestBody LifecycleActionRequest body,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){return service.archive(id,body.reason(),actor,RequestMetadataFactory.from(request));}
    @GetMapping("/{id}/deletion-impact") @PreAuthorize("hasRole('ADMIN')") public DeletionImpactResponse impact(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor){return service.deletionImpact(id,actor);}
    @DeleteMapping("/{id}/force") @PreAuthorize("hasRole('ADMIN')") public HardDeleteResponse force(@PathVariable UUID id,@RequestHeader("X-Confirm-Hard-Delete")Boolean confirmed,@jakarta.validation.Valid @RequestBody LifecycleActionRequest body,@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){deletionPolicy.requireHardDeleteConfirmation(confirmed);return service.forceDelete(id,body.reason(),actor,RequestMetadataFactory.from(request));}
}
