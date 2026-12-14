package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.Step;
import com.mediassistrover.backend.entity.Workflow;
import com.mediassistrover.backend.enums.StepType;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.validation.StepInputContractValidator;
import com.mediassistrover.backend.validation.WorkflowJsonValidator;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NavigationMoveSpeedTest {
    private final ObjectMapper json = new ObjectMapper();
    private final NavigationRouteWorkflowFactory routes = new NavigationRouteWorkflowFactory(json);
    private final StepInputContractValidator validator = new StepInputContractValidator(new WorkflowJsonValidator());

    @Test void speedsAreBoundToEveryStepAndDefineTheRouteIdentity() {
        var route = routes.build(3, .60, .50);
        assertEquals(3, route.graph().steps().size());
        assertNotEquals(route.workflow().workflowCode(), routes.build(3, .60, .51).workflow().workflowCode());
        assertEquals(routes.build(3, .60).workflow().workflowCode(), routes.build(3, .60, .80).workflow().workflowCode());
        for (var action : route.graph().steps()) {
            assertEquals(.60, action.paramsJson().path("max_speed_mps").asDouble());
            assertEquals(.50, action.paramsJson().path("max_angular_speed_rps").asDouble());
            var step = Step.builder().stepType(StepType.MOVE).stepCode(action.stepCode())
                    .timeoutSec(action.timeoutSec()).workflow(Workflow.builder().schemaVersion(3).build())
                    .paramsJson(action.paramsJson()).inputMappingJson(action.inputMappingJson()).build();
            validator.validateTemplate(step);
            ObjectNode resolved = action.paramsJson().deepCopy();
            resolved.put("map_id", UUID.randomUUID().toString()).put("endpoint_id", UUID.randomUUID().toString());
            validator.validateResolved(step, resolved);
            validator.validateMqttParams(step, resolved);
            resolved.remove("max_angular_speed_rps");
            validator.validateMqttParams(step, resolved);
            for (double value : new double[] { .10, .80 })
                validator.validateMqttParams(step, resolved.put("max_angular_speed_rps", value));
            for (double value : new double[] { .09, .81, Double.NaN })
                assertThrows(BusinessRuleException.class, () -> validator.validateMqttParams(step, resolved.put("max_angular_speed_rps", value)));
            resolved.put("max_angular_speed_rps", .80);
            assertThrows(BusinessRuleException.class, () -> validator.validateMqttParams(step, resolved.put("max_speed_mps", .61)));
        }
        for (double value : new double[]{ .09, .81, Double.POSITIVE_INFINITY })
            assertThrows(BusinessRuleException.class, () -> routes.build(1, .60, value));
        for (double value : new double[]{ .04, .61, Double.NaN })
            assertThrows(BusinessRuleException.class, () -> routes.build(1, value, .8));
    }

    @Test void onlyTheTwoGeneratedContinuousTemplatesAcceptTheNewLimitWithoutMutatingPublishedData() {
        for (int version : new int[]{ 4, 5, 6 }) {
            var code = PatrolTemplateDefinition.code(11, version);
            var current = PatrolTemplateDefinition.graph(json, 11, code, version).workflow();
            ObjectNode legacy = current.inputSchemaJson().deepCopy();
            ((ObjectNode) legacy.at("/properties/max_speed_mps")).put("maximum", .35);
            var workflow = Workflow.builder().workflowCode(code).serviceType("PATROL").inputUiJson(current.inputUiJson())
                    .schemaVersion(3).graphVersion(3).versionNo(1).inputSchemaJson(legacy).build();
            assertEquals(current.inputSchemaJson(), PatrolWorkflowService.runtimeInputSchema(workflow));
            assertEquals(.35, workflow.getInputSchemaJson().at("/properties/max_speed_mps/maximum").asDouble());
            ((ObjectNode) legacy.at("/properties/max_speed_mps")).put("maximum", .25);
            assertSame(legacy, PatrolWorkflowService.runtimeInputSchema(workflow));
        }
    }

    @Test void legacyPatrolDefaultIsUpgradedWithoutChangingSignedJson() {
        for (int version : new int[] {5,6}) {
            var code = PatrolTemplateDefinition.code(11, version);
            var current = PatrolTemplateDefinition.graph(json, 11, code, version).workflow();
            var legacy = json.createObjectNode().put("patrol_repeat_count", 1).put("max_speed_mps", .25);
            var workflow = Workflow.builder().workflowCode(code).serviceType("PATROL").inputUiJson(current.inputUiJson())
                    .schemaVersion(3).graphVersion(3).versionNo(1).defaultInputsJson(legacy).build();
            assertEquals(.35, PatrolWorkflowService.runtimeDefaults(workflow).path("max_speed_mps").asDouble());
            assertEquals(.25, workflow.getDefaultInputsJson().path("max_speed_mps").asDouble());
            legacy.put("max_speed_mps", .20);
            assertSame(legacy, PatrolWorkflowService.runtimeDefaults(workflow));
        }
    }

    @Test void voiceInvitationRetainsTheDefaultAndAcceptsTheNewMaximum() throws Exception {
        try (var stream = getClass().getResourceAsStream("/static/voice-navigation-workflow.json")) {
            var workflow = json.readTree(stream).get("workflow");
            assertEquals(VoiceNavigationService.DEFAULT_SPEED_MPS, workflow.at("/defaultInputsJson/max_speed_mps").asDouble());
            assertEquals(.60, workflow.at("/inputSchemaJson/properties/max_speed_mps/maximum").asDouble());
        }
    }
}
