package com.mediassistrover.backend.service;

import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.repository.*;
import lombok.RequiredArgsConstructor;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Live answers only. Staff names, shift status and rooms must never come from a PDF or LLM. */
@Service @RequiredArgsConstructor @Transactional(readOnly = true)
public class StaffVoiceQueryService {
    private final StaffProfileRepository profiles;
    private final StaffDutyService duty;
    private final FacilityMapRepository maps;
    private final EndpointRepository endpoints;
    private final NavigationSessionService sessions;
    private final Clock clock;

    public enum StaffIntent { LOCATION, NAVIGATE, EXISTENCE, DUTY, ROSTER, ROOM_ROSTER, COUNT, DIRECTORY_LIST, DUTY_POLICY }
    public enum StaffType { STAFF, DOCTOR }
    public record Query(@NotBlank @Size(max = 300) String question, UUID mapId,
                        @Size(max = 160) String staffName, StaffIntent staffIntent, StaffType staffType, UUID roomId) {
        public Query(String question, UUID mapId, String staffName, StaffIntent staffIntent) {
            this(question, mapId, staffName, staffIntent, null, null);
        }
    }
    public record Answer(boolean recognized, String code, String answer, Instant checkedAt,
                         UUID endpointId, String destinationLabel, String staffName) {
        public Answer(boolean recognized, String code, String answer, Instant checkedAt) {
            this(recognized, code, answer, checkedAt, null, null, null);
        }
    }
    private static final Pattern NAME = Pattern.compile("(?:^| )(?:bac si|bs|nhan vien) (?:nao )?(?:co )?(?:ten(?: la)? |la )?(.+?)(?= (?:dang|hien|o|co|truc|ca|hom|check|lam|trong|khong|chua|hay)(?: |$)|$)");
    private static final Pattern GENERAL_DUTY = Pattern.compile("\\b(?:ai (?:(?:hien|dang) )*truc|(?:nhan vien|bac si) (?:nao |trong benh vien )(?:(?:hien|dang) )*truc)\\b");
    private static final Pattern NAMED_ROOM_SCOPE = Pattern.compile("\\b(?:o|tai|trong) phong (?!nao\\b)\\w");
    private static final Pattern NAVIGATION_REFUSAL = Pattern.compile("\\b(?:dung|(?:khong|chua)(?: (?:muon|can|nen|yeu cau))?) (?:ban )?(?:dan|dua|chay|di|den)\\b");

    public Answer answerForRobot(Query query, UUID robotId) {
        RobotNavigationSession session = sessions.current(robotId);
        UUID mapId = session == null ? null : session.getMap().getMapId();
        Instant now = clock.instant();
        String text = normalizeQuestion(query.question());
        boolean doctorsOnly = query.staffType() == null ? doctorQuestion(text) : query.staffType() == StaffType.DOCTOR;
        if (query.staffIntent() == StaffIntent.NAVIGATE && NAVIGATION_REFUSAL.matcher(text).find())
            return result("NAVIGATION_NOT_REQUESTED", "Được ạ, tôi sẽ không đề xuất dẫn đường.", now);
        if (query.staffIntent() == StaffIntent.DUTY_POLICY) return dutyPolicy(now);
        if (query.staffIntent() == StaffIntent.ROOM_ROSTER) return roomRoster(text, mapId, query.roomId(), doctorsOnly, now);
        if (query.staffIntent() == StaffIntent.ROSTER)
            return NAMED_ROOM_SCOPE.matcher(text).find() ? roomRoster(text, mapId, null, doctorsOnly, now)
                    : onDutyRoster(doctorsOnly, now);
        if (query.staffIntent() == StaffIntent.COUNT) return staffCount(doctorsOnly, onDutyQuestion(text), now);
        if (query.staffIntent() == StaffIntent.DIRECTORY_LIST) return directoryList(doctorsOnly, now);
        if (query.staffName() != null && query.staffIntent() != null) {
            String name = normalized(query.staffName()).replaceFirst("^(?:bac si|bs|nhan vien) ", "");
            if (query.staffIntent() == StaffIntent.DUTY && (name.matches("(?:ai|nao|anyone|who)")
                    || name.equals("trong benh vien") && GENERAL_DUTY.matcher(text).find()))
                return text.contains("phong") ? roomRoster(text, mapId, null, doctorsOnly, now)
                        : onDutyRoster(doctorsOnly, now);
            if (name.isBlank() || name.length() > 120 || name.split(" ").length > 8) return unknown();
            // An explicit title in the spoken question must survive a wrong or missing classifier tag.
            return findPersonByName(name, doctorsOnly || doctorQuestion(text),
                    query.staffIntent() == StaffIntent.NAVIGATE, mapId, now);
        }
        return answer(query.question(), mapId);
    }

    public Answer answer(String question, UUID mapId) {
        String text = normalizeQuestion(question);
        if (text.isBlank()) return unknown();
        boolean aboutDoctor = doctorQuestion(text);
        boolean aboutStaff = text.contains("nhan vien");
        Instant now = clock.instant();
        if ((aboutDoctor || aboutStaff) && text.matches(".*\\b(?:bao nhieu|may|so luong|tong so)\\s+(?:nhan vien|bac si)\\b.*"))
            return staffCount(aboutDoctor, onDutyQuestion(text), now);
        boolean listing = directoryListQuestion(text);
        if (listing && !onDutyQuestion(text)) return directoryList(aboutDoctor, now);
        if (listing || GENERAL_DUTY.matcher(text).find())
            return text.contains("phong") ? roomRoster(text, mapId, null, aboutDoctor, now)
                    : onDutyRoster(aboutDoctor, now);
        boolean navigateToStaff = (aboutDoctor || aboutStaff) && text.contains("phong")
                && (text.matches(".*\\b(?:dan|dua|huong dan|di den|di toi|muon den)\\b.*"))
                && !NAVIGATION_REFUSAL.matcher(text).find();
        boolean roomQuery = text.contains("phong") &&
                (text.contains("bac si nao") || text.contains("ai dang truc") || text.contains("ai truc")
                        || text.contains("nhan vien nao dang truc"));
        boolean personQuery = (aboutDoctor || aboutStaff) && !roomQuery &&
                (text.contains("phong nao") || text.contains("o dau") || text.contains("truc")
                        || text.contains("check in") || text.contains("dang o")
                        || text.contains("hien o") || text.contains("benh vien") || text.contains("ca lam")
                        || text.contains(" ten ") || text.startsWith("co ") || navigateToStaff);
        if (!roomQuery && !personQuery) return unknown();
        return roomQuery ? roomRoster(text, mapId, null, aboutDoctor, now)
                : findPerson(text, aboutDoctor, navigateToStaff, mapId, now);
    }

    private Answer onDutyRoster(boolean doctorsOnly, Instant now) {
        String label = doctorsOnly ? "bác sĩ" : "nhân viên";
        Set<UUID> directory = profiles.findVoiceDirectory().stream().filter(this::availableStaff)
                .filter(p -> !doctorsOnly || isDoctor(p))
                .map(p -> p.getAccount().getAccountId()).collect(Collectors.toSet());
        Map<UUID, String> names = new LinkedHashMap<>();
        Map<UUID, Set<String>> roomsByPerson = new LinkedHashMap<>();
        duty.list(null, null).stream().filter(d -> directory.contains(d.accountId())).forEach(d -> {
            names.putIfAbsent(d.accountId(), d.fullName());
            roomsByPerson.computeIfAbsent(d.accountId(), ignored -> new LinkedHashSet<>()).add(d.roomName());
        });
        if (roomsByPerson.isEmpty())
            return result("STAFF_NONE_ON_DUTY", "Hiện tại chưa có " + label + " nào check-in trực trong hệ thống.", now);
        StringBuilder answer = new StringBuilder("Hiện tại có ").append(roomsByPerson.size())
                .append(' ').append(label).append(" đang trực: ");
        int shown = 0;
        for (var entry : roomsByPerson.entrySet()) {
            String detail = names.get(entry.getKey()) + " ở " + String.join(" và ", entry.getValue());
            if (shown > 0 && answer.length() + detail.length() + 30 > 500) break;
            if (shown > 0) answer.append("; ");
            answer.append(detail);
            shown++;
        }
        if (shown < roomsByPerson.size()) answer.append("; và ").append(roomsByPerson.size() - shown).append(' ').append(label).append(" khác");
        return result("STAFF_ROSTER", answer.append('.').toString(), now);
    }

    private static Answer dutyPolicy(Instant now) {
        return result("STAFF_DUTY_POLICY", "Danh sách đang trực chỉ tính người đã check-in, chưa check-out và còn trong ca. Người chưa check-in chưa được tính.", now);
    }

    private static boolean doctorQuestion(String text) {
        return matches("bac si", text) || matches("bs", text);
    }

    private static String normalizeQuestion(String question) {
        return normalized(question).replaceAll("\\bdg\\b", "dang");
    }

    private static boolean onDutyQuestion(String text) {
        return text.matches(".*\\b(?:truc|check in)\\b.*");
    }

    private static boolean directoryListQuestion(String text) {
        if (!text.matches(".*\\b(?:nhan vien|bac si)\\b.*")) return false;
        return text.matches(".*\\b(?:danh sach|liet ke|ke ten|doc ten)(?: ten)? (?:tat ca |toan bo |cac |nhung )?(?:nhan vien|bac si)\\b.*")
                || text.matches(".*\\bten (?:cua )?(?:tung|cac|nhung|tat ca|toan bo) (?:nhan vien|bac si)\\b.*")
                || text.matches(".*\\b(?:nhung|cac|tat ca|toan bo) (?:nhan vien|bac si) nao\\b.*")
                || text.matches(".*\\b(?:nhan vien|bac si) nao (?:co|lam viec|o) (?:trong )?benh vien\\b.*")
                || text.matches(".*\\bten (?:nhan vien|bac si)$");
    }

    private Answer directoryList(boolean doctorsOnly, Instant now) {
        String label = doctorsOnly ? "bác sĩ" : "nhân viên";
        List<StaffProfile> directory = profiles.findVoiceDirectory().stream()
                .filter(this::availableStaff).filter(p -> !doctorsOnly || isDoctor(p))
                .sorted(Comparator.comparing(p -> normalized(p.getAccount().getFullName())))
                .toList();
        if (directory.isEmpty())
            return result("STAFF_DIRECTORY_EMPTY", "Bệnh viện hiện chưa có " + label + " hoạt động trong hệ thống.", now);
        StringBuilder answer = new StringBuilder("Bệnh viện hiện có ").append(directory.size())
                .append(' ').append(label).append(" trong danh sách: ");
        int shown = 0;
        for (StaffProfile profile : directory) {
            String name = profile.getAccount().getFullName();
            String separator = shown == 0 ? "" : ", ";
            if (answer.length() + separator.length() + name.length() + 35 > 500) break;
            answer.append(separator).append(name);
            shown++;
        }
        if (shown < directory.size())
            answer.append("; còn ").append(directory.size() - shown).append(' ').append(label).append(" khác");
        return result("STAFF_DIRECTORY", answer.append('.').toString(), now);
    }

    private Answer staffCount(boolean doctorsOnly, boolean onDuty, Instant now) {
        String label = doctorsOnly ? "bác sĩ" : "nhân viên";
        Set<UUID> eligible = profiles.findVoiceDirectory().stream().filter(this::availableStaff)
                .filter(p -> !doctorsOnly || isDoctor(p))
                .map(p -> p.getAccount().getAccountId()).collect(Collectors.toSet());
        long count = onDuty ? duty.list(null, null).stream()
                .map(StaffDutyService.Duty::accountId).filter(eligible::contains).distinct().count()
                : eligible.size();
        String answer = onDuty
                ? "Hiện có " + count + " " + label + " đang check-in trực trong bệnh viện."
                : "Bệnh viện hiện có " + count + " " + label + " có hồ sơ hoạt động trong hệ thống.";
        return result(onDuty ? "STAFF_ON_DUTY_COUNT" : "STAFF_COUNT", answer, now);
    }

    private Answer findPerson(String question, boolean askedForDoctor, boolean navigate, UUID mapId, Instant now) {
        Matcher matcher = NAME.matcher(question);
        if (!matcher.find() || matcher.group(1).matches("(?:do|nay|nao|ay|kia|ten|la|co)(?: (?:do|nay|nao|ay|kia|ten|la|co))*"))
            return result("NAME_REQUIRED", "Bạn vui lòng nói rõ họ tên "
                    + (askedForDoctor ? "bác sĩ" : "nhân viên") + " cần tìm.", now);
        String target = matcher.group(1).replaceAll("(?: (?:nhe|voi|a|ha|duoc|giup toi))+$", "").trim();
        if (target.isBlank()) return result("NAME_REQUIRED", "Bạn vui lòng nói rõ họ tên nhân viên cần tìm.", now);
        return findPersonByName(target, askedForDoctor, navigate, mapId, now);
    }

    private Answer findPersonByName(String target, boolean askedForDoctor, boolean navigate, UUID mapId, Instant now) {
        List<StaffProfile> candidates = profiles.findVoiceDirectory().stream()
                .filter(this::availableStaff)
                .filter(p -> matches(target, normalized(p.getAccount().getFullName()))
                        || matches(target, normalized(p.getStaffCode())))
                .toList();
        List<StaffProfile> exact = candidates.stream()
                .filter(p -> target.equals(normalized(p.getAccount().getFullName()))
                        || target.equals(normalized(p.getStaffCode()))).toList();
        if (!exact.isEmpty()) candidates = exact;
        if (askedForDoctor) {
            List<StaffProfile> doctors = candidates.stream().filter(this::isDoctor).toList();
            if (!doctors.isEmpty()) candidates = doctors;
        }
        if (candidates.isEmpty())
            return result(askedForDoctor ? "DOCTOR_NOT_FOUND" : "STAFF_NOT_FOUND",
                    "Tôi chưa tìm thấy " + (askedForDoctor ? "bác sĩ" : "nhân viên")
                            + " này trong danh sách hiện tại. Bạn vui lòng đọc lại họ tên hoặc mã nhân viên.", now);
        if (candidates.size() > 1)
            return result(askedForDoctor ? "DOCTOR_AMBIGUOUS" : "STAFF_AMBIGUOUS",
                    "Có nhiều " + (askedForDoctor ? "bác sĩ" : "nhân viên")
                            + " trùng tên. Bạn vui lòng nói đầy đủ họ tên hoặc mã nhân viên.", now);
        StaffProfile profile = candidates.getFirst();
        String fullName = profile.getAccount().getFullName();
        // A named match with a different role can be explained, but cannot authorize navigation.
        if (navigate && askedForDoctor && !isDoctor(profile))
            return named("STAFF_ROLE_MISMATCH", "Hồ sơ của " + fullName
                    + " chưa xác nhận người này là bác sĩ. Bạn vui lòng nói rõ người cần gặp.", now, fullName, null);
        List<String> rooms = duty.list(null, null).stream()
                .filter(s -> s.accountId().equals(profile.getAccount().getAccountId()))
                .map(StaffDutyService.Duty::roomName).distinct().toList();
        if (navigate && !rooms.isEmpty()) {
            if (mapId == null) return named("MAP_REQUIRED",
                    "Nhân viên " + fullName + " đang trực, nhưng robot chưa có phiên bản đồ đang mở.", now, fullName, null);
            List<StaffDutyService.Duty> onMap = duty.list(mapId, null).stream()
                    .filter(s -> s.accountId().equals(profile.getAccount().getAccountId())).toList();
            if (onMap.isEmpty()) return named("STAFF_ROOM_NOT_ON_MAP",
                    "Nhân viên " + fullName + " đang trực, nhưng phòng trực không thuộc bản đồ hiện tại.", now, fullName, null);
            List<UUID> roomIds = onMap.stream().map(StaffDutyService.Duty::roomId).distinct().toList();
            if (roomIds.size() != 1) return named("STAFF_MULTIPLE_ROOMS",
                    "Nhân viên " + fullName + " đang trực ở nhiều phòng. Bạn vui lòng nói rõ phòng cần đến.", now, fullName, null);
            List<UUID> targets = onMap.stream().map(StaffDutyService.Duty::endpointId)
                    .filter(Objects::nonNull).distinct().toList();
            if (targets.size() != 1 || onMap.stream().anyMatch(s -> !s.deliverable()))
                return named("STAFF_ROOM_NO_ENDPOINT", "Nhân viên " + fullName
                        + " đang trực tại " + onMap.getFirst().roomName()
                        + ", nhưng phòng chưa có một điểm dẫn đường khả dụng trên bản đồ hiện tại.", now,
                        fullName, onMap.getFirst().roomName());
            return new Answer(true, "STAFF_NAVIGATION_READY", "Nhân viên " + fullName
                    + " đang trực tại " + onMap.getFirst().roomName() + ".", now,
                    targets.getFirst(), onMap.getFirst().roomName(), fullName);
        }
        if (!isDoctor(profile)) {
            if (!rooms.isEmpty())
                return named(askedForDoctor ? "STAFF_ON_DUTY_NOT_DOCTOR" : "STAFF_ON_DUTY",
                        "Nhân viên " + fullName + " đang trực tại " + String.join(" và ", rooms) + "."
                                + (askedForDoctor ? " Hồ sơ hiện chưa xác nhận người này là bác sĩ." : ""),
                        now, fullName, rooms.size()==1 ? rooms.getFirst() : null);
            return named("STAFF_OFF_DUTY", "Bệnh viện có nhân viên " + fullName
                    + ", nhưng hiện tại không trong ca trực."
                    + (askedForDoctor ? " Hồ sơ hiện chưa xác nhận người này là bác sĩ." : ""), now, fullName, null);
        }
        if (rooms.isEmpty())
            return named("DOCTOR_OFF_DUTY", "Bệnh viện có bác sĩ " + fullName
                    + ", nhưng hiện tại không trong ca trực.", now, fullName, null);
        return named("DOCTOR_ON_DUTY", "Bác sĩ " + fullName + " đang trực tại " + String.join(" và ", rooms) + ".",
                now, fullName, rooms.size()==1 ? rooms.getFirst() : null);
    }

    private Answer roomRoster(String question, UUID mapId, UUID roomId, boolean doctorsOnly, Instant now) {
        if (mapId == null) return result("MAP_REQUIRED", "Robot chưa có bản đồ đang hoạt động để tra phòng trực.", now);
        FacilityMap map = maps.findById(mapId).orElse(null);
        if (map == null || map.getStatus() != MapStatus.ACTIVE)
            return result("MAP_REQUIRED", "Bản đồ này hiện không hoạt động để tra phòng trực.", now);
        List<Room> rooms = endpoints.findByMapMapIdOrderByEndpointCodeAsc(mapId).stream()
                .filter(e -> e.isActive() && e.getRoom() != null && e.getRoom().isOperationalOn(map))
                .map(Endpoint::getRoom)
                .filter(r -> roomId == null ? matches(normalized(r.getRoomName()), question) : roomId.equals(r.getRoomId()))
                .collect(Collectors.toMap(Room::getRoomId, room -> room, (first, second) -> first, LinkedHashMap::new))
                .values().stream().toList();
        if (rooms.isEmpty()) return result("ROOM_NOT_FOUND", "Tôi không tìm thấy phòng đó trên bản đồ đang hoạt động.", now);
        int longest = rooms.stream().mapToInt(r -> normalized(r.getRoomName()).length()).max().orElse(0);
        rooms = rooms.stream().filter(r -> normalized(r.getRoomName()).length() == longest).toList();
        if (rooms.size() > 1) return result("ROOM_AMBIGUOUS", "Bạn vui lòng nói rõ tên phòng cần hỏi.", now);
        Room room = rooms.getFirst();
        List<StaffProfile> directory = profiles.findVoiceDirectory().stream().filter(this::availableStaff).toList();
        Set<UUID> staffAccounts = directory.stream().map(p -> p.getAccount().getAccountId())
                .collect(Collectors.toSet());
        Set<UUID> doctorAccounts = directory.stream().filter(this::isDoctor)
                .map(p -> p.getAccount().getAccountId()).collect(Collectors.toSet());
        List<StaffDutyService.Duty> onDuty = duty.list(mapId, room.getRoomId()).stream()
                .filter(s -> staffAccounts.contains(s.accountId())).toList();
        if (!doctorsOnly) {
            if (onDuty.isEmpty()) return result("ROOM_NO_STAFF", "Hiện tại không có nhân viên nào check-in trực tại "
                    + room.getRoomName() + ".", now);
            return result("ROOM_STAFF_ROSTER", "Nhân viên đang check-in trực tại " + room.getRoomName() + ": "
                    + onDuty.stream().map(StaffDutyService.Duty::fullName).distinct().collect(Collectors.joining(", ")) + ".", now);
        }
        List<String> names = onDuty.stream()
                .filter(s -> doctorAccounts.contains(s.accountId()))
                .map(StaffDutyService.Duty::fullName).distinct().toList();
        if (names.isEmpty() && !onDuty.isEmpty()) {
            String staffNames = onDuty.stream().map(StaffDutyService.Duty::fullName).distinct()
                    .collect(Collectors.joining(", "));
            return result("ROOM_STAFF_NO_DOCTOR", "Hiện tại " + room.getRoomName()
                    + " có nhân viên " + staffNames
                    + " đang check-in trực. Hồ sơ chưa xác nhận có bác sĩ đang trực tại phòng này.", now);
        }
        if (names.isEmpty())
            return result("ROOM_NO_DOCTOR", "Hiện tại không có bác sĩ nào check-in trực tại " + room.getRoomName() + ".", now);
        return result("ROOM_DOCTORS", "Bác sĩ đang check-in trực tại " + room.getRoomName() + ": " + String.join(", ", names) + ".", now);
    }

    private boolean availableStaff(StaffProfile profile) {
        Account account = profile.getAccount();
        return profile.isActive() && account.getStatus() == AccountStatus.ACTIVE
                && account.getRole() == Role.STAFF && !account.isMustChangePassword()
                && (account.getLockedUntil() == null || !account.getLockedUntil().isAfter(clock.instant()));
    }

    private boolean isDoctor(StaffProfile profile) {
        String title = normalized(profile.getJobTitle());
        return title.contains("bac si") || title.contains("doctor") || title.contains("physician");
    }

    private static boolean matches(String target, String name) {
        return !target.isBlank() && (" " + name + " ").contains(" " + target + " ");
    }

    private static String normalized(String value) {
        if (value == null) return "";
        String ascii = Normalizer.normalize(value.toLowerCase(Locale.ROOT).replace('đ', 'd'), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replaceAll("[^a-z0-9]+", " ");
        return ascii.trim().replaceAll(" +", " ");
    }

    private static Answer unknown() { return new Answer(false, "NOT_STAFF_QUESTION", null, null); }
    private static Answer result(String code, String text, Instant now) { return new Answer(true, code, text, now); }
    private static Answer named(String code, String text, Instant now, String name, String room) {
        return new Answer(true, code, text, now, null, room, name);
    }
}
