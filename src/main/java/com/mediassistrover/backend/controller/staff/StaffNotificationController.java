package com.mediassistrover.backend.controller.staff;

import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.StaffNoticeStream;
import com.mediassistrover.backend.service.RestrictedObservations;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import jakarta.servlet.http.HttpServletResponse;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/staff/notifications")
@PreAuthorize("hasRole('STAFF')")
public class StaffNotificationController {
    private final StaffNoticeStream stream;
    private final RestrictedObservations observations;
    private final com.mediassistrover.backend.service.RestrictedPush push;

    public record RegisterToken(@jakarta.validation.constraints.NotNull
            @jakarta.validation.constraints.Pattern(regexp="(?:Expo|Exponent)PushToken\\[[A-Za-z0-9_-]{8,200}\\]") String token) {}

    @org.springframework.web.bind.annotation.PostMapping("/restricted-push")
    public java.util.Map<String,Boolean> register(@AuthenticationPrincipal AccountPrincipal actor,
            @jakarta.validation.Valid @org.springframework.web.bind.annotation.RequestBody RegisterToken request) {
        return java.util.Map.of("registered",push.register(actor,request.token()));
    }
    @org.springframework.web.bind.annotation.DeleteMapping("/restricted-push")
    public java.util.Map<String,Boolean> unregister(@AuthenticationPrincipal AccountPrincipal actor) {
        push.unregister(actor);
        return java.util.Map.of("registered",false);
    }

    @GetMapping("/restricted-observations")
    public java.util.List<RestrictedObservations.Hint> observations(@AuthenticationPrincipal AccountPrincipal actor,
                                                                     HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        return observations.visible(actor);
    }

    @GetMapping(value = "/events", produces = "text/event-stream")
    public SseEmitter events(@AuthenticationPrincipal AccountPrincipal actor, HttpServletResponse response,
                             @RequestParam(defaultValue = "false") boolean includePatrol) {
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-store");
        return stream.subscribe(actor, includePatrol);
    }
}
