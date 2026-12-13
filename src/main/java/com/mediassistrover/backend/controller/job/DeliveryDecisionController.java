package com.mediassistrover.backend.controller.job;

import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.DeliveryReceiverDecision;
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
    public record Decline(@NotNull UUID authJobStepId, @NotBlank @Size(max=500) String reason) { }

    @PostMapping("/{id}/receiver-decline") @PreAuthorize("hasRole('STAFF')") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decline(@PathVariable UUID id, @Valid @RequestBody Decline input, @AuthenticationPrincipal AccountPrincipal actor) {
        decisions.decline(id, input.authJobStepId(), input.reason(), actor);
    }
}
