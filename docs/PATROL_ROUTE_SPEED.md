# Đổi tốc độ tuyến tuần tra đã lưu

Tuyến có tên dùng `routeId`. Mỗi tuyến lưu danh sách điểm và tốc độ riêng dù có thể dùng chung `workflowId`. Các API bên dưới nhận `Authorization: Bearer <accessToken>`.

## Admin sửa tốc độ

1. Gọi `GET /api/v1/admin/patrol-routes?page=0&size=20` để chọn tuyến. Đối chiếu `inputs.map_id` với map đang hoạt động. Dùng `GET /api/v1/admin/patrol-routes/{routeId}` để đọc dữ liệu mới nhất.
2. Gọi `PATCH /api/v1/admin/patrol-routes/{routeId}/speed` với `Content-Type: application/json`. Ví dụ tăng từ 0,35 lên 0,45 m/s.

```json
{
  "maxSpeedMps": 0.45,
  "expectedMaxSpeedMps": 0.35
}
```

3. Khi nhận HTTP 200, dùng toàn bộ bản ghi trả về để thay bản cũ trên giao diện. Các trường gồm `routeId`, `name`, `workflowId`, `inputs`, `createdAt`. Đọc tốc độ từ `inputs.max_speed_mps`. Thứ tự điểm và số lần lặp được giữ nguyên.

| Trường | Quy tắc |
|---|---|
| `maxSpeedMps` | Bắt buộc, là số từ 0,05 đến 0,60 m/s cho API sửa tuyến. |
| `expectedMaxSpeedMps` | Tùy chọn, nên gửi giá trị vừa đọc để phát hiện người khác sửa cùng lúc. Chấp nhận tốc độ cũ tới 0,60 m/s. |

Gửi lại khi tốc độ đích đã đúng sẽ trả 200. Với 409, tải lại tuyến để người dùng kiểm tra trước khi sửa tiếp. Với 400, kiểm tra JSON và giới hạn. Với 403, kiểm tra quyền ADMIN. Với 404 hoặc 422, kiểm tra tuyến, workflow, map, endpoint và nhóm điểm còn dùng được hay không.

## Tạo lịch từ tuyến mới

Staff tải lại `GET /api/v1/patrol-routes/published?page=0&size=100`, chọn đúng `routeId` và map. Khi tạo lịch qua `POST /api/v1/schedules`, truyền `workflowId` của tuyến và sao chép trọn `route.inputs` vào `inputTemplateJson`. BE so sánh dữ liệu staff gửi với tuyến đã lưu. Nếu dùng bản cũ, yêu cầu có thể bị từ chối. Phiên định vị sẽ được gắn khi chạy.

Lịch đã tạo giữ bản sao tham số, kể cả sau khi tạm dừng và kích hoạt lại. Để thay tốc độ cho các lượt sau của lịch cũ, tạm dừng lịch bằng `POST /api/v1/schedules/{id}/pause`, tạo lịch thay thế với mã mới và kích hoạt qua `POST /api/v1/schedules/{newId}/activate`. Kiểm tra lịch cũ không còn hoạt động để tránh tạo trùng lượt. Job đang chạy hoặc đã xếp hàng giữ tốc độ đã nhận.

## Tạo tuyến mới và chạy một lượt

- `POST /api/v1/admin/patrol-routes` lưu tuyến có tên. Khi tạo tuyến tuần tra V5/V6, đặt tốc độ từ 0,05 đến 0,60 m/s trong `inputs.max_speed_mps`. Mặc định là 0,35 m/s. Chỉ dùng lại `Idempotency-Key` khi gửi lại cùng yêu cầu tạo.
- `POST /api/v1/navigation-routes` tạo yêu cầu đi qua 1–20 endpoint theo thứ tự. Admin cần phiên định vị READY, `Idempotency-Key` mới, và các trường `robotId`, `mapId`, `navigationSessionId`, `endpointIds`. Có thể truyền `maxSpeedMps`, `maxAngularSpeedRps`, `submit` và `note`. Dùng `submit: false` để tạo nháp. Kết quả chứa `workflowId`, `endpointIds` và `request`. Muốn đổi tốc độ cho lần chạy khác, tạo yêu cầu mới.

Mẫu tuần tra V5/V6 cũ có thể còn lưu giá trị mặc định 0,25 trong định nghĩa đã ký. BE áp dụng mặc định 0,35 khi tạo tuyến và hợp nhất đầu vào job nếu thiếu tốc độ. Giá trị được gửi rõ trong đầu vào được giữ nguyên. Hiển thị theo `route.inputs` khi chọn tuyến.

## Giới hạn trên từng thành phần

| Thành phần | Giới hạn vận tốc tịnh tiến |
|---|---|
| API tạo và sửa tuyến tuần tra V5/V6 | 0,05–0,60 m/s |
| FE Web và App | Một số màn hình tuần tra vẫn kiểm tra tối đa 0,35 m/s. Cần cập nhật riêng để dùng toàn bộ khoảng tốc độ của BE. |
| Bước MOVE trên Pi | Tối đa 0,80 m/s theo hợp đồng dữ liệu của Pi |
| Cấu hình phần cứng và Nav2 trên Pi hiện tại | Trần tiến 1,00 m/s |

Vận tốc thực còn phụ thuộc tốc độ mà job yêu cầu, hướng đi, vùng hạn chế, khoảng trống và độ tin cậy của định vị. Nâng trần Pi không tự thay đổi vận tốc của tuyến đã lưu.

Tự quét bản đồ dùng cấu hình riêng trên Pi, `mapping.autonomy.speed_mps` ở mức 0,30 m/s. API `POST /api/v1/jobs/{jobId}/mapping-autonomy` chỉ nhận lệnh bắt đầu, gia hạn hoặc dừng cùng các tham số phiên. Tốc độ quét không lấy từ tuyến tuần tra.
