package com.mediassistrover.backend.controller.schedule;

import com.mediassistrover.backend.dto.common.PageResponse;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.PatrolRouteService;
import com.mediassistrover.backend.util.RequestMetadataFactory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController @RequestMapping("/api/v1")
@RequiredArgsConstructor @Validated
@Tag(name = "Saved patrol routes")
public class PatrolRouteController {
    private final PatrolRouteService routes;

    @GetMapping("/admin/patrol-routes")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "List saved patrol routes in reverse creation order")
    public PageResponse<PatrolRouteService.Result> list(@RequestParam(defaultValue = "0") @Min(0) int page,
                                                        @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return PageResponse.from(routes.list(PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "routeId"))));
    }

    @GetMapping("/patrol-routes/published")
    @PreAuthorize("hasAnyRole('ADMIN','STAFF')")
    @Operation(summary = "List named routes that use a published workflow accepting new jobs")
    public PageResponse<PatrolRouteService.Result> published(
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return PageResponse.from(routes.listPublished(PageRequest.of(
                page, size, Sort.by(Sort.Direction.DESC, "createdAt", "routeId"))));
    }

    @GetMapping("/admin/patrol-routes/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Get a saved patrol route and its ordered checkpoint bindings")
    public PatrolRouteService.Result get(@PathVariable UUID id) {
        return routes.get(id);
    }

    @PatchMapping("/admin/patrol-routes/{id}/speed")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Change the speed of a saved patrol route",
            description = "Applies to future uses of this route. Existing schedules and jobs keep their original inputs.")
    public PatrolRouteService.Result speed(@PathVariable UUID id,
            @Valid @RequestBody PatrolRouteService.Speed body,
            @AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest request) {
        return routes.changeSpeed(id, body, actor, RequestMetadataFactory.from(request));
    }

    @PostMapping("/admin/patrol-routes") @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Save a named patrol route without scheduling or starting it",
            description = "An optional UUID Idempotency-Key replays the original save for this account.")
    public PatrolRouteService.Result create(@Valid @RequestBody PatrolRouteService.Create body,
            @RequestHeader(value = "Idempotency-Key", required = false) UUID key,
            @AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest request) {
        return routes.create(body, key, actor, RequestMetadataFactory.from(request));
    }
}
