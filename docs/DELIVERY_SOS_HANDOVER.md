# Thu hồi hàng tại phòng SOS

Theo mẫu mặc định, ở điểm giao hàng người nhận có 30 giây kể từ khi bước `AUTH_RECEIVER` bắt đầu. QR sai, chưa thấy mặt hoặc mặt không khớp đều cho phép thử lại trong cùng thời hạn. Hết hạn, chính job giao hàng điều hướng robot về điểm SOS hợp lệ trên bản đồ của job. Người giao có 120 giây để xác thực trước khi nạp hàng. Nhân viên trực SOS có 300 giây để xác thực khi robot đã đến phòng SOS.

Trên mẫu mới có `receiverMayDecline`, người nhận đăng nhập trang `/delivery-qr.html`, nhập lý do từ chối khi bước `AUTH_RECEIVER` còn hiệu lực rồi gửi. Mã QR và xác thực khuôn mặt dùng chung quy tắc. Backend khóa job khi xử lý quyết định. Nếu xác thực đã thành công, yêu cầu từ chối đến sau sẽ bị từ chối. Nếu từ chối trước, bước xác thực kết thúc với mã `RECEIVER_DECLINED`. Gửi lại đúng tài khoản, mã bước và lý do không tạo sự kiện thứ hai.

Khi hết hạn hoặc người nhận từ chối, backend kiểm tra đã nhận hàng từ người gửi, ngăn đã khóa và chưa phát lệnh mở cho người nhận. Cùng job thực hiện `PREPARE_SOS → ANNOUNCE_RETURN_SOS → MOVE_SOS → ARRIVAL_SOS → SPEAK_ARRIVAL_SOS → AUTH_SOS`. Sau khi có bằng chứng robot đã đến và dừng đúng điểm, hệ thống báo staff và phát lời mời nhận hàng. Nếu âm thanh lỗi hoặc hết hạn, workflow vẫn chuyển sang xác thực QR. Sau khi đã phát lệnh mở cho người nhận, trường hợp chưa rõ tình trạng hàng cần nhân viên đối soát.

Nếu mất định vị tạm thời, robot dừng và chỉ tiếp tục khi có pose mới đã được xác minh trên phiên map. Thiếu điểm SOS, tuyến bị chặn đến hết thời gian, dừng chưa được xác nhận hoặc bàn giao chưa hoàn tất thì Admin xử lý recovery. Robot giữ ngăn khóa trong chuyến về SOS. Ca SOS đã check-in nhận thông báo khi robot đã đến và dừng. Nếu chưa có người trực, Admin nhận thông báo để bố trí người tiếp nhận.

## API cho Web và App

Các API dùng `Authorization: Bearer <token>`.

| Thao tác | API |
| --- | --- |
| Danh sách cảnh báo SOS mới | `GET /api/v1/alerts?type=DELIVERY_SOS_HANDOVER_ARRIVED&status=OPEN` |
| Nhận Alert trực tiếp với tài khoản Staff | `GET /api/v1/staff/notifications/events`, event `alerts` |
| Người nhận từ chối trước khi mở khoang | `POST /api/v1/jobs/{jobId}/receiver-decline`, gửi `{"authJobStepId":"<UUID của bước xác thực>","reason":"Sai khoa"}` với lý do từ 1 đến 500 ký tự. Thành công trả HTTP 204. |
| Theo dõi thu hồi | `GET /api/v1/jobs/{jobId}/delivery-sos-handover` |
| Lấy QR bàn giao cho camera robot | `POST /api/v1/jobs/{jobId}/staff-phone-qr`, body rỗng |
| Lấy snapshot hàng và chi tiết bước | `GET /api/v1/jobs/{jobId}` |
| Nhận hàng, xác nhận đóng nắp, xác nhận đã khóa | `POST /api/v1/job-steps/{jobStepId}/responses` |
| Đối soát thủ công sau khi xử lý thực tế | `POST /api/v1/jobs/{jobId}/reconcile` |

Đọc `dataJson.job_id` từ Alert. Ví dụ GET trạng thái khi nhân viên SOS có thể tạo QR.

```json
{
  "jobId": "a2a79d71-b0ac-4a3d-81b1-7a2bc57e2101",
  "deliveryRequestId": "a2a79d71-b0ac-4a3d-81b1-7a2bc57e2102",
  "robotId": "a2a79d71-b0ac-4a3d-81b1-7a2bc57e2103",
  "endpointId": "a2a79d71-b0ac-4a3d-81b1-7a2bc57e2104",
  "endpointName": "Phòng SOS",
  "status": "AWAITING_SOS_HANDOVER",
  "jobStatus": "RUNNING",
  "currentJobStepId": "a2a79d71-b0ac-4a3d-81b1-7a2bc57e2105",
  "currentStepCode": "AUTH_SOS",
  "canRequestQr": true,
  "currentStepExpiresAt": "2026-12-07T10:05:00Z",
  "arrivedAt": "2026-12-07T10:00:00Z",
  "recoveredAt": null,
  "recoveredByAccountId": null,
  "canDecline": false,
  "history": [],
  "errorCode": null
}
```

`status` có thể là `NOT_STARTED`, `RETURNING_TO_SOS`, `WAITING_FOR_LOCALIZATION`, `AWAITING_SOS_HANDOVER`, `RECOVERED_AT_SOS`, `MANUALLY_RECOVERED`, `RECOVERY_REQUIRED` hoặc `CANCELLED`. Hiển thị đồng hồ từ `currentStepExpiresAt`. Khi `canRequestQr=true`, gọi API QR và vẽ mỗi chuỗi trong `rows` thành một hàng điểm ảnh. Các trường trả về gồm `authJobStepId`, `purpose: DELIVERY_SOS`, `expiresAt` và `rows`. Chỉ nhân viên SOS đang trực lấy được QR. Camera robot đọc mã và BE phát lệnh mở ngăn trong chính job.

Ở mỗi bước xác nhận dưới đây, dùng `currentJobStepId` mới nhất, gửi một `Idempotency-Key` riêng và giữ nguyên key khi thử lại cùng nội dung. Ở bước `PAYLOAD_SOS`, sao chép nguyên mảng `resolvedInputsJson.items` từ chi tiết bước.

```json
{"responseType":"PAYLOAD_CONFIRMED","data":{"confirmed":true,"items":[{"item_code":"ITEM_A","quantity":1}]}}
```

```json
{"responseType":"DOOR_CLOSED","data":{"closed":true}}
```

```json
{"responseType":"LOCK_CHECKED","data":{"locked":true}}
```

Sau xác nhận cuối, giao diện hiển thị **Đã thu hồi tại SOS** theo `status=RECOVERED_AT_SOS`. `jobStatus=FAILED` phản ánh lượt giao cho người nhận đã hết hạn và `deliveredAt` của yêu cầu vẫn rỗng.

Nếu cần đối soát thủ công, thực hiện theo quy trình dừng robot và kiểm tra hàng, nắp, khóa trong [Giao hàng theo staff đang trực](STAFF_DELIVERY.md). Khi cần đối soát từng lệnh Pi, dùng API đối soát MQTT trước khi giải phóng robot.

## Theo dõi và kiểm thử

Người gửi xem `history` để biết ai bàn giao, thời điểm, địa điểm và lý do trả hàng. Đơn chưa đến tay người nhận vẫn có thể kết thúc `FAILED` khi staff SOS đã thu hồi thành công. Dùng `RECOVERED_AT_SOS` hoặc `MANUALLY_RECOVERED` để xác định kết quả thu hồi. Chỉ hiển thị thao tác từ chối khi `canDecline` đúng và mã bước vẫn khớp.

SOS khẩn cấp do người dùng bấm nút có vòng đời riêng. Tác vụ định kỳ mặc định kiểm tra mỗi 5 giây. Khi chưa có người trực hoặc khi đã quá hạn tiếp nhận trên cảnh báo gốc (mặc định 300 giây), hệ thống gửi một cảnh báo `SOS_ESCALATED` đến các admin đủ điều kiện. Admin có thể tiếp nhận sự cố. Việc chuyển cấp không xác nhận robot đã đến, không tạo bằng chứng bàn giao hàng và không cấp quyền mở ngăn cho admin.

Trong thư mục backend, chạy `mvn -Poperations-tests test` để kiểm tra giao hàng, SOS và tuần tra bằng dữ liệu mô phỏng. Các kiểm tra thực tế về động cơ, cảm biến dừng, camera, loa và cơ cấu khóa cần được thực hiện riêng trước khi vận hành.

## Bật trên hệ thống

Nạp các migration Flyway đến V79 và cài Pi có capability `delivery-sos-handover-v1` với chính sách `STAFF_VERIFIED`. Admin tạo bản nháp bằng `POST /api/v1/admin/workflows/staff-phone-delivery-draft` và `POST /api/v1/admin/workflows/staff-face-delivery-draft`, rồi gọi `POST /api/v1/admin/workflows/{id}/publish` cho từng bản. Job tạo sau khi publish sẽ dùng mẫu mới khi chọn được robot phù hợp.
