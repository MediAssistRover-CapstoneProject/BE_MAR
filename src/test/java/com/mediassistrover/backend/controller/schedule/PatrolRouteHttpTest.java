package com.mediassistrover.backend.controller.schedule;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.service.PatrolRouteService;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PatrolRouteHttpTest {
    @Test void savesAndReadsNamedRoutesUsingTheFrontendContract() throws Exception {
        var service = mock(PatrolRouteService.class);
        var json = new ObjectMapper().findAndRegisterModules();
        var mvc = MockMvcBuilders.standaloneSetup(new PatrolRouteController(service))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json)).build();
        UUID id = UUID.randomUUID(), key = UUID.randomUUID(), workflow = UUID.randomUUID();
        var inputs = json.createObjectNode().put("map_id", UUID.randomUUID().toString()).put("patrol_repeat_count", 0).put("max_speed_mps", .25);
        var checkpoints = inputs.putArray("checkpoints");
        checkpoints.addObject().put("endpoint_id", UUID.randomUUID().toString());
        checkpoints.addObject().put("endpoint_group_id", UUID.randomUUID().toString());
        checkpoints.addObject().put("endpoint_id", UUID.randomUUID().toString());
        var request = new PatrolRouteService.Create("Tuần tra sảnh", inputs);
        var response = new PatrolRouteService.Result(id, request.name(), workflow, inputs, Instant.now());
        when(service.create(eq(request), eq(key), isNull(), any())).thenReturn(response);
        when(service.get(id)).thenReturn(response);
        when(service.list(any())).thenAnswer(call -> new PageImpl<>(List.of(response), call.getArgument(0), 1));
        when(service.listPublished(any())).thenAnswer(call -> new PageImpl<>(List.of(response), call.getArgument(0), 1));
        String path = "/api/v1/admin/patrol-routes";
        mvc.perform(post(path).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(request)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.routeId").value(id.toString()))
                .andExpect(jsonPath("$.inputs.checkpoints[1].endpoint_group_id").value(inputs.at("/checkpoints/1/endpoint_group_id").asText()));
        mvc.perform(get(path).param("size", "100")).andExpect(status().isOk()).andExpect(jsonPath("$.content[0].name").value(request.name()))
                .andExpect(jsonPath("$.last").value(true));
        mvc.perform(get(path + "/" + id)).andExpect(status().isOk()).andExpect(jsonPath("$.workflowId").value(workflow.toString()));
        mvc.perform(get("/api/v1/patrol-routes/published").param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].routeId").value(id.toString()))
                .andExpect(jsonPath("$.content[0].inputs.patrol_repeat_count").value(0))
                .andExpect(jsonPath("$.content[0].inputs.checkpoints[1].endpoint_group_id")
                        .value(inputs.at("/checkpoints/1/endpoint_group_id").asText()));
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\" \",\"inputs\":{}}")).andExpect(status().isBadRequest());
        mvc.perform(post(path).header("Idempotency-Key", "invalid").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(request)))
                .andExpect(status().isBadRequest());
        verify(service, times(1)).create(any(), any(), any(), any());
        for (double requested : List.of(.05, .45, .60)) {
            var speed = new PatrolRouteService.Speed(requested, .25);
            when(service.changeSpeed(eq(id), eq(speed), any(), any())).thenReturn(new PatrolRouteService.Result(
                    id, request.name(), workflow, inputs.deepCopy().put("max_speed_mps", requested), response.createdAt()));
            mvc.perform(patch(path + "/" + id + "/speed").contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsBytes(speed))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.inputs.max_speed_mps").value(requested));
        }
        for (String invalid : List.of("{}", "{\"maxSpeedMps\":0.04}", "{\"maxSpeedMps\":0.61}",
                "{\"maxSpeedMps\":0.45,\"expectedMaxSpeedMps\":0.61}")) {
            mvc.perform(patch(path + "/" + id + "/speed").contentType(MediaType.APPLICATION_JSON)
                    .content(invalid)).andExpect(status().isBadRequest());
        }
        verify(service, times(3)).changeSpeed(any(), any(), any(), any());
    }
}
