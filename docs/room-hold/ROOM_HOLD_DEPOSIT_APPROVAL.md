# Xác minh chứng từ khi duyệt giữ phòng

## API và điều kiện duyệt

`POST /api/room-holds/{id}/approve` yêu cầu OWNER đã xác thực. Body giữ nguyên `{"verificationReference":"<mã phiếu Payment>"}`. Khi thành công, phản hồi `200` có lượt giữ `APPROVED`, phòng `RESERVED` và `verificationReference` đã được đối chiếu với Payment. Trường `receiptReference` tùy chọn ở bước tạo lượt giữ vẫn được lưu như trước.

Property khóa phòng rồi khóa lượt giữ, kiểm tra `PENDING_VERIFICATION`, `RESERVED_PENDING` và thời hạn. Property gọi `GET /internal/room-holds/{holdId}/deposit-approval` trực tiếp tới Payment. Payment đọc phiếu thu gốc theo lượt giữ, thông tin xác minh, bàn giao và phân bổ. Property so khớp mã, lượt giữ, phòng, khách hàng và khu trọ. Property kiểm tra lại thời hạn trước khi ghi cả hai trạng thái trong cùng transaction.

Payment yêu cầu số tiền dương và `OWNER_VERIFIED` kèm người và thời điểm xác minh. Phiếu CASH cần xác nhận của CUSTOMER. Với CASH do STAFF thu, bản ghi bàn giao phải ở trạng thái `RECEIVED`, có OWNER nhận, thời điểm đối soát, số tiền, khu trọ và STAFF khớp với phiếu. Phiếu đã hủy, đã chuyển, đã phân bổ hoặc thiếu bằng chứng bị chặn. Rental tiếp tục quản lý việc phân bổ phiếu gốc và top-up vào hợp đồng.

| Kết quả | HTTP trên API duyệt |
| --- | --- |
| Thiếu mã phiếu hoặc mã sai định dạng đầu vào | `400` |
| Thiếu hoặc sai user JWT | `401` |
| User đã xác thực thiếu quyền OWNER | `403` |
| Không tìm thấy lượt giữ | `404` |
| Thiếu phiếu, sai liên kết, phiếu không đủ điều kiện, lượt giữ hết hạn hoặc trạng thái không cho phép duyệt | `409` |
| Thiếu cấu hình Workload, Auth hoặc Payment gián đoạn, upstream từ chối xác thực hoặc sai contract | `503` |

Các request đồng thời được tuần tự hóa theo thứ tự khóa phòng rồi lượt giữ. Sau khi duyệt thành công, request lặp trả `409`. Sau `503`, có thể thử lại khi dịch vụ phục hồi và lượt giữ còn hạn.

Public API `rental-eligibility` vẫn dùng user JWT và kiểm tra quyền qua Property. Endpoint nội bộ cho duyệt giữ phòng chỉ đọc phiếu gốc theo lượt giữ. Endpoint xác minh Settlement tiếp tục hỗ trợ phiếu gốc và top-up theo ID chứng từ.

## Workload Identity và triển khai

| Service | Cấu hình cần có |
| --- | --- |
| Auth | `WORKLOAD_AUTH_ENABLED=true`, issuer và signing key theo hướng dẫn Workload Authentication. Bật `WORKLOAD_AUTH_PROPERTY_PAYMENT_HOLD_APPROVAL_ENABLED=true` và cấp BCrypt hash qua `WORKLOAD_AUTH_PROPERTY_PAYMENT_HOLD_APPROVAL_SECRET_HASH`. |
| Payment | Bật `WORKLOAD_PAYMENT_HOLD_APPROVAL_ENABLED=true`. Đặt `PAYMENT_WORKLOAD_ISSUER` trùng issuer Auth và `PAYMENT_WORKLOAD_JWKS_URL` trỏ tới `/oauth2/jwks` của Auth nội bộ. |
| Property | Cấp secret qua `WORKLOAD_PROPERTY_HOLD_APPROVAL_CLIENT_SECRET` và đặt `WORKLOAD_PROPERTY_HOLD_APPROVAL_AUTH_BASE_URL`, `WORKLOAD_PROPERTY_HOLD_APPROVAL_PAYMENT_BASE_URL` theo địa chỉ nội bộ. Mặc định local lần lượt là `http://localhost:8081` và `http://localhost:8089`. |

Property lấy JWT từ `POST /oauth2/token` bằng `client_credentials`. Payment xác minh JWT qua JWKS với audience `payment-service` và yêu cầu đồng thời client `property-payment-hold-approval` cùng scope `payment.room-hold-deposits.read`. Gateway chặn namespace `/internal`. Dùng HTTPS ngoài loopback và cấp secret qua cấu hình riêng của từng service. [Hướng dẫn cấu hình Workload Authentication](../setup/WORKLOAD_AUTHENTICATION_TESTING.md)

Triển khai Auth, Payment rồi Property. Kiểm tra kết nối nội bộ và đăng ký Eureka trước khi dùng OWNER gọi API qua Gateway. Có thể khởi động từng module qua IDE hoặc Maven Wrapper với cấu hình môi trường tương ứng.

```powershell
.\service-registry\mvnw.cmd -pl auth-service spring-boot:run
.\service-registry\mvnw.cmd -pl payment-service spring-boot:run
.\service-registry\mvnw.cmd -pl property-service spring-boot:run
```

Nghiệm thu bằng lượt giữ thử còn hạn, phiếu đã xác nhận và xác minh, có bàn giao đã đối soát nếu STAFF thu CASH. Sau khi duyệt qua Gateway, đọc lại trạng thái lượt giữ và phòng. Kiểm tra Gateway trả `403` với endpoint nội bộ Payment. Schema hiện tại đáp ứng luồng này.

## Ranh giới nhất quán

Payment đọc trạng thái phiếu, xác nhận, bàn giao và phân bổ trong cùng truy vấn. Property ghi kết quả trong transaction cục bộ. Hiện chưa có API hủy hoặc hoàn tiền trực tiếp cho phiếu gốc thuộc lượt giữ đang chờ. Các thao tác xác minh, xác nhận và bàn giao hiện tại bổ sung bằng chứng theo chiều tiến. Thay đổi ngoài luồng, chẳng hạn sửa trực tiếp database, vẫn có thể xảy ra giữa lúc đọc Payment và commit Property. Nếu mở thêm luồng vô hiệu hóa phiếu đang chờ, cần phối hợp chuyển trạng thái với bước duyệt theo phiếu tại Payment. Phân bổ tiền cọc tiếp tục thuộc transaction và quy tắc duy nhất của Rental.

## Phiếu lịch sử thiếu vai trò thu tiền

Finance V4 để `collected_as` là `NULL` cho phiếu cũ. Quy tắc duyệt tiếp tục từ chối nguồn thu chưa được xác minh, kể cả chuyển khoản. Các truy vấn dưới đây dùng tài khoản chỉ đọc trên từng schema hoặc replica được cấp quyền. Đối chiếu theo `hold_id`, `room_id`, `property_id` ngoài cơ sở dữ liệu. Báo cáo rà soát chỉ cần các mã nghiệp vụ và trạng thái.

Trên Payment, lấy danh sách phiếu thiếu vai trò thu tiền.

```sql
SELECT r.id AS receipt_id, r.hold_id, r.room_id, r.property_id,
       r.payment_method, r.status, r.amount,
       (r.owner_verified_by IS NOT NULL AND r.owner_verified_at IS NOT NULL) AS owner_verified,
       (r.customer_confirmed_at IS NOT NULL) AS customer_confirmed,
       EXISTS (
           SELECT 1 FROM deposit_allocations a WHERE a.receipt_id = r.id
       ) AS has_payment_allocation
FROM deposit_receipts r
WHERE r.collected_as IS NULL
ORDER BY r.hold_id;
```

Trên Property, lấy các lượt giữ đang chờ và còn thời gian xử lý. `expires_at` lưu giờ Việt Nam dưới dạng `DATETIME`.

```sql
SELECT LOWER(BIN_TO_UUID(h.id)) AS hold_id,
       LOWER(BIN_TO_UUID(h.room_id)) AS room_id,
       LOWER(BIN_TO_UUID(r.property_id)) AS property_id,
       h.expires_at
FROM room_holds h
JOIN rooms r ON r.id = h.room_id
WHERE h.status = 'PENDING_VERIFICATION'
  AND r.status = 'RESERVED_PENDING'
  AND h.expires_at > UTC_TIMESTAMP(6) + INTERVAL 7 HOUR
ORDER BY h.expires_at;
```

Giao của hai kết quả xác định hồ sơ cần ưu tiên. Đối chiếu phiếu gốc có chữ ký, nhật ký thu tiền, phân công tại thời điểm thu và chứng từ giao nhận. Vai trò hiện tại và người xác minh không chứng minh vai trò lúc thu. Chuyển hồ sơ đã có bằng chứng cho người có thẩm quyền phê duyệt phương án xử lý có lưu vết. Hồ sơ chưa đủ bằng chứng tiếp tục bị chặn. Các bước này không tự sửa hoặc backfill dữ liệu.

## Vị trí lấy Workload JWT

Giữ nguyên thứ tự lấy token trong lần hardening này. Làm nóng cache trước khi lấy khóa chưa loại được lần gọi Auth dưới khóa vì token có thể hết hạn hoặc bị từ chối sau thời gian chờ. Lấy token trước mọi kiểm tra trạng thái còn có thể trả `503` thay cho `404` hoặc `409` khi Auth gián đoạn.

Phương án cần xác minh tiếp là tách bước lấy credential sau xác thực OWNER, rồi chuyển credential có thời hạn vào transaction duyệt. Transaction vẫn khóa phòng trước, khóa lượt giữ sau, đọc chứng từ Payment dưới khóa và kiểm tra lại thời hạn trước khi ghi. Cần chốt thứ tự ưu tiên lỗi và kiểm thử Auth gián đoạn, token hết hạn khi chờ khóa, cạnh tranh cùng phòng và khả năng thử lại. Sau hardening, Hibernate flush lượt giữ trước khi Room trở thành dirty. Cả hai lần ghi vẫn dùng cùng transaction.

## API Approval Readiness

`GET /api/room-holds/{id}/approval-readiness` trả điều kiện duyệt tại thời điểm đọc. Gọi qua Gateway với user JWT của OWNER. Property đọc phòng và lượt giữ trong transaction read-only thông thường, không lấy pessimistic write lock. Property gọi Payment qua Workload Identity hiện có và dùng cùng quy tắc với POST duyệt. Phản hồi thành công có `Cache-Control: no-store`.

Ví dụ khi đủ điều kiện.

```json
{
  "holdId": "11111111-1111-4111-8111-111111111111",
  "roomId": "22222222-2222-4222-8222-222222222222",
  "expiresAt": "2026-12-30T18:30:00+07:00",
  "eligible": true,
  "reasonCode": "ELIGIBLE",
  "verificationReference": "DC-33333333-3333-4333-8333-333333333333"
}
```

Ví dụ khi còn điều kiện nghiệp vụ chưa đạt. Phản hồi chỉ có `verificationReference` khi `eligible=true` và `reasonCode=ELIGIBLE`.

```json
{
  "holdId": "11111111-1111-4111-8111-111111111111",
  "roomId": "22222222-2222-4222-8222-222222222222",
  "expiresAt": "2026-12-30T18:30:00+07:00",
  "eligible": false,
  "reasonCode": "CASH_HANDOVER_NOT_RECONCILED"
}
```

| reasonCode | eligible | Ý nghĩa |
| --- | --- | --- |
| `ELIGIBLE` | true | Có thể gửi mã phiếu từ phản hồi để duyệt. |
| `HOLD_EXPIRED` | false | Lượt giữ đã hết hạn. |
| `HOLD_NOT_APPROVABLE` | false | Trạng thái lượt giữ không cho phép duyệt, kể cả đã duyệt hoặc đã sử dụng. |
| `ROOM_NOT_RESERVED_PENDING` | false | Phòng không ở trạng thái chờ xác minh. |
| `RECEIPT_NOT_FOUND` | false | Chưa có phiếu thu gốc cho lượt giữ. |
| `RECEIPT_NOT_OWNER_VERIFIED` | false | Chưa có xác minh tiền thực nhận của OWNER. |
| `CUSTOMER_CONFIRMATION_REQUIRED` | false | Khách chưa xác nhận giao tiền mặt. |
| `CASH_HANDOVER_REQUIRED` | false | Chưa có yêu cầu bàn giao phù hợp cho tiền mặt do STAFF thu. |
| `CASH_HANDOVER_NOT_RECONCILED` | false | Đã lập bàn giao nhưng chưa có bằng chứng OWNER đối soát nhận đủ. |
| `UNKNOWN_COLLECTOR_ROLE` | false | Payment chưa xác định được vai trò tại thời điểm thu. |
| `RECEIPT_NOT_USABLE` | false | Phiếu sai dữ liệu, đã hủy, đã sử dụng hoặc có bản ghi phân bổ. |
| `RECEIPT_HOLD_MISMATCH` | false | Phiếu không khớp khu trọ, phòng, khách hàng hoặc lượt giữ. |

`200` dùng cho kết quả nghiệp vụ. `400` cho ID sai định dạng, `401` cho user JWT thiếu hoặc không hợp lệ, `403` cho tài khoản không phải OWNER và `404` khi không tìm thấy lượt giữ. Auth hoặc Payment gián đoạn, từ chối xác thực workload hoặc trả sai contract dẫn tới `503`. FE cần chặn thao tác khi gặp mã lạ hoặc dữ liệu thiếu, rồi kiểm tra lại readiness ngay trước khi gửi POST.

`POST /api/room-holds/{id}/approve` vẫn dùng body `{"verificationReference":"<mã từ readiness>" }`. Kết quả đọc không giữ chỗ cho lần ghi. POST kiểm tra lại dữ liệu Payment và hạn giữ dưới khóa, trả `409` nếu điều kiện đã thay đổi. Khi triển khai, khởi động Payment với contract nội bộ mới trước Property rồi mới phát hành FE. Dùng lại client, scope và credential đã cấu hình, còn endpoint Payment tiếp tục nằm ngoài Gateway.
