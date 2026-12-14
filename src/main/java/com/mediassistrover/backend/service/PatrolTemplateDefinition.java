package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.dto.workflow.request.WorkflowRequests.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;

import java.util.ArrayList;
import java.util.List;

/** A bounded, route-independent patrol round. All destination authority comes from frozen Job inputs. */
final class PatrolTemplateDefinition {
    static final int VERSION = 5;
    // V5 remains the default for saved routes and callers that do not opt in.
    static final int DEFERRED_VERSION = 6;
    static final int MIN_CHECKPOINTS = 3;
    static final int MAX_CHECKPOINTS = 11;
    static final String V4_CODE = "WF_PATROL_TEMPLATE_V4";
    static final String CODE = "WF_PATROL_TEMPLATE_V5";
    static final double DEFAULT_SPEED_MPS = .35;
    static final String V6_CODE = "WF_PATROL_TEMPLATE_V6";
    static final String SHORT_OBSERVATION_CAPABILITY = "patrol-fall-short-v1";
    static final String CONTINUOUS_FALL_CAPABILITY = "continuous-fall-v1";
    private PatrolTemplateDefinition() { }

    static String code(int count, int version) {
        requireCount(count);
        return switch (version) {
            case 4 -> V4_CODE;
            case 5 -> CODE;
            case 6 -> V6_CODE;
            default -> "WF_PATROL_TEMPLATE_V" + version + "_" + count;
        };
    }

    static void requireCount(int count) {
        if (count < MIN_CHECKPOINTS || count > MAX_CHECKPOINTS) throw new BusinessRuleException("Patrol templates require 3..11 checkpoints");
    }

    static GraphCreateRequest graph(ObjectMapper json, int count, String code) {
        return graph(json,count,code,VERSION);
    }

    static GraphCreateRequest graph(ObjectMapper json, int count, String code, int version) {
        requireCount(count);
        if (version < 1 || version > DEFERRED_VERSION || version >= 4 && count != MAX_CHECKPOINTS)
            throw new BusinessRuleException("Unsupported patrol template version or checkpoint limit");
        boolean dynamic = version >= 4;
        boolean observeAtCheckpoint = version < 5;
        boolean deferBlocked = version == DEFERRED_VERSION;
        List<GraphStepRequest> actions = new ArrayList<>();
        List<GraphTransitionRequest> routes = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            int number = index + 1;
            String branch = checkpointEntry(number, dynamic);
            String choose = "CHECKPOINT_" + number, direct = "MOVE_" + number, group = "GROUP_" + number;
            String sense = "SENSE_" + number;
            String path = "/inputs/checkpoints/" + index;
            String next = number == count ? null : checkpointEntry(number + 1, dynamic);
            if (deferBlocked && next == null) next = "DUE_" + (count - 1);
            String afterArrival = observeAtCheckpoint ? sense : next;
            if (!branch.equals(choose)) {
                var present = json.createObjectNode();
                present.putObject("expression").put("path", path).put("operator", "EXISTS");
                add(json, actions, StepType.CHECK_CONDITION, branch, 30, present, json.createObjectNode());
                var hasCheckpoint = json.createObjectNode().put("path", "/result/value").put("operator", "EQ").put("value", true);
                routes.add(new GraphTransitionRequest(branch, choose, TransitionOutcome.SUCCESS, hasCheckpoint, 1, false, null));
                routes.add(new GraphTransitionRequest(branch, deferBlocked ? "DUE_" + (number - 2) : null,
                        TransitionOutcome.SUCCESS, null, 2, true, deferBlocked ? null : TerminalStatus.SUCCEEDED));
                failures(routes, branch);
            }
            var condition = json.createObjectNode();
            condition.putObject("expression").put("path", path + "/endpoint_group_id").put("operator", "EXISTS");
            add(json, actions, StepType.CHECK_CONDITION, choose, 30, condition, json.createObjectNode());
            var trueCondition = json.createObjectNode().put("path", "/result/value").put("operator", "EQ").put("value", true);
            routes.add(new GraphTransitionRequest(choose, group + "_RESOLVE", TransitionOutcome.SUCCESS,
                    trueCondition, 1, false, null));
            routes.add(new GraphTransitionRequest(choose, direct, TransitionOutcome.SUCCESS, null, 2, true, null));
            failures(routes, choose);
            var directInputs = json.createObjectNode();
            directInputs.set("map_id", ref(json, "/inputs/map_id"));
            directInputs.set("endpoint_id", ref(json, path + "/endpoint_id"));
            directInputs.set("max_speed_mps", ref(json, "/inputs/max_speed_mps"));
            int moveTimeout=version>=3 ? 120 : 60;
            add(json, actions, StepType.MOVE, direct, moveTimeout, json.createObjectNode().put("mode", "PATROL"), directInputs);
            success(routes, direct, afterArrival);
            if (deferBlocked && number < count) {
                // A DEFER result exists only for this checkpoint and this round. A blocked
                // final destination has no intervening work and must not immediately loop.
                String marker = "DEFER_" + number;
                routes.add(new GraphTransitionRequest(direct, null, TransitionOutcome.FAILURE,
                        json.createObjectNode().put("path", "/error/errorCode").put("operator", "NE").put("value", "PATH_UNAVAILABLE"),
                        1, false, TerminalStatus.FAILED));
                routes.add(new GraphTransitionRequest(direct, marker, TransitionOutcome.FAILURE,
                        json.createObjectNode().put("path", "/error/physicalStopConfirmed").put("operator", "EQ").put("value", true),
                        2, false, null));
                routes.add(new GraphTransitionRequest(direct, null, TransitionOutcome.FAILURE, null, 3, true, TerminalStatus.RECOVERY_REQUIRED));
                routes.add(new GraphTransitionRequest(direct, null, TransitionOutcome.TIMEOUT, null, 1, true, TerminalStatus.FAILED));
                check(json, actions, routes, marker, "/inputs/checkpoints/" + number, next, null, TerminalStatus.FAILED);
            } else failures(routes, direct);
            EndpointGroupWorkflowSupport.append(json, actions, routes, "PATROL", group,
                    ref(json, path + "/endpoint_group_id"), ref(json, "/inputs/map_id"), "PATROL", .25,
                    moveTimeout, 2, afterArrival, TerminalStatus.FAILED, version>=2,
                    next);
            // Keep the shared group's committed SELECT_TARGET reference, while speed remains a Job input.
            for (int position = 0; position < actions.size(); position++) {
                var action = actions.get(position);
                if (!(group + "_MOVE").equals(action.stepCode())) continue;
                ObjectNode params = action.paramsJson().deepCopy(); params.remove("max_speed_mps");
                ObjectNode mapping = action.inputMappingJson().deepCopy();
                mapping.set("max_speed_mps", ref(json, "/inputs/max_speed_mps"));
                actions.set(position, new GraphStepRequest(action.taskCode(), action.stepType(), action.stepCode(),
                        action.stepName(), action.sequenceNo(), action.description(), params, mapping, action.timeoutSec(),
                        action.maxAttempts(), action.retryDelaySec(), action.retryCodesJson(), action.maxVisits(), action.auditLevel()));
            }
            if (observeAtCheckpoint) {
                var sensing = json.createObjectNode().put("sensing_type", "PATROL_FALL").put("fall_detection", true);
                if (dynamic) sensing.put("window_sec", 1.5);
                else sensing.put("window_sec", 3);
                add(json, actions, StepType.EXECUTE_SENSING, sense, 13, sensing, json.createObjectNode());
                success(routes, sense, next); failures(routes, sense);
            }
        }
        // Only traverse the slots preceding the final destination. The same-round
        // /outputs scope prevents pending retries leaking into a subsequent round.
        if (deferBlocked) for (int number = count - 1; number >= 1; number--) {
            String next = number == 1 ? null : "DUE_" + (number - 1);
            String retry = "MOVE_" + number + "_RETRY";
            check(json, actions, routes, "DUE_" + number, "/outputs/DEFER_" + number + "/value",
                    retry, next, next == null ? TerminalStatus.SUCCEEDED : null);
            String direct = "MOVE_" + number;
            var original = actions.stream().filter(action -> direct.equals(action.stepCode())).findFirst().orElseThrow();
            add(json, actions, StepType.MOVE, retry, original.timeoutSec(), original.paramsJson().deepCopy(),
                    original.inputMappingJson().deepCopy());
            success(routes, retry, next);
            failures(routes, retry);
        }
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("map_id").add("checkpoints");
        var properties = schema.putObject("properties");
        properties.putObject("map_id").put("type", "string").put("format", "uuid");
        properties.putObject("navigation_session_id").put("type", "string").put("format", "uuid");
        properties.putObject("patrol_repeat_count").put("type", "integer").put("minimum", 0).put("maximum", 1000);
        properties.putObject("max_speed_mps").put("type", "number").put("minimum", .05).put("maximum", version >= 5 ? .60 : .35);
        var items = properties.putObject("checkpoints").put("type", "array").put("minItems", dynamic ? MIN_CHECKPOINTS : count)
                .put("maxItems", count).putObject("items").put("type", "object").put("additionalProperties", false);
        var fields = items.putObject("properties");
        fields.putObject("endpoint_id").put("type", "string").put("format", "uuid");
        fields.putObject("endpoint_group_id").put("type", "string").put("format", "uuid");
        var choices = items.putArray("oneOf");
        choices.addObject().putArray("required").add("endpoint_id");
        choices.addObject().putArray("required").add("endpoint_group_id");
        var ui = json.createObjectNode();
        ui.putObject("patrol_template").put("version", version).put("checkpointCount", count);
        var defaults = json.createObjectNode().put("patrol_repeat_count", 1)
                .put("max_speed_mps", version >= 5 ? DEFAULT_SPEED_MPS : .25);
        int duration = actions.stream().mapToInt(action -> action.timeoutSec() * action.maxVisits()).sum() + 300;
        var workflow = new WorkflowUpsertRequest(code, 1, dynamic ? "Tuần tra linh hoạt" : "Tuần tra " + count + " điểm", "PATROL",
                deferBlocked ? "Continuous patrol with one round-end retry for blocked direct checkpoints"
                        : !observeAtCheckpoint ? "Patrol with 3..11 destinations and continuous fall monitoring"
                        : dynamic ? "Patrol with 3..11 destinations selected per job or schedule and 1.5-second checkpoint observation"
                        : "Reusable patrol with destinations selected per job or schedule and a 3-second checkpoint observation",
                schema, ui, defaults, json.createObjectNode(), json.createArrayNode(), duration,
                actions.stream().mapToInt(GraphStepRequest::maxVisits).sum(), 3, 3);
        return new GraphCreateRequest(workflow, new GraphRequest("CHECKPOINT_1",
                List.of(new TaskRequest("PATROL", "Patrol checkpoints", 1, null, json.createObjectNode())), actions, routes));
    }

    private static String checkpointEntry(int number, boolean dynamic) {
        return dynamic && number > MIN_CHECKPOINTS ? "HAS_CHECKPOINT_" + number : "CHECKPOINT_" + number;
    }

    private static void check(ObjectMapper json, List<GraphStepRequest> actions, List<GraphTransitionRequest> routes,
                              String code, String path, String onTrue, String onFalse, TerminalStatus terminal) {
        var params = json.createObjectNode();
        var expression = params.putObject("expression").put("path", path);
        if (path.startsWith("/outputs/")) expression.put("operator", "EQ").put("value", true);
        else expression.put("operator", "EXISTS");
        add(json, actions, StepType.CHECK_CONDITION, code, 30, params, json.createObjectNode());
        routes.add(new GraphTransitionRequest(code, onTrue, TransitionOutcome.SUCCESS,
                json.createObjectNode().put("path", "/result/value").put("operator", "EQ").put("value", true), 1, false, null));
        routes.add(new GraphTransitionRequest(code, onFalse, TransitionOutcome.SUCCESS, null, 2, true, terminal));
        failures(routes, code);
    }

    private static ObjectNode ref(ObjectMapper json, String path) { return EndpointGroupWorkflowSupport.reference(json, path); }
    private static void add(ObjectMapper json, List<GraphStepRequest> actions, StepType type, String code, int timeout,
                            JsonNode params, JsonNode mapping) {
        actions.add(new GraphStepRequest("PATROL", type, code, code, actions.size() + 1, null, params, mapping,
                timeout, 1, 0, json.createArrayNode(), 1, StepAuditLevel.FULL));
    }
    private static void success(List<GraphTransitionRequest> routes, String from, String to) {
        routes.add(new GraphTransitionRequest(from, to, TransitionOutcome.SUCCESS, null, 1, true,
                to == null ? TerminalStatus.SUCCEEDED : null));
    }
    private static void failures(List<GraphTransitionRequest> routes, String from) {
        for (var outcome : List.of(TransitionOutcome.FAILURE, TransitionOutcome.TIMEOUT))
            routes.add(new GraphTransitionRequest(from, null, outcome, null, 1, true, TerminalStatus.FAILED));
    }
}
