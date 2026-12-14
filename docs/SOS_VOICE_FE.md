# SOS trên HMI, app Staff và web Admin

Tài liệu dùng cho mã BE đi kèm. Các đường dẫn dưới đây có tiền tố `/api/v1`. Dùng `Authorization: Bearer <token>` đúng vai trò. Các lệnh POST có nội dung dùng `Content-Type: application/json`. Thiết bị dùng token DEVICE, app và web dùng token người dùng.

## Phân biệt ba mã

- `incidentId` theo dõi sự cố từ khi báo đến khi xử lý xong.
- `alertId` theo dõi thông báo gửi tới người trực. Một sự cố có thể có nhiều thông báo.
- `sessionId` theo dõi một cuộc gọi hoặc phiên camera. Có thể chưa có phiên, phiên hết hạn hoặc có phiên mới cho cùng sự cố. Chỉ hiển thị đã kết nối khi có bằng chứng kết nối. Nhận cuộc gọi, tiếp nhận sự cố và giải quyết xong là ba thao tác riêng.

## 1. HMI hoặc Pi gửi yêu cầu trợ giúp

Phần mềm tin cậy trên thiết bị lấy token qua `POST /pi/auth/token` với `{"robotCode":"<mã robot>","deviceSecret":"<khóa thiết bị>"}`. Trả về `accessToken`, `tokenType`, `expiresAt`, `robotId`. Không đóng gói khóa thiết bị vào ứng dụng Expo hay biến môi trường công khai.

Gửi `POST /pi/incidents/sos` bằng DEVICE. Mẫu dưới đây dùng ID minh họa. Thay thời gian bằng thời điểm thực và `robotId` bằng ID trong phản hồi đăng nhập.

```json
{
  "protocolVersion": "1.0",
  "messageId": "11111111-1111-4111-8111-111111111111",
  "operationKey": "sos-11111111-1111-4111-8111-111111111111",
  "correlationId": "22222222-2222-4222-8222-222222222222",
  "robotId": "33333333-3333-4333-8333-333333333333",
  "messageType": "EMERGENCY_SOS",
  "occurredAt": "2026-12-14T02:30:00Z",
  "producerSessionId": "44444444-4444-4444-8444-444444444444",
  "sequenceNo": 1,
  "payload": {
    "severity": "CRITICAL",
    "description": "Người dùng yêu cầu nhân viên hỗ trợ."
  }
}
```

- Mỗi lần yêu cầu mới có một `operationKey` riêng. Khi mất phản hồi, gửi lại cùng khóa và cùng payload. Đổi nội dung khi dùng lại khóa có thể bị trả 409. Bỏ `jobId` và `jobStepId`.
- `severity` nhận `CRITICAL` hoặc `WARNING`. `mapId` có thể bỏ để BE dùng map hiện tại của robot. Nếu có `endpointId` thì điểm phải thuộc map. Chỉ gửi `xM` và `yM` cùng nhau khi có tọa độ hợp lệ theo mét, tối đa 4 chữ số thập phân.
- Thành công trả về `incident`, `serviceRequestId`, `alertId`, `jobId`. Lưu `incident.incidentId` để tra cứu. `jobId` có thể null. Khi chưa có phản hồi hợp lệ, hiện “Chưa xác nhận gửi thành công” và giữ yêu cầu để thử lại.
- Luồng nghi ngã do Pi gửi riêng qua `POST /pi/fall-events` hoặc `POST /pi/patrol-fall-events`. Dùng `incidentId` từ biên nhận để liên kết. Không tạo thêm một SOS thủ công cho cùng lần phát hiện.

## 2. Theo dõi và phát lời nhắc

HMI dùng `GET /pi/incidents/{incidentId}` để lấy trạng thái sự cố của chính robot. Các trường chính gồm `status`, `acknowledgedAt`, `resolvedAt`, `closedAt`, `alertStatus`, `requestStatus`, `jobStatus` và `sosStatus`. Phía Pi nghe SSE `GET /pi/media-session/events`, sự kiện `media`, sau đó đọc lại `GET /pi/media-session` để lấy `enabled`, `session` và `sosStatus` hiện tại.

Cả hai GET có thể trả `sosStatus: null`. Khi không có phiên SOS hoạt động, `/pi/media-session` chỉ giữ thông báo mới của sự cố còn mở trong 45 giây tính từ mốc gần nhất trong các mốc tạo sự cố, tiếp nhận và kết thúc phiên. Để theo dõi một sự cố cụ thể, dùng `/pi/incidents/{incidentId}`. Đối chiếu `sosStatus.incidentId` với sự cố đang hiển thị. Các trường gồm `incidentId`, `incidentType`, `sessionId`, `mode`, `state`, `phase`, `ringDeadline`, `endedAt`, `acknowledgedAt`.

Nếu `acknowledgedAt` mới hơn `endedAt`, hiển thị nhân viên đã tiếp nhận sự cố, dù phiên liên lạc trước đó có `phase=NO_ANSWER`. Giữ lịch sử cuộc gọi nhỡ. Không suy ra đang đàm thoại. Với sự cố đã kết thúc, ưu tiên trạng thái nghiệp vụ cuối cùng. Trên Pi, loa nhường cho ASSIST và chỉ báo tiếp nhận một lần cho mỗi sự cố.

| `phase` | Cách hiển thị đề xuất |
|---|---|
| `WAITING` | Đã gửi yêu cầu, đang chờ tiếp nhận |
| `NO_RESPONDER` | Chưa phân công được nhân viên trực |
| `NO_ANSWER`, `DECLINED` | Chưa có người nhận máy hoặc cuộc gọi bị từ chối. Kiểm tra lại trạng thái sự cố |
| `UNAVAILABLE` | Kênh liên lạc chưa sẵn sàng |
| `CONNECTING`, `RECONNECTING` | Đang kết nối hoặc kết nối lại |
| `ACTIVE` | Pi đã kết nối. Trên app, kiểm tra thêm kết nối LiveKit và luồng âm thanh hoặc hình ảnh thực tế trước khi báo đang đàm thoại hoặc đang xem |
| `ACKNOWLEDGED` | Nhân viên đã tiếp nhận sự cố |
| `ENDED` | Phiên liên lạc đã kết thúc. Đọc lại sự cố |
| `CLOSED` | Dừng lời chờ. Hiển thị kết quả theo trạng thái sự cố |

Pi quản lý loa. FE không tạo job SPEAK hay thêm bước INTERACT khi nhận sự kiện. Chỉ cập nhật giao diện khi trạng thái đổi, tránh phát lặp do polling. Khi thiếu `sosStatus`, giữ thông tin đã xác minh, không tự đặt trạng thái hoặc thời gian nhân viên tới nơi.

Ví dụ GET `/pi/media-session` sau khi người trực chưa nghe máy. Mã phiên bên trong `sosStatus` chỉ dùng để đối chiếu. Không xin token cho phiên đã hết hạn.

```json
{
  "enabled": true,
  "session": null,
  "sosStatus": {
    "incidentId": "55555555-5555-4555-8555-555555555555",
    "incidentType": "SOS",
    "sessionId": "66666666-6666-4666-8666-666666666666",
    "mode": "ASSIST",
    "state": "EXPIRED",
    "phase": "NO_ANSWER",
    "ringDeadline": null,
    "endedAt": "2026-12-14T02:31:02Z",
    "acknowledgedAt": null
  }
}
```

## 3. Staff nhận thông báo, xem camera hoặc đàm thoại

1. Dùng `GET /alerts?type=SOS&status=OPEN&page=0&size=20` và theo dõi cả `ACKNOWLEDGED`. Staff có thể nhận SSE tại `GET /staff/notifications/events`, sự kiện `alerts` là mảng thông báo trong hộp thư. React Native hiện dùng polling. Ghép theo `alertId`, lấy `incidentId`, `dataJson.media_session_id` nếu có. Cả hai loại sự cố đều có thể mang `notificationType=SOS`.
2. Đọc `GET /emergency-incidents/{incidentId}`. Lấy `robotId`, `incidentType`, `status`, `sosResponderAccountId`, `sosRoutingStatus` và `rowVersion`. Dùng `ASSIST` cho `SOS` cần đàm thoại, `MONITOR` cho `AI_SUSPECTED_FALL`. Staff cần đúng người được phân công. ADMIN có thể xem sự cố và duyệt nghi ngã. Với ASSIST đã phân công, chỉ người được phân công nhận máy. ADMIN có thể nhận nếu chưa có người phụ trách.
3. Đọc `GET /media/configuration` để lấy `enabled`, `ringTimeoutSec`. `GET /media-sessions` trả mảng phiên đang mở. Ghép đúng `robotId`, `incidentId` và `mode`. Dùng `GET /media-sessions/{sessionId}` để tra cứu cả phiên đã kết thúc.
4. Khi người trực muốn mở lại và không còn phiên, dùng `POST /media-sessions` với `{"robotId":"<uuid>","incidentId":"<uuid>","mode":"ASSIST"}` hoặc đổi sang `MONITOR` cho nghi ngã. Nếu trả 409 do đã có phiên, tải lại danh sách. Không liên tục tự tạo phiên khi không ai trả lời.

| POST dưới `/media-sessions/{sessionId}` | Nội dung và kết quả |
|---|---|
| `/accept` | Không body. Nhận phiên `RINGING`, BE gán `staffAccountId` và chuyển `CONNECTING`. |
| `/decline` | Không body. Chỉ nhân viên được phân công (`sosResponderAccountId`) khi phiên còn `RINGING` và chưa quá hạn. Kết quả `state=ENDED`, `endReason=STAFF_DECLINED`. Sự cố vẫn cần người xử lý. |
| `/join-token` | Không body. Người đã nhận phiên lấy `url`, `room`, `identity`, `token`, `expiresAt`, `session` để kết nối LiveKit. Nếu `MEDIA_ROBOT_STOP_PENDING` thì chờ xác nhận dừng trước khi thử lại cùng phiên. |
| `/observer-token` | `{"viewerId":"<uuid>"}` cho MONITOR đã ACTIVE có tín hiệu Pi mới. Người quan sát thêm không thay thế chủ phiên khi xác nhận ngã. |
| `/end` | Người đã nhận phiên hoặc ADMIN gửi `{"reason":"STAFF_ENDED"}` hoặc `{"reason":"STAFF_ENDED_VIEW"}`. Chỉ kết thúc media. |

Dùng `ringDeadline` khi có, hoặc `createdAt` cộng `ringTimeoutSec` để hiển thị thời gian còn lại. Khi nhận `MEDIA_NOT_RINGING`, đọc lại phiên. Không truyền `STAFF_DECLINED` hoặc `STAFF_NOT_ANSWERED` qua `/end`, BE sẽ từ chối với `MEDIA_RESERVED_END_REASON`.

Nếu chưa ai nhận, mặc định sau 60 giây phiên chuyển `EXPIRED` với `STAFF_NOT_ANSWERED`. BE kiểm tra khoảng 5 giây một lần. Mất tín hiệu Pi mặc định 35 giây có thể trả `FAILED / DEVICE_MEDIA_TIMEOUT`, mất kết nối lại quá 30 giây có thể trả `FAILED / MEDIA_RECONNECT_TIMEOUT`. Đọc `state`, `endReason`, `endedAt` từ BE để hiển thị kết quả thật.

## 4. Chốt sự cố

Các API dưới đây nối sau `/emergency-incidents/{incidentId}`.

| API | Khi sử dụng |
|---|---|
| `POST /acknowledge` | Chỉ khi thực sự tiếp nhận. Từ OPEN sang ACKNOWLEDGED. `POST /alerts/{alertId}/acknowledge` chỉ xác nhận thông báo. |
| `POST /confirm` | Không body. Từ OPEN hoặc ACKNOWLEDGED lên IN_PROGRESS. Với nghi ngã, giữ MONITOR đúng sự cố ở ACTIVE, đúng tài khoản nhận và còn tín hiệu Pi. Nếu `MEDIA_FALL_REVIEW_NOT_ACTIVE` thì mở lại camera. |
| `GET /location` | Xem trước vị trí sự cố nghi ngã còn hoạt động. Tách `patientLocation`, `estimatedPatientLocation` và `robotObservationLocation`. Ghi rõ khi vị trí chỉ là ước lượng. |
| `GET /response-route` | Sau khi IN_PROGRESS. Đọc `status`, `reason`, `points[].xCm`, `points[].yCm`, `distanceCm`. Nếu `UNAVAILABLE` thì báo lý do. Không lấy vị trí robot làm vị trí người bị ngã. |
| `POST /false-alarm` | Khi OPEN hoặc ACKNOWLEDGED, gửi `{"resolutionNote":"Đã kiểm tra và xác nhận báo nhầm."}`. Kết thúc ở FALSE_ALARM. |
| `POST /resolve` | Khi IN_PROGRESS, gửi `{"resolutionNote":"Đã hỗ trợ tại hiện trường."}`. Người đã nhận hoặc ADMIN xử lý. Có thể bổ sung `evidence` hợp lệ. |
| `POST /close` | Không body, từ RESOLVED sang CLOSED. |

Khi chưa phân công được, ADMIN xem `GET /routing` và chỉ gọi `POST /retry-routing` với `{"rowVersion":3}` khi `canRetry=true`, thay 3 bằng phiên bản thực. Kiểm tra phòng SOS có điểm trên map hoạt động và đúng một nhân viên đã vào ca. Bộ lập lịch báo ADMIN bằng `SOS_ESCALATED` đối với SOS thủ công còn OPEN chưa tiếp nhận khi chưa có người phụ trách hoặc khi thông báo gốc hết hạn, mặc định 300 giây. Thời hạn này độc lập với đổ chuông media.

## 5. Chênh lệch cần xử lý khi tích hợp FE

Trang `media-call.html` trong BE đã có nút từ chối khi staff có phiên SOS ở trạng thái `RINGING`. BE kiểm tra người được phân công. Nút từ chối chỉ kết thúc phiên liên lạc, giữ nguyên sự cố. Các repo FE riêng vẫn cần tích hợp.

- Repo `FE_APP_MAR`, nhánh `robot-interface`, file `src/features/emergency/SosCallScreen.tsx` đang dùng tọa độ mẫu, tạo mã dự phòng khi lỗi và mô phỏng tiếp nhận sau 5 giây. Thay bằng ID và trạng thái thật từ BE. Nút kết thúc hiện gửi heartbeat IDLE và quay về, chưa kết thúc sự cố.
- Repo `FE_APP_MAR`, nhánh `main`, `AlertScreen.tsx` và `MapScreen.tsx` hiện chỉ ẩn popup khi từ chối. Nút từ chối cần gọi `/decline` đúng phiên RINGING. Khi từ chối không tự gọi `/acknowledge`, `/false-alarm` hay `/resolve`. Nếu 403, 409 hoặc 422, tải lại chi tiết thay vì báo đã từ chối thành công.
- `AlertScreen.tsx` gọi acknowledge trước khi mở ASSIST. Nếu bước nhận phiên hoặc lấy token thất bại, hiển thị riêng trạng thái tiếp nhận và trạng thái kết nối. Không suy ra đã có người nghe máy chỉ từ ACKNOWLEDGED.

## 6. Cấu hình âm thanh trên Pi

Khi cài chung với bản điều hướng, đồng bộ Pi trước rồi cập nhật BE. Trong thời gian BE còn cũ, Pi chỉ hỗ trợ một phần lời chờ. Chờ cả hai bên cập nhật xong mới kiểm thử. Không cần thay model AI Voice.

Trong `PI_MAR/pi/mediassist`, đồng bộ `voice_sos.py`, `voice_runtime.py`, `voice_wake.py`, `media_bridge.py`, `media_runtime.py`, `worker_config.py`, `patrol_fall.py`, các module phụ thuộc của AI Fall, `sos_phrases.py` và toàn bộ `sos_audio/*.wav`. Nếu build wheel, lấy cả `pi/pyproject.toml`. ZIP điều hướng trước đây không có bộ âm thanh này.

Giữ cấu hình thiết bị và URL sẵn có. Trong `pi/config/mqtt.worker.json`, kiểm tra `speech.enabled=true` và `media.enabled=true`. Nhận câu cầu cứu trực tiếp qua micro còn cần phiên navigation, `voice_chat.enabled=true`, `voice_chat.sos_enabled=true` và Vosk tiếng Việt cục bộ. Nếu log báo `VOICE_SOS_WAKE_UNAVAILABLE`, kiểm tra model Vosk. SOS từ nút bấm và nghi ngã không cần Vosk. Các tiến trình dùng chung tài khoản, thư mục trạng thái và vùng chia sẻ âm thanh.

- `speech.sos_reminder_sec` mặc định 20, nhận số nguyên 10–120. Đặt 0 để tắt riêng lượt nhắc. Pi chỉ nhắc thêm một lần nếu GET xác nhận đúng phiên vẫn đổ chuông, còn hơn 6 giây và chưa tiếp nhận. Nếu đồng hồ trên Pi sai hoặc BE cũ chưa có `ringDeadline`, có thể không có lượt nhắc.
- BE dùng `MEDIA_RING_TIMEOUT_SEC` mặc định 60. Khi Pi nhận tín hiệu SSE, Pi đọc GET để lấy trạng thái đã ghi. Mất SSE không đồng nghĩa không ai nghe máy. Nếu Pi mất kết nối quá 45 giây sau khi phiên kết thúc, thông báo loa cũ có thể bị bỏ qua. HMI vẫn tra được trạng thái theo mã sự cố.
- Đã chuẩn bị 12 tệp WAV tiếng Việt từ eSpeak NG. Mỗi tệp gắn với nội dung câu tương ứng trong `sos_phrases.py`. Pi dùng `aplay` tại chỗ. Nếu thiếu WAV, Pi thử eSpeak NG cục bộ. Cả hai cách đều không gọi API TTS. BE vẫn cần kết nối mạng để tiếp nhận yêu cầu và cung cấp trạng thái thật. Khi mở media, tìm `SOS_AUDIO_CONFIG enabled=True wav=12/12 reminder_sec=20` nếu dùng cấu hình mặc định của lời nhắc. Sau khi sửa câu, chạy `python3 -m mediassist.sos_phrases` từ `PI_MAR/pi` trên máy có eSpeak NG để tạo lại WAV.
- Khi nhận ASSIST, dừng lời chờ và nhường âm thanh. MONITOR chỉ truyền hình ảnh. Khi staff bắt đầu xem, Pi ngắt lời chờ kể cả khi tiến trình khác đang chuẩn bị phát.

| Tín hiệu | Lời thoại trên robot |
|---|---|
| Đã gửi SOS | Tôi đã gửi yêu cầu trợ giúp. Xin chờ nhân viên y tế tiếp nhận. |
| Đã gửi cảnh báo nghi ngã | Tôi đã gửi cảnh báo nghi ngã. Xin chờ nhân viên y tế kiểm tra. |
| Nhắc ASSIST | Tôi vẫn đang chờ nhân viên y tế trả lời cuộc gọi. |
| Nhắc MONITOR | Cảnh báo vẫn đang chờ nhân viên y tế kiểm tra. |
| Đã tiếp nhận sự cố, chưa vào cuộc gọi | Nhân viên y tế đã tiếp nhận yêu cầu của bạn. |
| ASSIST hết giờ | Chưa có nhân viên trả lời cuộc gọi. |
| MONITOR hết giờ | Chưa có nhân viên mở camera kiểm tra. |
| Chưa phân công được | Đã gửi cảnh báo. Hiện chưa có nhân viên trực được phân công. |
| Từ chối phiên | Nhân viên trực chưa thể nhận yêu cầu lúc này. |
| Lỗi kênh liên lạc | Không thể kết nối cuộc gọi với nhân viên y tế. Với MONITOR, dùng từ “camera” thay cho “cuộc gọi”. |
| Chưa nhận biên nhận SOS giọng nói | Tôi chưa xác nhận được yêu cầu trợ giúp. Nếu có thể, hãy gọi nhân viên y tế gần nhất. |

Với các trường hợp hết giờ, chưa phân công, từ chối hoặc lỗi kết nối, Pi nói thêm “Nếu có thể, hãy nhờ người ở gần hỗ trợ.” Không hứa thời gian có mặt. Nếu gửi lại thành công, dừng câu báo chưa nhận biên nhận.

Kiểm tra `SOS_NOTICE`, `SOS_WAIT_PROMPT_COMPLETED`, `SOS_PROMPT_RETRY`, `SOS_WAIT_PROMPT_UNAVAILABLE`, `MEDIA_JOINED` và `MEDIA_CALL_FAILED` trong log media, worker và voice. Log phát xong chỉ xác nhận tiến trình âm thanh hoàn thành. Khi chạy thử, kiểm tra âm lượng thực tế, thao tác nhận giữa câu, từ chối, để hết thời gian và kết thúc sự cố.

