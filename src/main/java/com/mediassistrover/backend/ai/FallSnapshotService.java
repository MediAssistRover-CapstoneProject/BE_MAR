package com.mediassistrover.backend.ai;

import com.mediassistrover.backend.entity.DetectionEvent;
import com.mediassistrover.backend.entity.EmergencyIncident;
import com.mediassistrover.backend.enums.DetectionEventType;
import com.mediassistrover.backend.enums.Role;
import com.mediassistrover.backend.exception.BusinessRuleException;
import com.mediassistrover.backend.exception.ConflictException;
import com.mediassistrover.backend.exception.FileTooLargeException;
import com.mediassistrover.backend.exception.ResourceNotFoundException;
import com.mediassistrover.backend.repository.EmergencyIncidentRepository;
import com.mediassistrover.backend.security.AccountPrincipal;
import com.mediassistrover.backend.security.DevicePrincipal;
import com.mediassistrover.backend.storage.S3ObjectStorageService;
import com.mediassistrover.backend.validation.DeviceResourceScopePolicy;
import com.mediassistrover.backend.validation.StaffOperationalScopePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

/** One immutable camera frame per reported fall. No change to alert dispatch or live confirmation. */
@Service
@RequiredArgsConstructor
public class FallSnapshotService {
    public static final int MAX_BYTES = 256 * 1024;
    public static final Duration RETENTION = Duration.ofDays(7);
    private static final Set<String> SOURCES = Set.of("CONTINUOUS_VISION_AI", "PATROL_VISION_AI");
    private final DeviceResourceScopePolicy devices;
    private final StaffOperationalScopePolicy staff;
    private final EmergencyIncidentRepository incidents;
    private final S3ObjectStorageService storage;
    private final TransactionTemplate tx;
    private final Clock clock;

    public void attach(DevicePrincipal device, UUID eventId, Instant capturedAt, byte[] jpeg) {
        if (jpeg.length > MAX_BYTES) throw new FileTooLargeException("Fall snapshot exceeds 256 KiB");
        var robot = devices.requireCurrentDevice(device);
        UUID robotId = robot.getRobotId();
        // Authorize before decoding. Never hold a DB lock or connection while waiting for S3.
        UUID incidentId = tx.execute(status -> {
            var incident = incidents.findByDetectionEventDetectionEventId(eventId).orElseThrow(FallSnapshotService::missing);
            checkUpload(incident, robotId, eventId, capturedAt);
            return incident.getIncidentId();
        });
        validateJpeg(jpeg);
        storage.putIfAbsent(key(robotId, eventId), jpeg, MediaType.IMAGE_JPEG_VALUE, sha256(jpeg), false);

        // Serialize only the short metadata update with late RGB-D location refinements.
        tx.executeWithoutResult(status -> {
            var incident = incidents.lockByRobotAndDetection(robotId, eventId).orElseThrow(FallSnapshotService::missing);
            if (!incident.getIncidentId().equals(incidentId)) throw missing();
            var source = checkUpload(incident, robotId, eventId, capturedAt);
            if (source.getEvidenceRef() == null) {
                source.setEvidenceRef(path(incidentId));
                incidents.advanceLocationVersion(incidentId);
            }
        });
    }

    public byte[] read(AccountPrincipal actor, UUID incidentId) {
        if (actor == null || actor.role() != Role.ADMIN)
            throw new AccessDeniedException("Administrator access is required");
        String key = tx.execute(status -> {
            var incident = incidents.findById(incidentId).orElseThrow(FallSnapshotService::missing);
            staff.requireIncidentAccess(incident, actor);
            var source = requireSource(incident);
            if (!path(incidentId).equals(source.getEvidenceRef())) throw missing();
            return key(source.getRobot().getRobotId(), source.getDetectionEventId());
        });
        return storage.get(key, MAX_BYTES);
    }

    private DetectionEvent checkUpload(EmergencyIncident incident, UUID robotId, UUID eventId, Instant capturedAt) {
        var source = requireSource(incident);
        if (!robotId.equals(source.getRobot().getRobotId()) || !eventId.equals(source.getDetectionEventId()))
            throw missing();
        // Both fall producers stored the original Instant in JSON before the SQL column rounded it.
        if (!capturedAt.toString().equals(source.getEventPayloadJson().path("detected_at").asText()))
            throw new ConflictException("Snapshot time does not match the detection frame");
        if (source.getEvidenceRef() != null && !path(incident.getIncidentId()).equals(source.getEvidenceRef()))
            throw new ConflictException("Fall event already has other evidence");
        if (source.getEvidenceRef() == null && source.getReceivedAt().isBefore(clock.instant().minusSeconds(60)))
            throw new BusinessRuleException("Fall snapshot upload window expired");
        return source;
    }

    private DetectionEvent requireSource(EmergencyIncident incident) {
        var source = incident.getDetectionEvent();
        if (incident.getArchivedAt() != null || !incident.isSuspectedFall() || source == null
                || source.getEventType() != DetectionEventType.SUSPECTED_FALL
                || incident.getRobot() == null || source.getRobot() == null
                || !incident.getRobot().getRobotId().equals(source.getRobot().getRobotId())
                || source.getEventPayloadJson() == null
                || !SOURCES.contains(source.getEventPayloadJson().path("source").asText())
                || !source.getDetectionEventId().toString().equals(source.getEventPayloadJson().path("event_id").asText())
                || !source.getReceivedAt().isAfter(clock.instant().minus(RETENTION))) throw missing();
        return source;
    }

    private static String path(UUID incidentId) {
        return "/api/v1/emergency-incidents/" + incidentId + "/snapshot";
    }

    public static String key(UUID robotId, UUID eventId) {
        return "documents/fall-evidence/" + robotId + "/" + eventId + ".jpg";
    }

    private static ResourceNotFoundException missing() {
        return new ResourceNotFoundException("Fall snapshot not found");
    }

    private static String sha256(byte[] jpeg) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jpeg));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void validateJpeg(byte[] bytes) {
        if (bytes.length < 4 || bytes[0] != (byte) 0xff || bytes[1] != (byte) 0xd8
                || bytes[bytes.length - 2] != (byte) 0xff || bytes[bytes.length - 1] != (byte) 0xd9)
            throw new BusinessRuleException("Invalid JPEG frame");
        var reader = ImageIO.getImageReadersByFormatName("jpeg").next();
        // Memory-only decoding. Limit dimensions before allocating an image even for a small payload.
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(input, true, true);
            int width = reader.getWidth(0), height = reader.getHeight(0);
            if (width < 1 || height < 1 || width > 1920 || height > 1920 || (long) width * height > 1920 * 1080)
                throw new BusinessRuleException("Invalid fall snapshot dimensions");
            reader.read(0);
        } catch (IOException | IllegalArgumentException ex) {
            throw new BusinessRuleException("Invalid JPEG frame");
        } finally {
            reader.dispose();
        }
    }
}
