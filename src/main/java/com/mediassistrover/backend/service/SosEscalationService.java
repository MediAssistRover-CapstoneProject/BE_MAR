package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

@Service @RequiredArgsConstructor
public class SosEscalationService {
    private final EmergencyIncidentRepository incidents;
    private final AlertRepository alerts;
    private final AlertService notifications;
    private final ObjectMapper json;
    private final Clock clock;

    @Transactional
    public void escalate(UUID id) {
        var incident = incidents.lockById(id).orElse(null);
        if (incident == null || !"SOS".equals(incident.getIncidentType()) || !incident.isRoutedSos()
                || incident.getStatus() != EmergencyIncidentStatus.OPEN || incident.getAcknowledgedByAccount() != null
                || incident.getArchivedAt() != null || incident.getSosEscalatedAt() != null) return;
        var now = clock.instant();
        var original = alerts.findByIncidentIncidentId(id).stream()
                .filter(a -> "SOS".equals(a.getNotificationType())).findFirst().orElse(null);
        if (original == null || incident.getSosResponder() != null
                && (original.getExpiresAt() == null || original.getExpiresAt().isAfter(now))) return;
        notifications.createSystemAlert("SOS:ESCALATE:" + id, "SOS_ESCALATED", AlertSeverity.CRITICAL,
                "SOS chưa có người tiếp nhận. Mời quản trị viên mở sự cố để tiếp nhận hoặc điều phối nhân viên.",
                json.createObjectNode().put("incident_id", id.toString()), incident, original.getServiceRequest(),
                null, null, false, AlertAckPolicy.ANY, null);
        incident.setSosEscalatedAt(now);
    }
}
