# Ảnh ghi nhận nghi té ngã

Cảnh báo được tạo trước khi tải ảnh. Mỗi sự cố có tối đa một ảnh JPEG, trùng với ảnh Pi gửi cho AI tại thời điểm `detectedAt`. Ảnh không thay thế camera trực tiếp trong thao tác xác nhận.

## Luồng thiết bị

1. Pi gọi `POST /api/v1/pi/fall-events` hoặc `POST /api/v1/pi/patrol-fall-events` như trước.
2. Chỉ khi phản hồi có `incidentId` và `detectionEventId` trùng `eventId` vừa gửi, Pi mới đưa ảnh vào hàng chờ trong RAM. Mỗi ảnh tối đa 256 KiB, tối đa 4 ảnh, hết hạn sau 30 giây. Pi thử tối đa 3 lượt khi có lỗi tạm thời. Khởi động lại sẽ mất ảnh chưa tải xong.
3. Pi gọi `PUT /api/v1/pi/fall-events/{eventId}/snapshot` với Bearer token của thiết bị, `Content-Type: image/jpeg`, `X-Fall-Captured-At` cùng thời điểm ISO 8601 với `detectedAt` và body là các byte JPEG. BE cho tải lần đầu trong 60 giây từ khi nhận sự kiện.

| HTTP | Kết quả |
| --- | --- |
| 204 | Đã lưu hoặc ảnh gửi lại giống hệt ảnh gốc |
| 400 / 415 | Thiếu header, thời gian không hợp lệ hoặc sai kiểu nội dung |
| 401 / 403 | Thiếu xác thực hoặc sai quyền |
| 404 | Không có sự cố phù hợp, thiết bị khác, sự cố đã lưu trữ hoặc ảnh hết hạn |
| 409 | Ảnh gửi lại khác ảnh ban đầu hoặc thời điểm không khớp |
| 413 / 422 | Quá dung lượng, tệp không hợp lệ hoặc quá hạn tải lần đầu |

## Luồng admin

Trong `GET /api/v1/emergency-incidents/{incidentId}`, trường `sourceEvidenceRef` có thể còn null khi thông báo đến trước ảnh. Cập nhật theo danh sách hoặc chi tiết sự cố. Khi lưu ảnh thành công, BE tăng `rowVersion`. Trang `/media-call.html` hiện nút **Xem ảnh lúc ghi nhận nghi ngã** cho ADMIN khi chọn sự cố đang mở có ảnh.

Dùng đường dẫn nội bộ được tạo từ mã sự cố. Không chuyển bearer token tới URL bất kỳ trong phản hồi. Ví dụ với hàm tải file của ứng dụng web.

```js
async function loadFallSnapshot(incident, signal) {
  const path = '/api/v1/emergency-incidents/' + encodeURIComponent(incident.incidentId) + '/snapshot'
  if (incident.sourceEvidenceRef !== path) return null
  return apiRequest(path, { responseType: 'blob', signal })
}
```

`GET /api/v1/emergency-incidents/{incidentId}/snapshot` yêu cầu ADMIN, trả `image/jpeg` và `Cache-Control: no-store, private`. Thu hồi URL tạo bằng `URL.createObjectURL` khi ẩn ảnh, đổi sự cố hoặc đăng xuất. Không dùng API media công khai. Khi ảnh bị lỗi, admin vẫn có thể xem bản đồ và thực hiện các tác vụ SOS.

## Vận hành

- Dùng trường `DetectionEvent.evidence_ref` hiện có. Không cần migration. Ảnh được ghi bằng khóa riêng `documents/fall-evidence/{robotId}/{eventId}.jpg` theo [cấu hình S3](S3_MEDIA.md).
- Giữ prefix này ở chế độ riêng tư. Cấu hình lifecycle riêng cho prefix sau 7 ngày để thu dọn cả object nếu ghi S3 thành công nhưng giao dịch metadata bị gián đoạn. Nếu bật versioning, kiểm tra cả các phiên bản cũ. Không áp dụng quy tắc này lên toàn bộ `documents/`.
- BE từ chối đọc sau 7 ngày tính từ lúc nhận sự kiện. Khi scheduler chạy, tác vụ dọn tối đa 30 ảnh mỗi 15 phút và giữ lại lịch sử sự cố.
- Sau khi triển khai BE, đối chiếu cùng event trong các log `FALL_MONITOR_REVIEW_REQUESTED`, `FALL_SNAPSHOT_UPLOADED`, `FALL_SNAPSHOT_SKIPPED` hoặc `FALL_SNAPSHOT_FAILED`. Ảnh tải lỗi không gửi lại SOS.
- Ảnh riêng tư không có trong các sự cố cũ chưa từng upload. Không gửi ảnh qua MQTT, tải lên LiveKit hoặc dùng lại ảnh kế tiếp.
