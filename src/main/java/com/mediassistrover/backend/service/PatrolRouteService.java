package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.PatrolRoute;
import com.mediassistrover.backend.enums.WorkflowStatus;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ConflictException;
import com.mediassistrover.backend.exception.ResourceNotFoundException;
import com.mediassistrover.backend.mqtt.MqttRolloutService;
import com.mediassistrover.backend.mqtt.MqttWire;
import com.mediassistrover.backend.repository.AccountRepository;
import com.mediassistrover.backend.repository.PatrolRouteRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

@Service @RequiredArgsConstructor
public class PatrolRouteService {
    public record Create(@NotBlank @Size(max = 160) String name, @NotNull JsonNode inputs) { }
    public record Speed(@NotNull @DecimalMin("0.05") @DecimalMax("0.60") Double maxSpeedMps,
                        @DecimalMin("0.05") @DecimalMax("0.60") Double expectedMaxSpeedMps) { }
    public record Result(UUID routeId, String name, UUID workflowId, JsonNode inputs, Instant createdAt) { }

    private final PatrolRouteRepository routes;
    private final PatrolWorkflowService patrol;
    private final MqttRolloutService rollout;
    private final MqttWire wire;
    private final Clock clock;
    private final AccountRepository accounts;
    private final AuditService audit;

    @Transactional(readOnly = true)
    public Page<Result> list(Pageable page) {
        return routes.findAll(page).map(this::result);
    }

    @Transactional(readOnly = true)
    public Page<Result> listPublished(Pageable page) {
        return routes.findByWorkflowStatusAndWorkflowAcceptsNewJobsTrue(WorkflowStatus.PUBLISHED, page)
                .map(this::result);
    }

    @Transactional(readOnly = true)
    public boolean matchesSavedRoute(UUID workflowId, JsonNode inputs) {
        return routes.findByWorkflowWorkflowId(workflowId).stream()
                .anyMatch(route -> route.getInputs().equals((left, right) -> {
                    if (left.isNumber() && right.isNumber()) {
                        return left.decimalValue().compareTo(right.decimalValue());
                    }
                    return left.equals(right) ? 0 : 1;
                }, inputs));
    }

    @Transactional(readOnly = true)
    public Result get(UUID id) {
        return result(routes.findById(id).orElseThrow(() -> new ResourceNotFoundException("Patrol route not found: " + id)));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result create(Create request, UUID key, AccountPrincipal actor, RequestMetadata metadata) {
        if (!(request.inputs() instanceof ObjectNode inputs) || wire.bytes(inputs).length > 65_536)
            throw new BusinessRuleException("Patrol route inputs must be a JSON object of at most 64 KiB");
        String name = request.name().strip();
        String fingerprint = key == null ? null : wire.canonicalHash(wire.object().put("name", name).set("inputs", inputs));

        // Serialize the first template publication and exact retries before taking a consistent DB snapshot.
        rollout.lockForWorkflowMaintenance();
        if (key != null) {
            var previous = routes.findByCreatedByAccountIdAndRequestKey(actor.accountId(), key);
            if (previous.isPresent()) {
                if (!fingerprint.equals(previous.get().getRequestFingerprint()))
                    throw new ConflictException("Idempotency-Key was used for a different patrol route");
                return result(previous.get());
            }
        }
        ObjectNode frozen = inputs.deepCopy();
        var workflow = patrol.prepareRouteTemplate(frozen, actor, metadata);
        var route = routes.save(PatrolRoute.builder().name(name).workflow(workflow).inputs(frozen)
                .createdAt(clock.instant().truncatedTo(ChronoUnit.MICROS)).createdByAccountId(actor.accountId())
                .requestKey(key).requestFingerprint(fingerprint).build());
        audit.record(accounts.getReferenceById(actor.accountId()), "PATROL_ROUTE_CREATED", "PatrolRoute", route.getRouteId(),
                null, Map.of("name", name, "workflowId", workflow.getWorkflowId(), "checkpointCount", frozen.path("checkpoints").size()), metadata);
        return result(route);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result changeSpeed(UUID id, Speed request, AccountPrincipal actor, RequestMetadata metadata) {
        if (request.maxSpeedMps() == null || !Double.isFinite(request.maxSpeedMps())
                || request.maxSpeedMps() < .05 || request.maxSpeedMps() > .60)
            throw new BusinessRuleException("Saved patrol route speed must be 0.05..0.60 m/s");
        var route = routes.findForUpdateByRouteId(id)
                .orElseThrow(() -> new ResourceNotFoundException("Patrol route not found: " + id));
        var template = route.getWorkflow();
        if (template.getStatus() != WorkflowStatus.PUBLISHED || !template.isAcceptsNewJobs()
                || !PatrolWorkflowService.isTemplate(template) || !(route.getInputs() instanceof ObjectNode inputs))
            throw new BusinessRuleException("The saved patrol template is unavailable");
        double before = inputs.path("max_speed_mps").asDouble(PatrolTemplateDefinition.DEFAULT_SPEED_MPS);
        double after = request.maxSpeedMps();
        if (inputs.hasNonNull("max_speed_mps") && Double.compare(before, after) == 0)
            return result(route);
        if (request.expectedMaxSpeedMps() != null && Double.compare(before, request.expectedMaxSpeedMps()) != 0)
            throw new ConflictException("Patrol speed changed. Reload the route before editing.");
        ObjectNode updated = inputs.deepCopy().put("max_speed_mps", after);
        patrol.validateSavedRouteInputs(template, updated);
        // Keep the original create-request fingerprint for an idempotent POST replay.
        route.replaceInputs(updated);
        audit.record(accounts.getReferenceById(actor.accountId()), "PATROL_ROUTE_SPEED_CHANGED", "PatrolRoute",
                id, Map.of("max_speed_mps", before), Map.of("max_speed_mps", after), metadata);
        return result(route);
    }

    private Result result(PatrolRoute route) {
        return new Result(route.getRouteId(), route.getName(), route.getWorkflow().getWorkflowId(), route.getInputs(), route.getCreatedAt());
    }
}
