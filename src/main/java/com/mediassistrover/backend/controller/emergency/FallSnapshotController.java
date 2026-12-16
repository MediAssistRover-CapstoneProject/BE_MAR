package com.mediassistrover.backend.controller.emergency;

import com.mediassistrover.backend.ai.FallSnapshotService;
import com.mediassistrover.backend.config.OpenApiConfig;
import com.mediassistrover.backend.exception.FileTooLargeException;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.security.DevicePrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class FallSnapshotController {
    private final FallSnapshotService snapshots;

    @PutMapping(value = "/api/v1/pi/fall-events/{eventId}/snapshot", consumes = MediaType.IMAGE_JPEG_VALUE)
    @PreAuthorize("hasRole('DEVICE')")
    @SecurityRequirement(name = OpenApiConfig.DEVICE_BEARER_SCHEME)
    @Operation(summary = "Attach the original JPEG to a continuous or patrol fall event",
            description = "X-Fall-Captured-At must equal detectedAt. Limit 256 KiB. Retries require identical bytes.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "image/jpeg",
                    schema = @Schema(type = "string", format = "binary"))))
    public ResponseEntity<Void> upload(@PathVariable UUID eventId,
                                       @RequestHeader("X-Fall-Captured-At") Instant capturedAt,
                                       @AuthenticationPrincipal DevicePrincipal device,
                                       HttpServletRequest request) throws IOException {
        // Bound reads even for chunked requests with no Content-Length.
        if (request.getContentLengthLong() > FallSnapshotService.MAX_BYTES)
            throw new FileTooLargeException("Fall snapshot exceeds 256 KiB");
        byte[] jpeg = request.getInputStream().readNBytes(FallSnapshotService.MAX_BYTES + 1);
        snapshots.attach(device, eventId, capturedAt, jpeg);
        return ResponseEntity.noContent().build();
    }

    @GetMapping(value = "/api/v1/emergency-incidents/{incidentId}/snapshot", produces = MediaType.IMAGE_JPEG_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "View a private fall detection frame without confirming the incident")
    public ResponseEntity<byte[]> get(@PathVariable UUID incidentId, @AuthenticationPrincipal AccountPrincipal actor) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(snapshots.read(actor, incidentId));
    }
}
