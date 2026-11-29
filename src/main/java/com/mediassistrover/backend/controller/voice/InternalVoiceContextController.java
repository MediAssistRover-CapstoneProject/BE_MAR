package com.mediassistrover.backend.controller.voice;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.VoiceInteraction;
import com.mediassistrover.backend.enums.VoiceInteractionStatus;
import com.mediassistrover.backend.repository.VoiceInteractionRepository;
import com.mediassistrover.backend.service.StaffVoiceQueryService;
import com.mediassistrover.backend.service.VoiceNavigationService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;

/** AI-to-BE reads are scoped to an active Pi-created interaction, never a caller-supplied robot ID. */
@RestController
@RequestMapping("/api/v1/internal/voice/interactions")
@Transactional(readOnly = true)
public class InternalVoiceContextController {
    private final VoiceInteractionRepository interactions;
    private final VoiceNavigationService navigation;
    private final StaffVoiceQueryService staff;
    private final Clock clock;
    private final String token;

    public InternalVoiceContextController(VoiceInteractionRepository interactions,
            VoiceNavigationService navigation, StaffVoiceQueryService staff, Clock clock,
            @Value("${app.knowledge.service-token:}") String token) {
        this.interactions = interactions;
        this.navigation = navigation;
        this.staff = staff;
        this.clock = clock;
        this.token = token;
    }

    @GetMapping("/{interactionId}/catalog")
    public ObjectNode catalog(@PathVariable UUID interactionId,
            @RequestHeader(value = "X-Knowledge-Token", required = false) String supplied) {
        return navigation.catalogForRobot(requireActiveRobot(interactionId, supplied));
    }

    @PostMapping("/{interactionId}/staff-questions")
    public StaffVoiceQueryService.Answer staffQuestion(@PathVariable UUID interactionId,
            @RequestHeader(value = "X-Knowledge-Token", required = false) String supplied,
            @Valid @RequestBody StaffVoiceQueryService.Query question) {
        return staff.answerForRobot(question, requireActiveRobot(interactionId, supplied));
    }

    private UUID requireActiveRobot(UUID interactionId, String supplied) {
        if (token == null || token.length() < 32)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "VOICE_SERVICE_NOT_CONFIGURED");
        if (supplied == null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "VOICE_SERVICE_UNAUTHORIZED");
        VoiceInteraction interaction = interactions.findById(interactionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "VOICE_INTERACTION_NOT_FOUND"));
        if (interaction.getStatus() != VoiceInteractionStatus.ACTIVE
                || interaction.getLeaseExpiresAt() != null
                && !interaction.getLeaseExpiresAt().isAfter(clock.instant()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "VOICE_INTERACTION_NOT_ACTIVE");
        return interaction.getRobot().getRobotId();
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleVoiceStatus(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("error",
                error.getReason() == null ? "VOICE_REQUEST_FAILED" : error.getReason()));
    }
}
