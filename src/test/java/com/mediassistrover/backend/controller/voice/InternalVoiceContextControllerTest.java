package com.mediassistrover.backend.controller.voice;

import com.mediassistrover.backend.entity.Robot;
import com.mediassistrover.backend.entity.VoiceInteraction;
import com.mediassistrover.backend.enums.VoiceInteractionStatus;
import com.mediassistrover.backend.mqtt.MqttWire;
import com.mediassistrover.backend.repository.VoiceInteractionRepository;
import com.mediassistrover.backend.service.StaffVoiceQueryService;
import com.mediassistrover.backend.service.VoiceNavigationService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternalVoiceContextControllerTest {
    private final String token = "voice-backend-service-token-32-characters";
    private final Instant now = Instant.parse("2026-11-29T07:00:00Z");
    private final VoiceInteractionRepository interactions = mock(VoiceInteractionRepository.class);
    private final VoiceNavigationService navigation = mock(VoiceNavigationService.class);
    private final StaffVoiceQueryService staff = mock(StaffVoiceQueryService.class);
    private final InternalVoiceContextController controller = new InternalVoiceContextController(
            interactions, navigation, staff, Clock.fixed(now, ZoneOffset.UTC), token);

    @Test void catalogAndStaffQuestionAreBoundToTheActiveInteractionRobot() {
        UUID interactionId = UUID.randomUUID(), robotId = UUID.randomUUID();
        var interaction = VoiceInteraction.builder().voiceInteractionId(interactionId)
                .status(VoiceInteractionStatus.ACTIVE).leaseExpiresAt(now.plusSeconds(60))
                .robot(Robot.builder().robotId(robotId).build()).build();
        when(interactions.findById(interactionId)).thenReturn(Optional.of(interaction));
        var catalog = new MqttWire().object().put("mapAvailable", true);
        when(navigation.catalogForRobot(robotId)).thenReturn(catalog);
        assertSame(catalog, controller.catalog(interactionId, token));
        var question = new StaffVoiceQueryService.Query("Ai đang trực?", null, null,
                StaffVoiceQueryService.StaffIntent.ROSTER);
        var answer = new StaffVoiceQueryService.Answer(true, "STAFF_ROSTER", "Thanh đang trực.", now);
        when(staff.answerForRobot(question, robotId)).thenReturn(answer);
        assertSame(answer, controller.staffQuestion(interactionId, token, question));
        verify(navigation).catalogForRobot(robotId);
        verify(staff).answerForRobot(question, robotId);
    }

    @Test void wrongTokenOrExpiredInteractionCannotReadLiveFacts() {
        UUID interactionId = UUID.randomUUID();
        var unauthorized = assertThrows(ResponseStatusException.class,
                () -> controller.catalog(interactionId, "wrong"));
        assertEquals(HttpStatus.UNAUTHORIZED, controller.handleVoiceStatus(unauthorized).getStatusCode());
        verifyNoInteractions(interactions);
        when(interactions.findById(interactionId)).thenReturn(Optional.of(VoiceInteraction.builder()
                .status(VoiceInteractionStatus.ACTIVE).leaseExpiresAt(now.minusSeconds(1)).build()));
        var expired = assertThrows(ResponseStatusException.class,
                () -> controller.catalog(interactionId, token));
        assertEquals(HttpStatus.CONFLICT, controller.handleVoiceStatus(expired).getStatusCode());
        verifyNoInteractions(navigation, staff);
    }
}
