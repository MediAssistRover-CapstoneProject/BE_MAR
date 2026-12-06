package com.mediassistrover.backend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.exception.ResourceNotFoundException;
import com.mediassistrover.backend.repository.EmergencyIncidentRepository;
import com.mediassistrover.backend.repository.JobRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class NavigationPathArchive {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final JobRepository jobs;
    private final EmergencyIncidentRepository incidents;
    private final StaffOperationalScopePolicy scope;

    public record MovePlans(JsonNode first, JsonNode latest) {}

    void saveMove(UUID step, UUID endpoint, JsonNode plan) {
        String payload = plan.toString();
        jdbc.update("""
                INSERT INTO MovePlanSnapshot(job_step_id,endpoint_id,first_plan,latest_plan)
                VALUES (UUID_TO_BIN(?),UUID_TO_BIN(?),?,?)
                ON DUPLICATE KEY UPDATE latest_plan=?
                """, step.toString(), endpoint.toString(), payload, payload, payload);
    }

    @Transactional(readOnly = true)
    public List<MovePlans> movePlans(UUID jobId, int page, int size, AccountPrincipal actor) {
        var job = jobs.findById(jobId).orElseThrow(() -> new ResourceNotFoundException("Job not found"));
        scope.requireJobAccess(job, actor);
        if (job.getArchivedAt() != null) throw new ResourceNotFoundException("Job not found");
        return jdbc.query("""
                SELECT p.first_plan,p.latest_plan FROM MovePlanSnapshot p
                JOIN JobStep s ON s.job_step_id=p.job_step_id
                JOIN JobTask t ON t.job_task_id=s.job_task_id WHERE t.job_id=UUID_TO_BIN(?)
                ORDER BY s.execution_sequence_no,s.job_step_id,p.endpoint_id LIMIT ? OFFSET ?
                """, (r, n) -> new MovePlans(json(r.getString(1)), json(r.getString(2))),
                jobId.toString(), size, (long) page * size);
    }

    public void saveResponse(UUID incidentId, SosResponseRouteService.Response route) {
        if (!"FOUND".equals(route.status())) return;
        String payload = mapper.valueToTree(route).toString();
        jdbc.update("""
                INSERT INTO IncidentResponseRoute(incident_id,route_json) VALUES(UUID_TO_BIN(?),?)
                ON DUPLICATE KEY UPDATE route_json=?
                """, incidentId.toString(), payload, payload);
    }

    @Transactional(readOnly = true)
    public JsonNode responseRoute(UUID incidentId, AccountPrincipal actor) {
        var incident = incidents.findById(incidentId)
                .orElseThrow(() -> new ResourceNotFoundException("Incident not found"));
        scope.requireIncidentAccess(incident, actor);
        if (incident.getArchivedAt() != null) throw new ResourceNotFoundException("Incident not found");
        return jdbc.query("SELECT route_json FROM IncidentResponseRoute WHERE incident_id=UUID_TO_BIN(?)",
                (r, n) -> json(r.getString(1)), incidentId.toString()).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("No response route has been recorded"));
    }

    private JsonNode json(String value) {
        try {
            return mapper.readTree(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored navigation path", error);
        }
    }
}
