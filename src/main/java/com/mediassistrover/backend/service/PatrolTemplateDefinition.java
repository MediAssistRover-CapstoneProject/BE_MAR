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
    static final int MIN_CHECKPOINTS = 3;
    static final int MAX_CHECKPOINTS = 11;
    static final String V4_CODE = "WF_PATROL_TEMPLATE_V4";
    static final String CODE = "WF_PATROL_TEMPLATE_V5";
    static final String SHORT_OBSERVATION_CAPABILITY = "patrol-fall-short-v1";
    static final String CONTINUOUS_FALL_CAPABILITY = "continuous-fall-v1";
    private PatrolTemplateDefinition() { }

    static String code(int count, int version) {
        requireCount(count);
        return switch (version) {
            case 4 -> V4_CODE;
            case 5 -> CODE;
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
        if (version < 1 || version > VERSION || version >= 4 && count != MAX_CHECKPOINTS)
            throw new BusinessRuleException("Unsupported patrol template version or checkpoint limit");
        boolean dynamic = version >= 4;
        boolean observeAtCheckpoint = version < 5;
        List<GraphStepRequest> actions = new ArrayList<>();
        List<GraphTransitionRequest> routes = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            int number = index + 1;
            String branch = checkpointEntry(number, dynamic);
            String choose = "CHECKPOINT_" + number, direct = "MOVE_" + number, group = "GROUP_" + number;
            String sense = "SENSE_" + number;
            String path = "/inputs/checkpoints/" + index;
            String next = number == count ? null : checkpointEntry(number + 1, dynamic);
            String afterArrival = observeAtCheckpoint ? sense : next;
            if (!branch.equals(choose)) {
                var present = json.createObjectNode();
                present.putObject("expression").put("path", path).put("operator", "EXISTS");
                add(json, actions, StepType.CHECK_CONDITION, branch, 30, present, json.createObjectNode());
                var hasCheckpoint = json.createObjectNode().put("path", "/result/value").put("operator", "EQ").put("value", true);
                routes.add(new GraphTransitionRequest(branch, choose, TransitionOutcome.SUCCESS, hasCheckpoint, 1, false, null));
                routes.add(new GraphTransitionRequest(branch, null, TransitionOutcome.SUCCESS, null, 2, true, TerminalStatus.SUCCEEDED));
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
            success(routes, direct, afterArrival); failures(routes, direct);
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
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("map_id").add("checkpoints");
        var properties = schema.putObject("properties");
        properties.putObject("map_id").put("type", "string").put("format", "uuid");
        properties.putObject("navigation_session_id").put("type", "string").put("format", "uuid");
        properties.putObject("patrol_repeat_count").put("type", "integer").put("minimum", 0).put("maximum", 1000);
        properties.putObject("max_speed_mps").put("type", "number").put("minimum", .05).put("maximum", .35);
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
        var defaults = json.createObjectNode().put("patrol_repeat_count", 1).put("max_speed_mps", .25);
        int duration = actions.stream().mapToInt(action -> action.timeoutSec() * action.maxVisits()).sum() + 300;
        var workflow = new WorkflowUpsertRequest(code, 1, dynamic ? "Tuần tra linh hoạt" : "Tuần tra " + count + " điểm", "PATROL",
                !observeAtCheckpoint ? "Patrol with 3..11 destinations and continuous fall monitoring"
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
