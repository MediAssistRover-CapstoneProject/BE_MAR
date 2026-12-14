package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ConflictException;
import com.mediassistrover.backend.mqtt.*;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.validation.WorkflowInputValidator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.properties.hibernate.globally_quoted_identifiers=true",
        "spring.jpa.properties.hibernate.globally_quoted_identifiers_skip_column_definitions=true"})
@ContextConfiguration(classes = PatrolRoutePersistenceTest.Config.class)
class PatrolRoutePersistenceTest {
    @Configuration @EnableAutoConfiguration
    @EntityScan(basePackages = {"com.mediassistrover.backend.entity", "com.mediassistrover.backend.media"})
    @EnableJpaRepositories(basePackages = {"com.mediassistrover.backend.repository", "com.mediassistrover.backend.media"})
    static class Config {}

    @Autowired PatrolRouteRepository routes;
    @Autowired WorkflowRepository workflows;
    @Autowired AccountRepository accounts;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    final ObjectMapper json = new ObjectMapper();
    final Clock clock = Clock.fixed(Instant.parse("2026-12-04T11:16:08.604820800Z"), ZoneOffset.UTC);
    final UUID mapId = UUID.randomUUID();
    final UUID endpointId = UUID.randomUUID();

    ObjectNode inputs() {
        var inputs = json.createObjectNode().put("map_id", mapId.toString());
        var checkpoints = inputs.putArray("checkpoints");
        for (int i = 0; i < 3; i++) checkpoints.addObject().put("endpoint_id", endpointId.toString());
        return inputs;
    }

    @Test void routeInputsUseTheV5SchemaAndCurrentFacilityWithoutAnyRobot() {
        var definition = PatrolTemplateDefinition.graph(json, 11, PatrolTemplateDefinition.CODE).workflow();
        var workflow = Workflow.builder().inputSchemaJson(definition.inputSchemaJson()).defaultInputsJson(definition.defaultInputsJson()).build();
        var patrol = mock(PatrolWorkflowService.class, CALLS_REAL_METHODS);
        var maps = mock(FacilityMapRepository.class);
        var endpoints = mock(EndpointRepository.class);
        var groups = mock(EndpointGroupRepository.class);
        ReflectionTestUtils.setField(patrol, "inputValidator", new WorkflowInputValidator());
        ReflectionTestUtils.setField(patrol, "maps", maps);
        ReflectionTestUtils.setField(patrol, "endpoints", endpoints);
        ReflectionTestUtils.setField(patrol, "groups", groups);
        var map = FacilityMap.builder().mapId(mapId).status(MapStatus.ACTIVE).assetHash("a".repeat(64)).frameId("map").build();
        var endpoint = Endpoint.builder().endpointId(endpointId).map(map).active(true).accessible(true).yawRad(BigDecimal.ZERO).build();
        when(maps.findById(mapId)).thenReturn(Optional.of(map));
        when(endpoints.findById(endpointId)).thenReturn(Optional.of(endpoint));
        var valid = inputs();
        patrol.validateSavedRouteInputs(workflow, valid);
        assertEquals(1, valid.get("patrol_repeat_count").asInt());
        assertEquals(.35, valid.get("max_speed_mps").asDouble());
        var continuous = inputs().put("patrol_repeat_count", 0).put("max_speed_mps", .35);
        patrol.validateSavedRouteInputs(workflow, continuous);
        assertEquals(0, continuous.get("patrol_repeat_count").asInt());
        var mixed = inputs();
        ((ObjectNode)mixed.at("/checkpoints/0")).put("endpoint_group_id", UUID.randomUUID().toString());
        assertThrows(BusinessRuleException.class, () -> patrol.validateSavedRouteInputs(workflow, mixed));
        var missingGroup = inputs();
        ((ObjectNode)missingGroup.at("/checkpoints/0")).removeAll().put("endpoint_group_id", UUID.randomUUID().toString());
        assertThrows(BusinessRuleException.class, () -> patrol.validateSavedRouteInputs(workflow, missingGroup));
        assertThrows(BusinessRuleException.class, () -> patrol.validateSavedRouteInputs(workflow, inputs().put("navigation_session_id", UUID.randomUUID().toString())));
        patrol.validateSavedRouteInputs(workflow, inputs().put("max_speed_mps", .60));
        assertThrows(BusinessRuleException.class, () -> patrol.validateSavedRouteInputs(workflow, inputs().put("max_speed_mps", .61)));
        endpoint.setActive(false);
        assertThrows(BusinessRuleException.class, () -> patrol.validateSavedRouteInputs(workflow, inputs()));
    }

    @Test @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentSavesReplayOneCommittedRouteAndRejectKeyReuseWithChangedContent() throws Exception {
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        jdbc.execute("CREATE TABLE MqttRolloutControl (control_id INT PRIMARY KEY, mode VARCHAR(30), dispatch_halted BOOLEAN, revision BIGINT, updated_at TIMESTAMP, note VARCHAR(100))");
        jdbc.update("INSERT INTO MqttRolloutControl VALUES (1, 'MQTT_ONLY', FALSE, 0, CURRENT_TIMESTAMP, NULL)");
        var workflow = workflows.save(Workflow.builder().workflowCode(PatrolTemplateDefinition.CODE).workflowName("Patrol")
                .versionNo(1).schemaVersion(3).graphVersion(3).maxDurationSec(600).maxTotalVisits(10)
                .serviceType("PATROL").status(WorkflowStatus.PUBLISHED).acceptsNewJobs(true)
                .inputSchemaJson(json.createObjectNode())
                .inputUiJson(json.createObjectNode().set("patrol_template", json.createObjectNode().put("version",5)))
                .defaultInputsJson(json.createObjectNode())
                .outputMappingJson(json.createObjectNode()).requiredCapabilitiesJson(json.createArrayNode())
                .createdAt(clock.instant()).updatedAt(clock.instant()).build());
        var actor = AccountPrincipal.fromAccount(Account.builder().accountId(UUID.randomUUID()).role(Role.ADMIN).build());
        var patrol = mock(PatrolWorkflowService.class);
        var audit = mock(AuditService.class);
        var rollout = new MqttRolloutService(jdbc, mock(MqttProperties.class), clock);
        var service = new PatrolRouteService(routes, patrol, rollout, new MqttWire(), clock, accounts, audit);
        when(patrol.prepareRouteTemplate(any(), eq(actor), isNull())).thenReturn(workflow);
        var request = new PatrolRouteService.Create("Tuần tra sảnh", inputs().put("patrol_repeat_count", 0).put("max_speed_mps", .3));
        UUID key = UUID.randomUUID();
        var start = new CyclicBarrier(2);
        Callable<PatrolRouteService.Result> save = () -> {
            start.await(10, TimeUnit.SECONDS);
            return tx.execute(status -> service.create(request, key, actor, null));
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(save);
            var second = pool.submit(save);
            var created = first.get(15, TimeUnit.SECONDS);
            assertEquals(Instant.parse("2026-12-04T11:16:08.604820Z"), created.createdAt());
            assertEquals(created, second.get(15, TimeUnit.SECONDS));
            UUID id = created.routeId();
            var stored = tx.execute(status -> service.get(id));
            assertEquals(created, stored);
            assertEquals(request.inputs(), stored.inputs());
            assertEquals(workflow.getWorkflowId(), stored.workflowId());
            assertEquals(List.of(id), tx.execute(status -> service.list(PageRequest.of(0, 20)).map(PatrolRouteService.Result::routeId).getContent()));
            assertEquals(List.of(id), tx.execute(status -> service.listPublished(PageRequest.of(0, 20))
                    .map(PatrolRouteService.Result::routeId).getContent()));
            boolean matchesSaved = tx.execute(status -> service.matchesSavedRoute(workflow.getWorkflowId(), stored.inputs()));
            assertTrue(matchesSaved);
            var edited = ((ObjectNode) stored.inputs()).deepCopy().put("patrol_repeat_count", 1);
            boolean matchesEdited = tx.execute(status -> service.matchesSavedRoute(workflow.getWorkflowId(), edited));
            assertFalse(matchesEdited);
            var changed = new PatrolRouteService.Create(request.name(), inputs().put("patrol_repeat_count", 2));
            assertThrows(ConflictException.class, () -> tx.execute(status -> service.create(changed, key, actor, null)));
            var patch = new PatrolRouteService.Speed(.60, .30);
            var saved = tx.execute(status -> service.changeSpeed(id, patch, actor, null));
            assertEquals(.60, saved.inputs().path("max_speed_mps").asDouble());
            assertEquals(id, saved.routeId());
            assertEquals(request.inputs().get("checkpoints"), saved.inputs().get("checkpoints"));
            verify(patrol).validateSavedRouteInputs(any(Workflow.class), eq((ObjectNode) saved.inputs()));
            assertThrows(BusinessRuleException.class, () -> tx.execute(status ->
                    service.changeSpeed(id, new PatrolRouteService.Speed(.61, .60), actor, null)));
            assertEquals(saved, tx.execute(status -> service.get(id)));
            assertEquals(saved, tx.execute(status -> service.changeSpeed(id, patch, actor, null)));
            assertEquals(saved, tx.execute(status -> service.create(request, key, actor, null)));
            assertThrows(ConflictException.class, () -> tx.execute(status ->
                    service.changeSpeed(id, new PatrolRouteService.Speed(.20, .30), actor, null)));
            assertTrue(tx.execute(status -> service.matchesSavedRoute(workflow.getWorkflowId(), saved.inputs())).booleanValue());
            assertFalse(tx.execute(status -> service.matchesSavedRoute(workflow.getWorkflowId(), stored.inputs())).booleanValue());
            verify(audit).record(any(), eq("PATROL_ROUTE_SPEED_CHANGED"), eq("PatrolRoute"), eq(id), anyMap(), anyMap(), isNull());
        }
        verify(patrol, times(1)).prepareRouteTemplate(any(), eq(actor), isNull());
        verify(audit, times(1)).record(any(), eq("PATROL_ROUTE_CREATED"), eq("PatrolRoute"), any(), isNull(), anyMap(), isNull());
    }
}
