package com.mediassistrover.backend.controller.pi;

import com.mediassistrover.backend.ai.RestrictedZoneEventService;
import com.mediassistrover.backend.security.DevicePrincipal;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/v1/pi")
@PreAuthorize("hasRole('DEVICE')") @RequiredArgsConstructor
public class PiRestrictedZoneController {
    private final RestrictedZoneEventService events;
    @GetMapping("/restricted-zone-events/profile") public com.fasterxml.jackson.databind.JsonNode profile(@RequestParam java.util.UUID zoneId,
            @AuthenticationPrincipal DevicePrincipal device){return events.profile(zoneId,device);}
    @PostMapping("/restricted-zone-observations")
    public java.util.Map<String,Boolean> observe(@Valid @RequestBody RestrictedZoneEventService.Request body,
            @AuthenticationPrincipal DevicePrincipal device) {
        return java.util.Map.of("eligible",events.observe(body,device));
    }
    @PostMapping("/restricted-zone-observations/{id}/clear")
    public java.util.Map<String,Boolean> clear(@PathVariable java.util.UUID id,@AuthenticationPrincipal DevicePrincipal device) {
        events.clearObservation(id,device);
        return java.util.Map.of("cleared",true);
    }
    @PostMapping("/restricted-zone-events") public RestrictedZoneEventService.Result report(@Valid @RequestBody RestrictedZoneEventService.Request body,
            @AuthenticationPrincipal DevicePrincipal device) {return events.record(body,device);}
}
