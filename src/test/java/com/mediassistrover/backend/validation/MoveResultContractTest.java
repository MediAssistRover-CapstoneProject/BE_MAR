package com.mediassistrover.backend.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.enums.StepType;
import com.mediassistrover.backend.exception.BusinessRuleException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MoveResultContractTest {
    private final ObjectMapper json = new ObjectMapper();
    private final StepResultContractValidator validator = new StepResultContractValidator();
    private final ObjectNode input = json.createObjectNode()
            .put("endpoint_id", "70b96c6a-f08d-4460-8e2a-c0a06255232f");
    private static final double XY = 0.15;
    private static final double YAW = Math.toRadians(13);

    private void validate(double position, double angle) throws Exception {
        // Decode the wire values through Jackson as the MQTT consumer does.
        var result = json.readTree("""
                {"reached":true,"endpoint_id":"%s","action_status":4,
                 "last_feedback_pose":null,"distance_remaining_m":null,
                 "endpoint_group_id":null,"attempts":[],
                 "position_error_m":%s,"yaw_error_rad":%s}
                """.formatted(input.path("endpoint_id").textValue(), position, angle));
        validator.validate(3, 3, StepType.MOVE, input, result);
    }

    @Test void acceptsTheExactPiLimitsAndValuesJustInside() throws Exception {
        validate(XY, YAW);
        validate(Math.nextDown(XY), Math.nextDown(YAW));
        validate(0, 0);
    }

    @Test void rejectsAnyPositionAboveFifteenCentimetres() {
        var error = assertThrows(BusinessRuleException.class, () -> validate(Math.nextUp(XY), 0));
        assertTrue(error.getMessage().contains("position_error_m"));
    }

    @Test void rejectsAnyHeadingAboveThirteenDegrees() {
        var error = assertThrows(BusinessRuleException.class, () -> validate(0, Math.nextUp(YAW)));
        assertTrue(error.getMessage().contains("yaw_error_rad"));
    }

    @Test void requiresAbsoluteErrors() {
        assertThrows(BusinessRuleException.class, () -> validate(-1e-9, 0));
        assertThrows(BusinessRuleException.class, () -> validate(0, -1e-9));
    }
}
