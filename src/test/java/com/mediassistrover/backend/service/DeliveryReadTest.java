package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.mapper.RequestJobMapper;
import com.mediassistrover.backend.repository.DeliveryItemRepository;
import com.mediassistrover.backend.repository.DeliveryRequestRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.service.impl.DeliveryServiceImpl;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeliveryReadTest {
    @Mock DeliveryRequestRepository deliveries;
    @Mock DeliveryItemRepository items;
    @Mock StaffOperationalScopePolicy scope;
    @Spy RequestJobMapper mapper = Mappers.getMapper(RequestJobMapper.class);
    @InjectMocks DeliveryServiceImpl service;

    private final AccountPrincipal actor = AccountPrincipal.fromAccount(Account.builder()
            .accountId(UUID.randomUUID()).role(Role.STAFF).status(AccountStatus.ACTIVE).build());
    private final UUID id = UUID.randomUUID();
    private final ServiceRequest request = ServiceRequest.builder().serviceRequestId(id)
            .requestType(ServiceRequestType.DELIVERY).status(ServiceRequestStatus.FAILED).build();
    private final DeliveryRequest delivery = DeliveryRequest.builder().serviceRequestId(id).serviceRequest(request)
            .sosHandoverJobId(UUID.randomUUID()).sosArrivedAt(Instant.EPOCH)
            .sosHandoverEndpoint(Endpoint.builder().endpointId(UUID.randomUUID()).build()).build();

    @Test void scopedDetailAndListExposeRecoveryWithoutChangingDeliveryOrRevealingSosIdentities() {
        delivery.setSosRecoveredAt(Instant.EPOCH.plusSeconds(30));
        delivery.setSosRecoveredBy(Account.builder().accountId(UUID.randomUUID()).build());
        when(deliveries.findById(id)).thenReturn(Optional.of(delivery));
        var detail = service.get(id, actor);
        verify(scope).requireServiceRequestAccess(request, actor);
        assertEquals(ServiceRequestStatus.FAILED, detail.request().status());
        assertNull(detail.deliveredAt());
        assertNull(detail.receiverAccountId());
        var json = new ObjectMapper().findAndRegisterModules().valueToTree(detail);
        assertEquals("RECOVERED_AT_SOS", json.path("handoverStatus").asText());
        assertFalse(json.toString().contains(delivery.getSosRecoveredBy().getAccountId().toString()));
        assertFalse(json.toString().contains(delivery.getSosHandoverEndpoint().getEndpointId().toString()));
        assertFalse(json.toString().contains(delivery.getSosHandoverJobId().toString()));

        var otherId = UUID.randomUUID();
        var other = DeliveryRequest.builder().serviceRequestId(otherId)
                .serviceRequest(ServiceRequest.builder().serviceRequestId(otherId).build()).build();
        when(deliveries.search(eq(ServiceRequestStatus.FAILED),isNull(),isNull(),isNull(),isNull(),isNull(),isNull(),
                isNull(),isNull(),any())).thenReturn(new PageImpl<>(List.of(delivery, other)));
        when(scope.canAccessServiceRequest(request, actor)).thenReturn(true);
        when(scope.canAccessServiceRequest(other.getServiceRequest(), actor)).thenReturn(false);
        var page = service.list(ServiceRequestStatus.FAILED,null,null,null,null,null,null,null,null,actor,PageRequest.of(0,10));
        assertEquals(List.of(detail), page.getContent());
        verify(items, never()).findByDeliveryRequestServiceRequestIdOrderByItemCodeAsc(other.getServiceRequestId());
    }

    @Test void arrivalAloneAndIncompleteCustodyEvidenceDoNotReportRecovery() {
        when(deliveries.findById(id)).thenReturn(Optional.of(delivery));
        assertNull(service.get(id, actor).handoverStatus());
        delivery.setSosRecoveredAt(Instant.EPOCH.plusSeconds(30));
        assertNull(service.get(id, actor).handoverStatus());
        delivery.setSosRecoveredBy(Account.builder().accountId(UUID.randomUUID()).build());
        delivery.setSosHandoverJobId(null);
        assertNull(service.get(id, actor).handoverStatus());
    }

    @Test void inaccessibleRequestIsRejectedBeforeReadingItems() {
        when(deliveries.findById(id)).thenReturn(Optional.of(delivery));
        doThrow(new AccessDeniedException("Out of scope")).when(scope).requireServiceRequestAccess(request, actor);
        assertThrows(AccessDeniedException.class, () -> service.get(id, actor));
        verifyNoInteractions(items);
    }
}
