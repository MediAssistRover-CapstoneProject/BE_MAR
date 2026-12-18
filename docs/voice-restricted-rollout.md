# MAR | Cảnh báo vùng cấm và lời báo đến đích

## Triển khai

1. Cập nhật BE trước. Đưa cả mã mới, cấu hình và hai bản hợp đồng MQTT vào bản build. Kiểm tra dịch vụ đang nhận phiên MQTT và SSE. Thay đổi này không cần migration.
2. Cập nhật app staff. Kiểm tra nhân viên đã đăng nhập, đang trực SOS và được phân công đúng bản đồ. Khi app đang mở, dùng SSE với Bearer token. Bật chuyển tiếp luồng SSE trên reverse proxy và tắt bộ đệm cho đường dẫn này. Nếu mất kết nối, app nối lại và đối soát bằng REST.
3. Cập nhật Pi lúc stack dừng. Đưa cả các module mới được import, đặc biệt `live_location.py`, vào bản cài. Khi mở lại phiên, bật `--fall-monitor --restricted-monitor`. Kiểm tra bot đã đồng bộ bản đồ, vùng KEEP_OUT, camera RGB và depth, pose và hồ sơ navigation. Không đổi AMCL, tốc độ MOVE hoặc cấu hình loa để thử tính năng này.
4. Kiểm tra trên mô hình với người giám sát. Đối chiếu thời điểm nhận ở điện thoại với mốc BE và Pi khi đồng hồ đã đồng bộ. Một yêu cầu được BE nhận chưa chứng minh điện thoại đã hiện thông báo.

## Vùng cấm

| Tình huống | Kết quả cần thấy |
|---|---|
| Có khung và khoảng cách, thiếu một mắt cá hoặc không chiếu được lên map | Không tạo cảnh báo vùng cấm từ độ sâu đơn lẻ. |
| Đứng sát biên | Video có thể hiển thị VERIFYING. Chưa gửi nghi ngờ nếu chân chưa vào đủ sâu. |
| Mẫu hợp lệ đầu tiên | Cần cả hai mắt cá, ít nhất một chân vào sâu 2 cm theo mặc định. Pi gửi thông báo tạm bất đồng bộ. BE kiểm tra lại thiết bị, phiên, bản đồ, vị trí và vùng. App đang mở hiện thẻ vàng SUSPECTED khi có dữ liệu kịp thời. Chưa tạo sự cố hoặc giữ robot. |
| Ra ngoài, mất điều kiện, đổi đối tượng hoặc đổi phiên | Pi yêu cầu gỡ thông báo tạm. Thẻ hết hạn tối đa 5 giây tính từ lúc chụp. |
| Hai mẫu mới liên tiếp hợp lệ | Cùng đối tượng, vùng và ngữ cảnh. RGB và depth đều có timestamp mới, cách nhau tối đa 1 giây. Pi gửi sự kiện chính thức độc lập với việc gửi mẫu đầu. BE kiểm tra, chống trùng và giữ robot theo quy tắc hiện có. Sau commit, BE gỡ thông báo tạm và yêu cầu cập nhật hộp thư ngay. |
| Sự kiện chính thức đến trước thông báo tạm | Không hiện lại thẻ vàng do gói cũ đến muộn. Có thể chỉ thấy cảnh báo chính thức. |
| Giao dịch BE thất bại hoặc staff hết ca | Không phát cảnh báo chưa commit. Xác minh lại quyền theo tài khoản, ca trực và bản đồ. |

Trên Pi, đường dẫn cấu hình là `ai.patrol_fall.restricted_monitor`. Đặt `confirm_sec` bằng 0 để dùng hai mẫu mà không chờ thêm. Giá trị dương trong file hiện hữu vẫn có hiệu lực. Đặt `preview_enabled` bằng false để tắt riêng thông báo tạm. Giữ khoảng chống lặp cảnh báo chính thức mặc định 30 giây. Pi gửi tối đa một thông báo tạm cho mỗi vùng trong 5 giây và tạm ngưng 5 phút nếu API này trả 404 hoặc 405.

### API

Các đường dẫn bên dưới dùng tiền tố `/api/v1`.

| Phương thức và đường dẫn | Đối tượng và dữ liệu |
|---|---|
| `POST /pi/restricted-zone-observations` | Thiết bị dùng cùng cấu trúc yêu cầu với sự kiện xác nhận. `eventId` của mẫu đầu là `observationId`. Phản hồi `eligible` chỉ cho biết đủ điều kiện xem xét. |
| `POST /pi/restricted-zone-observations/{id}/clear` | Thiết bị gỡ mẫu tạm theo ID, gửi `{}`. |
| `POST /pi/restricted-zone-events` | Sự kiện đã xác minh với ID riêng. Dùng lại ID của sự kiện khi thử lại. |
| `GET /staff/notifications/events?includePatrol=true` | SSE cho staff. `restricted-observations` trả danh sách tạm hiện tại, kể cả `[]`. `alerts` làm app cập nhật ngay danh sách sự cố có quyền xử lý. BE vẫn đối soát mỗi 2 giây. |
| `GET /staff/notifications/restricted-observations` | Staff lấy lại danh sách nghi ngờ nếu SSE gián đoạn. |
| `POST /staff/notifications/restricted-push` | App native gửi `{"token":"<ExpoPushToken>"}`. Đọc cờ `registered` trong phản hồi. |
| `DELETE /staff/notifications/restricted-push` | Hủy đăng ký của phiên hiện tại khi đăng xuất. |

Mỗi dòng trong `restricted-observations` có `observationId`, `robotId`, `mapId`, `zoneId`, `zoneName`, `trackId`, `status`, `observedAt` và `expiresAt`. Chỉ sự cố chính thức mới đi vào lịch sử và luồng xử lý của staff.

### Push khi ứng dụng chạy nền

Push mặc định tắt. Khi bật, BE chỉ gửi cảnh báo đã xác nhận cho người được phân công còn quyền trực. Nội dung chung, không kèm hình, tọa độ hoặc danh tính. Thông báo nghi ngờ chỉ dành cho app đang mở.

- BE dùng `RESTRICTED_PUSH_ENABLED=true`. Nếu dịch vụ Expo yêu cầu xác thực, cung cấp `EXPO_PUSH_ACCESS_TOKEN` qua kho bí mật phía BE.
- App dùng HTTPS, `EXPO_PUBLIC_RESTRICTED_PUSH=true` và project ID của EAS trong cấu hình hoặc `EXPO_PUBLIC_EAS_PROJECT_ID`. Chuẩn bị thông tin xác thực Android hoặc iOS, build lại ứng dụng native và cấp quyền trên máy thật theo [hướng dẫn Expo](https://docs.expo.dev/push-notifications/push-notifications-setup/).
- Đăng ký gắn với phiên đăng nhập. BE lưu đăng ký và mẫu nghi ngờ trong bộ nhớ từng tiến trình. Khi BE khởi động lại, mở lại app để đăng ký. Nếu dùng nhiều bản sao BE, cần lưu chung danh sách và phân phối sự kiện giữa các tiến trình.
- Log `RESTRICTED_PUSH` ghi kết quả tiếp nhận yêu cầu. Bản này chưa tra cứu biên nhận cuối. Xem [phân biệt ticket và receipt của Expo](https://docs.expo.dev/push-notifications/sending-notifications/).

## Lời báo khi tới đích

Sau khi MOVE thực sự bắt đầu và giao dịch thành công, BE dùng một luồng nền để tìm bước kế tiếp. Chỉ chuẩn bị lời nói khi xác định được duy nhất nhánh thành công mặc định đến INTERACT/SPEAK, giải được câu từ tham số đã biết và job còn hợp lệ. Nếu đích do nhóm chọn, kiểm tra kết quả bộ chọn có gắn với MOVE này. Bỏ qua nhánh chưa rõ hoặc đã có yêu cầu hủy, tạm dừng.

BE dùng chung cache WAV và yêu cầu tổng hợp đang chạy. Pi không tải trước WAV trong MOVE. Khi bước SPEAK được phép chạy, Pi lấy WAV qua `POST /api/v1/pi/speech/synthesize`, chuẩn bị âm thanh rồi mới lấy khóa loa. Giữ quyền ưu tiên SOS. Chưa có cơ chế ngắt tức thì một câu đã phát ra loa.

Pi hỗ trợ SPEAK báo `speak-start-commit-v1` trong HELLO. Khi hai phía hỗ trợ, BE gửi `startMode=ACCEPT_AND_START`. Pi gửi COMMAND_ACK có dữ liệu bắt đầu và chờ EVENT_ACK thành công trước khi thực thi. Khi không có thỏa thuận, giữ hai lượt như cũ. Lệnh hết hạn, mất kết nối hoặc hủy trong khi chờ phải không phát lời báo đến.

Đặt `TTS_ARRIVAL_PREWARM=false` để tắt chuẩn bị sớm mà giữ lời báo thông thường. Khi bật cùng TTS, câu chưa có trong cache có thể dùng hạn mức tổng hợp, kể cả nếu MOVE sau đó bị hủy. Tính năng không thay đổi ưu tiên MOVE hay các bước mở thùng.

## Kiểm tra hợp đồng MQTT trên máy

Chạy Maven với `-Dmaven.test.skip=false -DskipTests=false -Dtest=SpeechDispatchContractTest test` trong repo BE. Bài kiểm tra chạy cả hai chế độ và ghi lệnh SPEAK mẫu cho Pi mới vào `target/contracts/speech-command.json`. Đặt biến môi trường `MAR_BE_SPEECH_FIXTURE` bằng đường dẫn tuyệt đối đến tệp này trước khi chạy `tools/test_speech.py` trong thư mục Pi. Bài `test_be_exported_speech_command` kiểm tra nội dung lệnh do Java tạo bằng bộ kiểm tra Python. Bài này không phát âm thanh hoặc gửi MQTT thật.

## Đo sau khi cài

| Log | Cách đối chiếu |
|---|---|
| `RESTRICTED_VERIFIED` và `RESTRICTED_REVIEW_REQUESTED` | Ghép cùng event. Đo khoảng giữa hai mẫu bằng `sample_span_ms`, thời gian chờ BE bằng `be_ack_ms`. Ghi thêm lúc app hiển thị. |
| `RESTRICTED_PREVIEW_SKIPPED` và `RESTRICTED_REPORT_UNCONFIRMED` | Tách lỗi gửi thông báo tạm với lỗi gửi cảnh báo chính thức. |
| `ARRIVAL_TTS` | BE ghi trạng thái chuẩn bị câu nói và thời gian xử lý. So sánh câu mới với câu có sẵn. |
| `STEP_START_TIMING` | Kiểm tra chế độ bắt đầu và hai trường thời gian ACK trên Pi. |
| `SPEECH_TIMING` | Tách thời gian lấy WAV, chuẩn bị, chờ khóa loa và phát. Đối chiếu tuổi scan, TF và nhịp điều khiển trong cùng phiên. |
