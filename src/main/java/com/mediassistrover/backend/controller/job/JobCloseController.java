package com.mediassistrover.backend.controller.job;

import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.JobCloseService;
import com.mediassistrover.backend.service.JobCloseService.CloseRequest;
import com.mediassistrover.backend.service.JobCloseService.State;
import com.mediassistrover.backend.util.RequestMetadataFactory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController @RequestMapping("/api/v1/jobs") @Validated @RequiredArgsConstructor
@PreAuthorize("hasAnyRole('ADMIN','STAFF')")
public class JobCloseController {
    private final JobCloseService service;

    @GetMapping("/{id}/close")
    public State status(@PathVariable UUID id,@AuthenticationPrincipal AccountPrincipal actor) {
        return service.status(id,actor);
    }

    @PostMapping("/{id}/close")
    public ResponseEntity<State> close(@PathVariable UUID id,
            @RequestHeader("Idempotency-Key") @Pattern(regexp="[A-Za-z0-9._:-]{8,128}") String key,
            @RequestBody @Valid CloseRequest request,@AuthenticationPrincipal AccountPrincipal actor,
            HttpServletRequest http) {
        State result=service.close(id,key,request,actor,RequestMetadataFactory.from(http));
        return ResponseEntity.status(result.closed()?200:202).body(result);
    }
}
