package com.mediassistrover.backend.mapper;

import com.mediassistrover.backend.entity.DetectionEvent;
import com.mediassistrover.backend.entity.RobotLocationHistory;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;

import static org.junit.jupiter.api.Assertions.*;

class CoordinateMappingTest {
    @Test void detectionCoordinatesIncludeZeroAndNegativeValuesButPreserveUnknowns() {
        var mapper = Mappers.getMapper(MonitoringMapper.class);
        var point = DetectionEvent.builder().xM(BigDecimal.ZERO).yM(new BigDecimal("-1.9662")).build();
        var response = mapper.toResponse(point);
        assertEquals(point.getXM(), response.xM());
        assertEquals(point.getYM(), response.yM());
        var empty = mapper.toResponse(new DetectionEvent());
        assertNull(empty.xM());
        assertNull(empty.yM());
    }

    @Test void locationHistoryIncludesBothCoordinates() {
        var point = RobotLocationHistory.builder().xM(new BigDecimal("1.9942")).yM(new BigDecimal("-2.6154")).build();
        var response = Mappers.getMapper(RobotMapper.class).toResponse(point);
        assertEquals(point.getXM(), response.xM());
        assertEquals(point.getYM(), response.yM());
    }
}
