# MAR • Định vị, MOVE và xử lý SOS trên Pi

Bản chuẩn bị ngày 14/12/2026 cho MentorPi M1 Mecanum. Mã Pi và BE được kiểm thử trên máy phát triển. Không có bước nào trong bộ cài tự khởi động ROS, gửi lệnh bánh, tạo sự cố, push Git hoặc sửa workflow đã phát hành.

## 1. Thứ tự cập nhật

1. Để robot đứng yên, hoàn tất công việc đang giữ robot, đóng phiên map cũ và dừng stack. Kiểm tra không còn hàng trong ngăn trước buổi thử điều hướng.
2. Cài Pi trước vì MOVE của BE mới có thể gửi thêm `max_angular_speed_rps`. Bản Pi mới chỉ gửi các trường chất lượng mở rộng khi BE công bố `localizationMetrics`.
3. Push bản BE từ `C:\GitHub\BE_MAR` khi bạn sẵn sàng. Kiểm tra `git status --short` để đưa cả các file test mới và `scripts/check-navigation-ui.cjs` vào commit. Chờ CI và kiểm tra dịch vụ trước khi mở phiên mới. Tải lại `mapping.html` bằng Ctrl+F5.
4. Nếu sử dụng mẫu dẫn đường giọng nói, chuẩn bị mẫu mới trên trang HTML sau khi cập nhật. Các job và workflow đã phát hành vẫn giữ tham số riêng.

### Chuyển gói từ Windows

Thay IP và tài khoản nếu Pi đã đổi mạng. Gói chỉ có mã, manifest và hướng dẫn. Giữ nguyên cấu hình thiết bị, mật khẩu và bản đồ trên Pi.

```powershell
$ipPi = '192.168.1.239'
$zip = "$env:USERPROFILE\Downloads\MAR_Navigation_SOS_20261214.zip"
Get-FileHash -Algorithm SHA256 -LiteralPath $zip
scp $zip "pi@${ipPi}:/home/pi/"
ssh "pi@$ipPi"
```

Trong terminal Pi, kiểm tra tên container và chép gói vào container đang chạy. Stack MAR bên trong vẫn phải dừng.

```bash
sudo docker ps --format '{{.Names}}'
sudo docker cp /home/pi/MAR_Navigation_SOS_20261214.zip MentorPi:/tmp/mar-nav.zip
sudo docker exec -it -u ubuntu MentorPi bash
```

Trong container, chạy kiểm tra trước khi ghi.

```bash
cd /home/ubuntu/mediassist-mqtt-2026-10-08
S=$(mktemp -d)
pi/.venv/bin/python -m zipfile -e /tmp/mar-nav.zip "$S"
pi/.venv/bin/python "$S/mar-nav/install_move_update.py" --package "$S/mar-nav"
```

Chỉ chạy lệnh dưới nếu thấy `DRY_RUN` và muốn áp dụng các giới hạn mới. Bước áp dụng kiểm tra thêm Linux, thư viện Nav2 và NumPy.

```bash
pi/.venv/bin/python "$S/mar-nav/install_move_update.py" --package "$S/mar-nav" --apply
```

- `MOVE_UPDATE_APPLIED` cho biết file và cấu hình đã qua kiểm tra sau ghi. Chạy lại trên cùng phiên bản sẽ nhận `ALREADY_INSTALLED`.
- `BASELINE_MISMATCH` chỉ rõ file trên Pi khác bản được xét duyệt. Giữ nguyên file đó để đối chiếu. `STOP_ROBOT_STACK_FIRST` yêu cầu dừng tiến trình MAR. Gói này dùng để nâng cấp hệ thống MAR đã có các module giám sát Ken, depth, tuần tra và Nav2.
- Sao lưu nằm tại đường dẫn `BACKUP` dưới `pi/state/patch-backups/move-*`. Giữ riêng vì có cấu hình thiết bị. Khi bước ghi hoặc kiểm tra thất bại, bộ cài thử phục hồi ngay. Nếu báo `ROLLBACK_INCOMPLETE`, giữ stack dừng và đối chiếu từng file với thư mục sao lưu.
- Muốn thử lại kiểu di chuyển cũ trong một phiên, thêm `--travel-policy FORWARD_PATH --arrival-mode POSITION_THEN_SPIN` vào lệnh mở phiên nếu đã cài plugin tương ứng. Lựa chọn này chỉ thay đổi chính sách lái và hướng đích, không hoàn tác giới hạn phần cứng.

## 2. Định vị và thao tác HTML

Mở `/mapping.html`, chọn robot và bản đồ đã lưu. Đánh dấu **Tự tìm vị trí khi mở phiên mới** trước khi mở phiên. Đặt robot đứng yên ở nơi LiDAR thấy được nhiều mặt tường có khoảng cách khác nhau. Trang tạo lệnh cho đúng session. Nếu muốn dùng giọng nói, giám sát té ngã và vùng cấm, bật tùy chọn thêm ba cờ trước khi sao chép lệnh. Thao tác này không khởi động lại phiên đang chạy.

```bash
cd /home/ubuntu/mediassist-mqtt-2026-10-08
zsh tools/navigation_session.zsh --session-id <UUID_PHIEN> --voice-chat --fall-monitor --restricted-monitor
```

Thay `<UUID_PHIEN>` bằng UUID từ trang. Dùng đúng cấu hình hình học đã hiệu chuẩn. Nếu gắn thùng, chọn `--load-profile cargo` khi cấu hình mặc định khác. Cần cấu hình sẵn camera, dịch vụ AI, mic, loa và token để dùng các cờ giám sát.

- `GLOBAL` so khớp LiDAR trên vùng trống của bản đồ, kiểm tra tia có đi xuyên tường hay không, loại vị trí mơ hồ. Vị trí cũ chỉ là một ứng viên cùng mã robot, bản đồ, hash và frame. Không ghi sẵn tọa độ phòng.
- Hai kết quả từ hai scan riêng phải khớp trong 6,5 cm và 0,09 rad. Sau đó AMCL xác minh cùng TF, odom, mức khớp scan và độ tập trung hạt. Cửa sổ nhanh cần tối thiểu 8 scan theo cấu hình mặc định và 1,5 giây ổn định với bằng chứng mạnh. Cửa sổ thông thường là 3 giây. Tổng thời gian còn gồm nạp map, dò vị trí, mạng và chờ dữ liệu.
- `SCAN_AMBIGUOUS` hoặc `SCAN_INSUFFICIENT` kéo dài thì bật **Chấm vị trí và kéo hướng thủ công khi robot đứng yên**, nhấn vào tâm robot trên map và kéo về phía trước, chọn **Gửi vị trí khởi tạo cho AMCL**. Có thể nhập X, Y và góc theo độ. Chờ `READY` đúng phiên và đúng hướng trước khi giao việc. Có thể yêu cầu tự tìm lại khi rảnh.
- Nếu đang MOVE mà vị trí nhảy, Pi giữ dừng và cần xác minh lại. Chỉ khi BE có bằng chứng dừng vật lý, đúng phiên, Pi rảnh, odom mới và không có lệnh xung đột mới xét dò lại một lần cho MOVE đủ điều kiện ở chế độ GLOBAL. Nếu không tự chốt được, dùng SEED khi BE cho phép. Sau khi xác minh, kiểm tra profile, thiết lập đường đi mới và thử lại bước còn hạn. `RECOVERY_REQUIRED` vẫn cần quy trình recovery riêng.
- BE gửi thay đổi phiên qua MQTT. Pi ưu tiên MQTT và dùng HTTPS dự phòng. Trang nhận hướng dẫn qua SSE, dự phòng bằng REST khi có tuyến. Không dùng vị trí cũ đang lưu để cho phép chạy.

## 3. API và tốc độ

Dùng tài khoản ADMIN và Bearer token. Thay các chuỗi trong ngoặc nhọn bằng UUID thật. Mở phiên qua `POST /api/v1/robots/{robotId}/navigation-session`.

```json
{"mapId":"<mapId>","durationSec":7200,"initializationMode":"GLOBAL"}
```

Đọc phiên bằng GET cùng đường dẫn. Khởi tạo lại bằng `POST /api/v1/robots/{robotId}/navigation-session/initialization`. Với chấm tay dùng tọa độ thực theo mét và góc radian. Mẫu sau chỉ minh họa định dạng.

```json
{"sessionId":"<sessionId>","mode":"SEED","xM":0.15,"yM":-0.35,"yawRad":1.57}
```

Khi robot rảnh có thể yêu cầu tìm tự động, bỏ toàn bộ tọa độ gợi ý.

```json
{"sessionId":"<sessionId>","mode":"GLOBAL"}
```

Tạo tuyến bằng `POST /api/v1/navigation-routes` kèm header `Idempotency-Key` riêng cho mỗi yêu cầu mới. Dùng lại cùng khóa khi gửi lại chính yêu cầu đó. Mẫu đặt `submit=false` để tạo bản nháp. Chỉ dùng `true` khi đã sẵn sàng gửi tuyến.

```json
{
  "robotId":"<robotId>",
  "mapId":"<mapId>",
  "navigationSessionId":"<sessionId>",
  "endpointIds":["<endpointA>","<endpointB>"],
  "maxSpeedMps":0.15,
  "maxAngularSpeedRps":0.40,
  "submit":false
}
```

| Phạm vi | Tiến hoặc lùi | Quay |
|---|---|---|
| Trần trong cấu hình MOVE của Pi sau cài | 0,80 m/s | 1,00 rad/s |
| Tuyến mới trên BE | 0,05–0,60 m/s | 0,10–0,80 rad/s |

Giá trị của BE là trần từng tuyến, không tăng đồng loạt mọi workflow. Tuần tra có trần 0,60 m/s, mặc định 0,25 m/s. Giọng nói mặc định 0,35 m/s, tối đa 0,60 m/s. Lệnh MOVE còn chịu tốc độ vùng, giới hạn phần cứng, khoảng phanh và vật cản. Đi ngang giới hạn 0,15 m/s. DWB có thể chọn lùi nếu đủ khoảng trống. Đích thông thường không bắt xoay đúng yaw, điểm tuần tra vẫn có bước căn hướng. Kiểm tra quãng dừng, trượt bánh, TF và hướng thực ở tốc độ thấp trước khi tăng. Gói chưa có số đo phanh thực tế.

## 4. Giao hàng, tuần tra và SOS

**Giao nhận**. Mẫu giao nhận có nhánh SOS dùng QR người giao trong 120 giây. Xác thực đúng mới mở ngăn, xác nhận hàng theo danh sách, đóng nắp, khóa và kiểm tra khóa. Tại đích, QR hoặc nhận diện mặt người nhận có 30 giây. Sai mã, sai mặt hoặc chưa thấy mặt thì nhắc và thử lại trong thời hạn. Hết hạn hoặc từ chối thuộc nhánh được hỗ trợ khi còn hàng và ngăn đã khóa thì chuyển về SOS nếu đủ điều kiện di chuyển. Đến nơi và xác nhận dừng mới thông báo bàn giao cho ca trực. Staff trực xác thực QR trong 300 giây trước khi mở, lấy hàng rồi đóng và khóa trong cùng workflow. Tra cứu bằng `GET /api/v1/jobs/{id}/delivery-sos-handover`. `RECOVERED_AT_SOS` ghi nhận staff đã xử lý, giao cho người nhận ban đầu vẫn thất bại. Không phát lệnh mở ngăn rời khỏi bước xác thực.

Xác nhận danh sách hàng hiện do người thao tác cung cấp. Phản hồi servo chưa chứng minh ngăn rỗng, có hàng hay khóa cơ đã gài. Phần cứng đề xuất là cảm biến tải trọng với HX711, công tắc nắp và cảm biến chốt. Khi tín hiệu bất thường cần giữ trạng thái chưa xác minh và yêu cầu kiểm tra. Hai siêu âm hai bên thân hiện không đo được hàng trong ngăn.

**Tuần tra**. Yêu cầu tuần tra mới chờ trong hàng đợi nếu robot bận. Yêu cầu đủ ưu tiên được xử lý theo cơ chế tạm dừng. Chỉ chuyển từ `SUSPENDING` sang `SUSPENDED` sau khi có bằng chứng dừng. Chờ giải phóng toàn bộ lý do giữ như SOS, cuộc gọi, giọng nói, job ưu tiên hoặc tạm dừng thủ công. Bộ điều phối kiểm tra hạn, map, pose, profile và MQTT trước khi tiếp tục. `POST /api/v1/jobs/{id}/resume` kèm `{"reason":"Đã kiểm tra và tiếp tục tuần tra"}` chỉ gỡ yêu cầu tạm dừng thủ công.

**SOS y tế** được xử lý riêng với bàn giao hàng tại phòng SOS. Pi gửi sự cố trước và phát lời chờ sau khi BE xác nhận. Pi nhường loa khi đàm thoại ASSIST. Với nghi ngã, nhân viên xem MONITOR và xác nhận hoặc báo nhầm. Nếu hết giờ, bị từ chối hoặc không kết nối được, Pi đọc thông báo tương ứng khi sự cố còn mở. Xem [hợp đồng SOS và cách cấu hình lời chờ](SOS_VOICE_FE.md) trước khi tích hợp HMI và app Staff.

## 5. Kiểm tra sau khi cài

1. Phiên rảnh, robot đứng yên. Đối chiếu X, Y, hướng, `scan_match`, `xy_std_m`, `yaw_std_rad` và `verification_sec`. Thử chấm tay ở phòng đối xứng.
2. Cho đi một tuyến ngắn ở tốc độ thấp trong khu vực trống. Theo dõi chọn lùi, vùng giảm tốc, điểm dừng, độ lệch và phản hồi khi chắn lối. Không nhấc robot đang chạy để thử mất định vị.
3. Trong lượt thử có giám sát, kiểm tra ngắt tuần tra, có xác nhận dừng, một thông báo loa khi rảnh, đúng người nhận thông báo và điều kiện tiếp tục sau khi hết lý do giữ.
4. Dùng hàng mẫu để kiểm tra QR sai, hết hạn tại đích, đường về SOS và bàn giao sau xác thực.

Mô phỏng trên bản đồ `42ed0d96-7814-4c96-9e06-e530c3d109c3` xét 11 điểm × 8 hướng với hai lượt LiDAR tổng hợp có nhiễu. 66/88 trường hợp có hai đề xuất nhất quán, 22 trường hợp hoãn, gồm TIEMCHUNG 8, NHATHUOC 8, TRAMSAC 5, xquang 1. Đây là kiểm tra thuật toán đề xuất vị trí từ hai scan, chưa bao gồm AMCL thật, chuyển động, hiệu chuẩn hoặc độ trễ trên Pi.

