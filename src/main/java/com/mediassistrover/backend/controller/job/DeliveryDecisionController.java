package com.mediassistrover.backend.controller.job;

import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.DeliveryReceiverDecision;
import com.mediassistrover.backend.service.DeliverySosOpenService;
import com.mediassistrover.backend.util.RequestMetadataFactory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController @RequiredArgsConstructor
@RequestMapping("/api/v1/jobs")
public class DeliveryDecisionController {
    private final DeliveryReceiverDecision decisions;
    private final DeliverySosOpenService sosOpen;
    public record Decline(@NotNull UUID authJobStepId, @NotBlank @Size(max=500) String reason) { }
    public record ConfirmOpen(@NotNull UUID authJobStepId, @NotNull @AssertTrue Boolean confirmOpen) { }

    @PostMapping("/{id}/delivery-sos-handover/confirm-open")
    @PreAuthorize("hasRole('STAFF')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @io.swagger.v3.oas.annotations.Operation(summary="Confirm opening the returned cargo compartment at SOS",
            description="On-duty SOS staff only. Use currentJobStepId from the handover view. A retry for the same visit never opens twice. HTTP 202 acknowledges the request, not the physical door position.")
    public DeliverySosOpenService.Receipt confirmOpen(@PathVariable UUID id, @Valid @RequestBody ConfirmOpen input,
            @AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest request) {
        return sosOpen.confirm(id, input.authJobStepId(), actor, RequestMetadataFactory.from(request));
    }

    @PostMapping("/{id}/receiver-decline") @PreAuthorize("hasRole('STAFF')") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decline(@PathVariable UUID id, @Valid @RequestBody Decline input, @AuthenticationPrincipal AccountPrincipal actor) {
        decisions.decline(id, input.authJobStepId(), input.reason(), actor);
    }
}
