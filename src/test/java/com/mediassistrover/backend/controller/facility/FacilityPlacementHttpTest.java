package com.mediassistrover.backend.controller.facility;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.Role;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.GlobalExceptionHandler;
import com.mediassistrover.backend.mapper.FacilityMapper;
import com.mediassistrover.backend.mapping.MapBundleService;
import com.mediassistrover.backend.mapping.SosRouteGrid.Point;
import com.mediassistrover.backend.repository.EndpointRepository;
import com.mediassistrover.backend.repository.ZoneRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.impl.FacilityServiceImpl;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.*;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class FacilityPlacementHttpTest {
    @Mock MapBundleService floor;
    @Mock ZoneRepository zones;
    @Mock EndpointRepository endpoints;
    @Mock FacilityMapper mapper;
    @InjectMocks FacilityServiceImpl catalog;
    final UUID mapId = UUID.randomUUID(), recordId = UUID.randomUUID();
    MockMvc mvc;

    @BeforeEach void setup() {
        var actor = AccountPrincipal.fromAccount(Account.builder().accountId(UUID.randomUUID()).role(Role.ADMIN).build());
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(actor, null, "ROLE_ADMIN"));
        mvc = MockMvcBuilders.standaloneSetup(new FacilityController(catalog, null))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler(Clock.systemUTC())).build();
    }

    @AfterEach void clearPrincipal() { SecurityContextHolder.clearContext(); }

    @Test void endpointOutsideFloorCannotBeCreatedOrMovedByDirectRequest() throws Exception {
        var map = FacilityMap.builder().mapId(mapId).build();
        when(endpoints.findById(recordId)).thenReturn(Optional.of(Endpoint.builder().map(map).endpointCode("P").build()));
        doThrow(new BusinessRuleException("Outside floor")).when(floor).requireEndpointOnFloor(mapId, BigDecimal.ONE, BigDecimal.TEN);
        rejectBothWrites("endpoints", """
                {"mapId":"%s","endpointCode":"P","endpointName":"Point","endpointType":"WAYPOINT","xM":1,"yM":10,"yawRad":0}
                """.formatted(mapId));
        verify(endpoints, never()).save(any());
        verifyNoInteractions(mapper);
    }

    @Test void zoneOutsideFloorCannotBeCreatedOrReshapedByDirectRequest() throws Exception {
        when(zones.findById(recordId)).thenReturn(Optional.of(new Zone()));
        doThrow(new BusinessRuleException("Outside floor")).when(floor).requireZoneOnFloor(mapId,
                List.of(new Point(1,1), new Point(3,1), new Point(2,3)));
        rejectBothWrites("zones", """
                {"mapId":"%s","zoneCode":"Z","zoneName":"Zone","zoneType":"NO_STOP","polygonJson":{"points":[[1,1],[3,1],[2,3]]}}
                """.formatted(mapId));
        verify(zones, never()).save(any());
        verifyNoInteractions(mapper);
    }

    private void rejectBothWrites(String resource, String json) throws Exception {
        String path = "/api/v1/" + resource;
        for (var request : List.of(post(path), put(path + "/" + recordId))) {
            mvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(json))
                    .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.message").value("Outside floor"));
        }
    }
}
