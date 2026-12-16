package com.mediassistrover.backend.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.config.S3Properties;
import com.mediassistrover.backend.controller.emergency.FallSnapshotController;
import com.mediassistrover.backend.entity.DetectionEvent;
import com.mediassistrover.backend.entity.EmergencyIncident;
import com.mediassistrover.backend.entity.Robot;
import com.mediassistrover.backend.enums.DetectionEventType;
import com.mediassistrover.backend.enums.Role;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.repository.DetectionEventRepository;
import com.mediassistrover.backend.repository.EmergencyIncidentRepository;
import com.mediassistrover.backend.scheduler.FallSnapshotCleanup;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.storage.S3ObjectStorageService;
import com.mediassistrover.backend.validation.DeviceResourceScopePolicy;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SosFallSnapshotTest {
    private final UUID robotId=UUID.randomUUID(), eventId=UUID.randomUUID(), incidentId=UUID.randomUUID();
    private final Instant time=Instant.parse("2026-12-16T14:34:10.220123Z");
    private final Clock clock=Clock.fixed(time.plusSeconds(1),ZoneOffset.UTC);
    private final DevicePrincipal pi=new DevicePrincipal(robotId,"pi",1,"device",time.plusSeconds(120));
    private final AccountPrincipal admin=mock(AccountPrincipal.class);
    private final EmergencyIncidentRepository incidents=mock(EmergencyIncidentRepository.class);
    private final DeviceResourceScopePolicy devices=mock(DeviceResourceScopePolicy.class);
    private final Robot robot=Robot.builder().robotId(robotId).build();
    private final DetectionEvent event=DetectionEvent.builder().detectionEventId(eventId).robot(robot)
            .eventType(DetectionEventType.SUSPECTED_FALL).receivedAt(time)
            .eventPayloadJson(new ObjectMapper().createObjectNode().put("source","CONTINUOUS_VISION_AI")
                    .put("detected_at",time.toString()).put("event_id",eventId.toString())).build();
    private final EmergencyIncident incident=EmergencyIncident.builder().incidentId(incidentId).robot(robot)
            .incidentType(EmergencyIncident.SUSPECTED_FALL_TYPE).detectionEvent(event).build();
    private final String key=FallSnapshotService.key(robotId,eventId);
    private S3ObjectStorageService storage;
    private FallSnapshotService service;
    private byte[] jpeg;

    private static byte[] frame(int size) throws Exception {
        var out=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(size,size,BufferedImage.TYPE_INT_RGB),"jpg",out);
        return out.toByteArray();
    }

    @BeforeEach void init() throws Exception {
        var config=new S3Properties();
        config.setEnabled(false);
        config.setBucket("offline");
        storage=new S3ObjectStorageService(null,config);
        when(devices.requireCurrentDevice(pi)).thenReturn(robot);
        when(incidents.findByDetectionEventDetectionEventId(eventId)).thenReturn(Optional.of(incident));
        when(incidents.lockByRobotAndDetection(robotId,eventId)).thenReturn(Optional.of(incident));
        when(incidents.findById(incidentId)).thenReturn(Optional.of(incident));
        when(admin.role()).thenReturn(Role.ADMIN);
        service=new FallSnapshotService(devices,mock(StaffOperationalScopePolicy.class),incidents,storage,
                new TransactionTemplate(mock(PlatformTransactionManager.class)),clock);
        jpeg=frame(32);
    }
    @AfterEach void clear(){SecurityContextHolder.clearContext();}

    @ParameterizedTest @ValueSource(strings={"CONTINUOUS_VISION_AI","PATROL_VISION_AI"})
    void uploadAndFetch(String source) throws Exception {
        ((com.fasterxml.jackson.databind.node.ObjectNode)event.getEventPayloadJson()).put("source",source);
        var mvc=MockMvcBuilders.standaloneSetup(new FallSnapshotController(service))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler(clock)).build();
        var path="/api/v1/pi/fall-events/"+eventId+"/snapshot";
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(pi,null,pi.authorities()));
        for(int i=0;i<2;i++){
            mvc.perform(put(path).contentType("image/jpeg").header("X-Fall-Captured-At","2026-12-16T14:34:10.220123+00:00")
                    .content(jpeg)).andExpect(status().isNoContent());
        }
        verify(incidents,times(1)).advanceLocationVersion(incidentId);
        assertFalse(storage.isPublicKey(key));
        assertEquals("/api/v1/emergency-incidents/"+incidentId+"/snapshot",event.getEvidenceRef());
        mvc.perform(put(path).contentType("image/jpeg").header("X-Fall-Captured-At",time.toString())
                .content(new byte[262145])).andExpect(status().isPayloadTooLarge());
        mvc.perform(put(path).contentType("text/plain").content(jpeg)).andExpect(status().isUnsupportedMediaType());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(admin,null,List.of()));
        mvc.perform(get(event.getEvidenceRef())).andExpect(status().isOk()).andExpect(content().contentType("image/jpeg"))
                .andExpect(header().string("Cache-Control",org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(content().bytes(jpeg));
    }

    @Test void otherDeviceStaffAndWrongEventDenied(){
        when(devices.requireCurrentDevice(pi)).thenReturn(Robot.builder().robotId(UUID.randomUUID()).build());
        assertThrows(ResourceNotFoundException.class,()->service.attach(pi,eventId,time,jpeg));
        when(devices.requireCurrentDevice(pi)).thenReturn(robot);
        assertThrows(ConflictException.class,()->service.attach(pi,eventId,time.plusMillis(1),jpeg));
        assertThrows(ResourceNotFoundException.class,()->service.read(admin,incidentId));
        service.attach(pi,eventId,time,jpeg);
        when(admin.role()).thenReturn(Role.STAFF);
        assertThrows(AccessDeniedException.class,()->service.read(admin,incidentId));
        when(admin.role()).thenReturn(Role.ADMIN);
        incident.setIncidentType(EmergencyIncident.SOS_TYPE);
        assertThrows(ResourceNotFoundException.class,()->service.read(admin,incidentId));
        assertThrows(ResourceNotFoundException.class,()->service.attach(pi,eventId,time,jpeg));
    }

    @Test void invalidConflictingAndExpiredPhotos() throws Exception {
        assertThrows(BusinessRuleException.class,()->service.attach(pi,eventId,time,new byte[]{1,2,3}));
        assertThrows(BusinessRuleException.class,()->service.attach(pi,eventId,time,frame(2000)));
        assertNull(event.getEvidenceRef());
        service.attach(pi,eventId,time,jpeg);
        assertThrows(ConflictException.class,()->service.attach(pi,eventId,time,frame(31)));
        assertArrayEquals(jpeg,service.read(admin,incidentId));
        event.setReceivedAt(time.minus(Duration.ofDays(7)));
        assertThrows(ResourceNotFoundException.class,()->service.read(admin,incidentId));
    }

    @Test void expiredCleanupOnlyRemovesPrivatePhoto(){
        service.attach(pi,eventId,time,jpeg);
        var events=mock(DetectionEventRepository.class);
        var expired=mock(DetectionEventRepository.ExpiredSnapshot.class);
        when(expired.getEventId()).thenReturn(eventId);
        when(expired.getRobotId()).thenReturn(robotId);
        when(expired.getEvidenceRef()).thenReturn(event.getEvidenceRef());
        when(events.expiredFallSnapshots(any(),any())).thenReturn(List.of(expired));
        var cleanup=new FallSnapshotCleanup(events,storage,clock);
        cleanup.run();
        cleanup.run();
        verify(events,times(2)).clearExpiredSnapshot(eventId,event.getEvidenceRef());
        assertThrows(ResourceNotFoundException.class,()->storage.get(key,262144));
    }
}
