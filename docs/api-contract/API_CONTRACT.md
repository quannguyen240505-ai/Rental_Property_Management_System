# API CONTRACT — TOÀN NHÓM

**Dự án:** Rental Property Management System — SOA  
**Cập nhật:** 09/12/2026 — Workload Authentication cho Auth Service\
**Base URL dự kiến qua API Gateway:** `http://localhost:8080` (chưa xác nhận chạy tích hợp Gateway)  
**Auth Service đang kiểm thử trực tiếp:** `http://localhost:8081`  
**Quy ước:** API nghiệp vụ dùng `/api/...`. API nội bộ Auth gồm `/internal/auth/introspect` và `/internal/auth/owner`.

> **Định nghĩa trạng thái:** `AUTH-TESTED` = có source trên `feature/auth-service` và đã được kiểm thử Postman trong môi trường local; `W1-CODE` = ghi nhận có code từ tài liệu tuần 1, chưa xác minh tích hợp trong lần cập nhật này; `DESIGN` = API/luồng đề xuất, chưa mặc định coi là triển khai. Kết quả kiểm thử local không phải chứng nhận CI hoặc tích hợp liên service.

## 1. Phân chia service và người phụ trách

| Service / Thành phần | Phụ trách | Trách nhiệm |
|---|---|---|
| `service-registry` (Eureka) | Quân | Đăng ký, khám phá service; không có REST nghiệp vụ `/api` |
| `api-gateway` | Quân | Cổng 8080, routing, kiểm tra JWT ở các route riêng tư |
| `auth-service` | Quân | Đăng ký CUSTOMER, login, JWT, quản lý OWNER/STAFF/TENANT/CUSTOMER, thu hồi token, introspection nội bộ |
| `notification-service` | Quân | Thông báo trong website, tích hợp sự kiện RabbitMQ |
| `property-service` | Thiện | Khu trọ, phòng, giá/ảnh, tin công khai, STAFF theo khu, lịch xem phòng |
| `rental-service` | Sáng | Hồ sơ thuê, hợp đồng, cọc, gia hạn, trả phòng, quyết toán |
| `billing-service` | Quốc | Chỉ số điện/nước, hóa đơn, công nợ, thanh toán thủ công |
| `payment-service` | Quốc | Giao dịch và kết quả thanh toán mô phỏng qua sandbox/test |
| `ai-service` | Quân | Tư vấn thuê trọ theo bộ tài liệu và cung cấp tài liệu tham khảo |
| `frontend` (Angular) | Cả nhóm | Giao diện theo module, gọi API qua Gateway |

## 2. Quy ước chung

- API JSON mặc định `Content-Type: application/json`; tải ảnh dùng `multipart/form-data` nếu triển khai.
- **Actor/role:** `GUEST` là người chưa đăng nhập, **không phải JWT role**. Các enum role của Auth: `OWNER`, `STAFF`, `TENANT`, `CUSTOMER`. `OWNER` là chủ trọ/quản trị; `STAFF` được thao tác theo khu được giao; `TENANT` là người thuê có quyền đối với hợp đồng/dữ liệu của mình; `CUSTOMER` là tài khoản tự đăng ký và **chưa có quyền TENANT**.
- **Đăng ký hiện tại:** `POST /api/auth/register` là **public**, chỉ tạo `CUSTOMER`. `OWNER` chỉ tạo `STAFF` qua `POST /api/users`. Không cho tạo OWNER/TENANT trực tiếp; chuyển CUSTOMER ↔ TENANT đang bị chặn cho đến khi xác minh hợp đồng qua Rental Service. OWNER có thể chuyển CUSTOMER ↔ STAFF theo quy tắc Auth.
- **Phân quyền:** OWNER có quyền quản trị cao nhất và về nghiệp vụ bao gồm khả năng STAFF, nhưng các service vẫn phải định nghĩa policy/role checks phù hợp. STAFF chỉ thao tác `propertyId` được phân công; TENANT chỉ được xem dữ liệu có liên kết đến user của mình. Không tin `userId`, `role` tự gửi từ phía client khi xử lý nghiệp vụ.
- **Property/Viewing còn là DESIGN:** GUEST xem phòng công khai, liên hệ OWNER theo phương án ban đầu; việc bổ sung `CUSTOMER` trong Auth **chưa đồng nghĩa** đã xây API đặt lịch, giữ phòng hoặc ký hợp đồng trực tuyến. Các thay đổi nghiệp vụ này cần thống nhất với SRS và người phụ trách.
- ID là UUID; ngày `yyyy-MM-dd`; tháng hóa đơn `yyyy-MM`; ngày giờ ISO 8601, Auth sử dụng UTC `Instant` (ví dụ `2026-11-21T16:00:00Z`). Tiền là số nguyên VND, không dùng số thực để tính tiền.
- HTTP status thường gặp: `200` đọc/cập nhật; `201` tạo; `202` chấp nhận xử lý; `204` không có nội dung; `400` dữ liệu không hợp lệ; `401` không xác thực/token bị thu hồi; `403` thiếu quyền; `404` không tìm thấy/không trong phạm vi; `409` xung đột trạng thái. Nếu Auth không khả dụng để kiểm tra token, service phải **fail closed**, sử dụng lỗi hạ tầng phù hợp như `503`, không tự cho request đi qua.
- Mỗi service sở hữu database riêng. Property, Rental, Billing, Payment **không truy cập trực tiếp `auth_db`**, cũng không lấy `JWT_SECRET` của Auth. Giao tiếp bằng REST hoặc event có xác thực caller, timeout và xử lý lỗi.

### 2.1. Hợp đồng JWT hiện tại của Auth

- Thuật toán `HS256`, `iss = rental-property-auth`, thời gian hết hạn cấu hình mặc định **30 phút**.
- Claims: `iss`, `sub` (UUID user), `iat`, `exp`, `username`, `roles` (mảng có một giá trị như `["ROLE_CUSTOMER"]`), `tv` (số phiên bản token của user trong database).
- `JwtDecoder` của Auth kiểm tra chữ ký, issuer, thời gian hiệu lực, user tồn tại và `ACTIVE`, `tv` khớp `token_version` hiện tại, role khớp database. Sau logout, đổi/reset mật khẩu, khóa/mở khóa hoặc thay role, token cũ bị thu hồi bằng cách tăng `token_version`.
- Auth cấp JWT bằng `JWT_SECRET`; service khác xác minh tính hiệu lực thông qua **Internal Token Introspection** (mục 3.2), không chỉ decode payload JWT.
- `/actuator/health` là endpoint vận hành, **không thay thế** JWT verification.

## 3. Auth / User — Quân (`auth-service`)

**URL kiểm thử hiện tại:** `http://localhost:8081`. Các URL nghiệp vụ `/api/...` sẽ đi qua Gateway `http://localhost:8080` sau khi cấu hình và kiểm thử routing. Các trạng thái bên dưới dựa trên source `feature/auth-service` và kết quả Postman local của nhóm.

### 3.1. Authentication và User Management

| Method | Path | Quyền | Nội dung | Trạng thái |
|---|---|---|---|---|
| `POST` | `/api/auth/register` | Public | Đăng ký tài khoản role **CUSTOMER** | AUTH-TESTED |
| `POST` | `/api/auth/login` | Public | Login bằng username/password, cấp JWT | AUTH-TESTED |
| `POST` | `/api/auth/logout` | JWT | Thu hồi toàn bộ JWT cũ của tài khoản bằng `token_version` | AUTH-TESTED |
| `POST` | `/api/auth/change-password` | JWT | Đổi mật khẩu, thu hồi JWT cũ | AUTH-TESTED |
| `POST` | `/api/auth/forgot-password` | Public | Trả `202`/thông báo chung, không tiết lộ email có tồn tại | CODE — SMTP NOT RUN |
| `POST` | `/api/auth/reset-password` | Public | Đặt lại mật khẩu bằng reset token một lần, thu hồi JWT cũ | CODE — SMTP NOT RUN |
| `GET` | `/api/users/me` | JWT | Lấy profile của mình | AUTH-TESTED |
| `PATCH` | `/api/users/me` | JWT | Sửa fullName/email/phone của mình | AUTH-TESTED |
| `GET` | `/api/users?role={role}&status={status}` | OWNER | Danh sách; filter `role`/`status` không bắt buộc | AUTH-TESTED |
| `GET` | `/api/users/staff` | OWNER | Danh sách STAFF | AUTH-TESTED |
| `GET` | `/api/users/{id}` | OWNER | Chi tiết user theo UUID | AUTH-TESTED |
| `POST` | `/api/users` | OWNER | **Chỉ tạo STAFF**, không tạo OWNER/TENANT/CUSTOMER | AUTH-TESTED |
| `PUT` | `/api/users/{id}` | OWNER | Sửa thông tin tài khoản không phải OWNER | AUTH-TESTED |
| `PATCH` | `/api/users/{id}/status` | OWNER | `ACTIVE`/`LOCKED`; không áp dụng OWNER | AUTH-TESTED |
| `PATCH` | `/api/users/{id}/role` | OWNER | CUSTOMER ↔ STAFF; TENANT chờ tích hợp Rental | AUTH-TESTED (TENANT bị chặn) |
| `GET` | `/api/users/{id}/role` | OWNER | Trả role hiện tại (enum JSON) | AUTH-TESTED |
| `GET` | `/api/users/{id}/role-history` | OWNER | Lịch sử thay đổi role | AUTH-TESTED |

**Register CUSTOMER** — `POST /api/auth/register`:

```json
{
  "username": "customer_demo",
  "password": "<strong-password>",
  "fullName": "Khách hàng A",
  "email": "customer@example.com",
  "phone": "0900000000"
}
```

HTTP `201` trả `UserResponse` gồm `id`, `username`, `fullName`, `email`, `phone`, `role` (`CUSTOMER`), `status` (`ACTIVE`), `createdAt`, `updatedAt`, **không trả passwordHash**.

**Login** — `POST /api/auth/login`:

```json
{"username":"owner","password":"<password>"}
```

Response HTTP `200`:

```json
{
  "accessToken": "<jwt>",
  "tokenType": "Bearer",
  "expiresAt": "2026-11-21T16:00:00Z",
  "role": "OWNER",
  "userId": "550e8400-e29b-41d4-a716-446655440000"
}
```

**OWNER tạo STAFF** — `POST /api/users`:

```json
{
  "username": "staff_demo",
  "password": "<strong-password>",
  "fullName": "Nhân viên A",
  "email": "staff@example.com",
  "phone": "0900000000",
  "role": "STAFF"
}
```

**Đổi quyền** — `PATCH /api/users/{id}/role`:

```json
{
  "role": "STAFF",
  "reason": "Phân công nhân viên",
  "contractReference": null,
  "contractStatusConfirmed": false
}
```

OWNER được phép chuyển CUSTOMER → STAFF → CUSTOMER; mỗi lần thay role sẽ tăng `token_version` và ghi `role_change_logs`. Chuyển CUSTOMER ↔ TENANT hiện trả HTTP `409`, `code=RENTAL_INTEGRATION_REQUIRED`. Trường `contractStatusConfirmed` từ client **không được coi là bằng chứng đã xác minh hợp đồng**; cấu hình `app.role-management.manual-confirmation-enabled=false` cần tiếp tục giữ trong lúc chưa tích hợp Rental.

**Mẫu lỗi nghiệp vụ Auth:**

```json
{
  "code": "CONFLICT",
  "message": "Username already exists",
  "timestamp": "2026-11-21T16:00:00Z"
}
```

Mật khẩu phải có tối thiểu 10 ký tự, gồm chữ và số; dài tối đa 72 byte UTF-8. Enum trạng thái là `ACTIVE` và `LOCKED`. Reset token có thời hạn 15 phút, lưu hash và dùng một lần. **Luồng gửi Gmail SMTP thực tế chưa được kiểm thử**, không được ghi là PASS.

### 3.2. Internal JWT Introspection (backend-to-backend)

API dùng trong mạng nội bộ để xác nhận User JWT còn hiệu lực, bao gồm trạng thái tài khoản, role và `token_version`. Auth mặc định xác thực caller bằng `X-Service-Key` ở chế độ `LEGACY`.

| Thuộc tính | Contract hiện tại |
|---|---|
| Method | `POST` |
| Path | `/internal/auth/introspect` |
| Dev URL | `http://localhost:8081/internal/auth/introspect` |
| Header nội dung | `Content-Type: application/json` |
| Xác thực service gọi | Một header `X-Service-Key` hoặc một header `Authorization: Bearer <workload-jwt>`, tùy chế độ |
| JSON body | `{"token":"<raw-user-jwt>"}` |
| Caller hợp lệ, User JWT hợp lệ | HTTP `200` + `active: true` |
| Caller hợp lệ, User JWT hết hạn/sai/đã thu hồi | HTTP `200` + `active: false` |
| Service key sai hoặc thiếu ở luồng legacy | HTTP `401` + `INVALID_SERVICE_KEY` |
| Lỗi bearer ở luồng Workload hoặc header xác thực mơ hồ | HTTP `401` + `UNAUTHORIZED` |
| Workload JWT hợp lệ nhưng sai scope hoặc client | HTTP `403` + `ACCESS_DENIED` |
| Body thiếu/rỗng token sau khi xác thực caller | HTTP `400` + `VALIDATION_ERROR` |
| Body JSON sai định dạng sau khi xác thực caller | HTTP `400` + `INVALID_JSON` |

`WORKLOAD_AUTH_INTROSPECTION_MODE` hỗ trợ `LEGACY`, `TRANSITION` và `WORKLOAD_ONLY`. Workload JWT của caller có audience `auth-service` và scope `auth.tokens.introspect`. Auth xác minh chữ ký từ public key đã nạp tại chỗ. Gửi đúng một loại credential trong mỗi request. Xem bảng chế độ và danh sách client trong [Workload Authentication](WORKLOAD_AUTHENTICATION.md).

**Request `LEGACY`**

```http
POST /internal/auth/introspect
Content-Type: application/json
X-Service-Key: <internal-service-secret>
```

```json
{"token":"<raw-user-jwt>"}
```

**Response hợp lệ — HTTP `200`:**

```json
{
  "active": true,
  "userId": "550e8400-e29b-41d4-a716-446655440000",
  "username": "customer_demo",
  "role": "CUSTOMER",
  "expiresAt": "2026-11-21T16:00:00Z"
}
```

**Token không hợp lệ/đã bị thu hồi — HTTP `200`:**

```json
{
  "active": false,
  "userId": null,
  "username": null,
  "role": null,
  "expiresAt": null
}
```

**Service Key sai hoặc thiếu — HTTP `401`:**

```json
{"code":"INVALID_SERVICE_KEY","message":"Invalid internal service credentials"}
```

> **Quan trọng:** `200 + active:false` chỉ nghĩa là Auth xử lý được request introspection, **không xác thực được JWT**. Service gọi phải trả `401` cho client nếu JWT không còn hợp lệ. HTTP `401 INVALID_SERVICE_KEY` là lỗi xác thực *backend gọi Auth*.

**Quy trình xác thực liên service:**

1. Client/Payment chuyển `Authorization: Bearer <user-jwt>` đến service nghiệp vụ khi hành động **thay mặt người dùng**.
2. Service nhận JWT gọi trực tiếp Auth nội bộ bằng `POST /internal/auth/introspect`. Đặt User JWT dạng raw trong body. Dùng `X-Service-Key` hoặc Workload JWT trong `Authorization` để xác thực service theo chế độ triển khai.
3. Nếu `active=true`, dùng `userId` và `role` từ **response của Auth** để kiểm tra quyền nghiệp vụ và quyền sở hữu tài nguyên; không tin dữ liệu role/userId do client tự cung cấp.
4. Nếu `active=false`, từ chối với `401`; nếu token hợp lệ nhưng thiếu quyền, trả `403` (hoặc `404` để tránh lộ tài nguyên theo policy service).
5. Khi Auth timeout/không phản hồi, service **fail closed**, không cho qua xác thực; trả mã lỗi hạ tầng thích hợp, chẳng hạn `503`, đồng thời theo dõi lỗi/timeout.

**Các quy định về khóa và SOA:**

- `JWT_SECRET`: chỉ **Auth Service** giữ để ký/xác minh HS256; không phân phối cho Property/Rental/Billing/Payment.
- `AUTH_INTERNAL_SERVICE_KEY` là shared key riêng tối thiểu 32 byte UTF-8 cho `LEGACY` và `TRANSITION`. Khi migrate, cấp client và secret riêng cho từng service gọi Auth.
- Không đưa hai khóa lên Frontend/Postman Collection public/GitHub; dùng biến môi trường và cơ chế quản lý secret. Không đưa `/internal/auth/introspect` thành route công khai trên Gateway; khi triển khai qua mạng cần network isolation + HTTPS/TLS + hạn chế thời gian chờ và luân chuyển khóa.
- Payment có thể forward Bearer JWT sang Property nếu xử lý thay mặt người dùng; Property **vẫn phải introspect**. Với lời gọi nội bộ không đại diện user hoặc callback của payment provider, dùng cơ chế xác thực service-to-service **riêng**, không mượn JWT của OWNER hoặc người dùng.
- Auth xác thực danh tính/token; **mỗi service vẫn tự kiểm tra authorization nghiệp vụ** (theo tài nguyên/khu/hợp đồng/hóa đơn của người dùng).

### 3.3. Trạng thái kiểm thử Auth

- Auth Regression: **57 request, 104 assertions PASS** tại môi trường local (ngày 21/11/2026, theo báo cáo kiểm thử của nhóm).
- Internal Introspection: **30 request, 64 assertions PASS**, chạy lại thành công hai lượt liên tiếp (ngày 21/11/2026, theo báo cáo kiểm thử của nhóm).
- Collections và environment mẫu được lưu trong thư mục `postman/` ở repository; **không commit** `JWT_SECRET`, `AUTH_INTERNAL_SERVICE_KEY`, JWT thật hoặc mật khẩu OWNER.
- **Chưa kiểm thử** Forgot/Reset Password qua Gmail SMTP thật và end-to-end Payment → Property → Auth. Chưa được xác nhận CI, kiểm thử tải hoặc an ninh môi trường triển khai.

### 3.4. Workload Authentication — Payment → Auth → Billing

Payment dùng ba client OAuth2 có scope riêng để lấy JWT RS256 tại Auth. Billing xác minh JWT qua JWKS nội bộ. Gateway chặn các namespace nội bộ và hai endpoint OAuth2 của Auth. Billing đặt cờ mở API nội bộ ở `false` theo mặc định. Xem [hợp đồng Workload Authentication](WORKLOAD_AUTHENTICATION.md) và [hướng dẫn STS/Postman](../setup/WORKLOAD_AUTHENTICATION_TESTING.md).

### 3.5. OWNER Lookup (backend-to-backend)

`GET /internal/auth/owner` trả HTTP `200` với `{"ownerUserId":"<uuid>"}` khi Auth database có đúng một tài khoản `OWNER` ở trạng thái `ACTIVE`. Client `property-owner-lookup` và `billing-owner-lookup` gửi Workload JWT với audience `auth-service` và scope `auth.owner.read`. Các lỗi nghiệp vụ là `404 OWNER_NOT_FOUND` và `409 OWNER_DATA_CONFLICT`. Auth dùng `401 UNAUTHORIZED` cho credential không hợp lệ và `403 ACCESS_DENIED` cho JWT hợp lệ thiếu quyền. [API Auth nội bộ](WORKLOAD_AUTHENTICATION.md)

## 4. Property / Room / Viewing — Thiện (`property-service`)

### 4.1. Khu trọ, phòng và website công khai

| Method | Path | Quyền | Nội dung | Trạng thái |
|---|---|---|---|---|
| `GET` | `/api/public/rooms` | Public | Danh sách phòng `AVAILABLE` và đã công khai theo mã phòng. Giữ tương thích với caller hiện có | Hiện có |
| `GET` | `/api/public/rooms/{id}` | Public | Chi tiết, ảnh, giá và liên hệ của phòng còn trống và đã công khai | Hiện có |
| `GET` | `/api/public/rooms/search` | Public | Tìm theo từ khóa và ngữ nghĩa, lọc, sắp xếp và phân trang | Phase 3 |
| `GET` | `/api/public/rooms/properties` | Public | Danh sách khu trọ có phòng còn trống và công khai cho bộ lọc | Phase 3 |

Xem input, chế độ tìm và cách tính tổng kết quả ở [Public Room Search](AI_ROOM_SEARCH.md#public-room-search-tại-property).
| `GET` | `/api/properties` | OWNER/STAFF theo khu | Danh sách khu trọ trong phạm vi | DESIGN |
| `POST` | `/api/properties` | OWNER | Tạo khu trọ | DESIGN |
| `PATCH` | `/api/properties/{id}` | OWNER | Sửa thông tin khu trọ | DESIGN |
| `GET` | `/api/rooms` | OWNER/STAFF theo khu | Danh sách phòng quản trị | DESIGN |
| `POST` | `/api/rooms` | OWNER/STAFF theo khu | Tạo phòng trong khu được phép | DESIGN |
| `GET` | `/api/rooms/{id}` | OWNER/STAFF theo khu | Chi tiết phòng quản trị | DESIGN |
| `PATCH` | `/api/rooms/{id}` | OWNER/STAFF theo khu | Cập nhật thông tin/trạng thái phòng theo quy tắc | DESIGN |
| `PATCH` | `/api/rooms/{id}/publication` | OWNER | Đăng/ẩn thông tin phòng trên website | DESIGN |
| `POST` | `/api/rooms/{id}/images` | OWNER/STAFF theo khu | Tải ảnh phòng có kiểm tra dung lượng/loại tệp | DESIGN |
| `GET` | `/api/properties/{id}/pricing` | OWNER/STAFF theo khu | Xem đơn giá áp dụng | DESIGN |
| `PUT` | `/api/properties/{id}/pricing` | OWNER | Cấu hình giá thuê tham chiếu, điện, nước, phí | DESIGN |

**Quy tắc:** Chỉ phòng `AVAILABLE` và được OWNER công khai mới xuất hiện với GUEST. Phòng `OCCUPIED`, `MAINTENANCE` hoặc `INACTIVE` không được hiển thị là phòng còn trống; giá hóa đơn đã phát hành phải dùng snapshot, không truy vấn giá hiện tại để tính lại.

### 4.2. STAFF theo khu và lịch xem phòng

| Method | Path | Quyền | Nội dung | Trạng thái |
|---|---|---|---|---|
| `GET` | `/api/properties/{id}/staff` | OWNER | STAFF đang phụ trách khu | DESIGN |
| `PUT` | `/api/properties/{id}/staff/{staffId}` | OWNER | Giao STAFF cho khu | DESIGN |
| `DELETE` | `/api/properties/{id}/staff/{staffId}` | OWNER | Thu hồi quyền theo khu | DESIGN |
| `GET` | `/api/viewing-appointments/available-staff?propertyId={id}&startAt={time}&endAt={time}` | OWNER | Gợi ý STAFF `ACTIVE`, đúng khu, không trùng lịch | DESIGN |
| `POST` | `/api/viewing-appointments` | OWNER | OWNER ghi lịch sau khi khách liên hệ ngoài website | DESIGN |
| `GET` | `/api/viewing-appointments` | OWNER/STAFF được giao | OWNER thấy toàn bộ, STAFF chỉ thấy lịch của mình | DESIGN |
| `GET` | `/api/viewing-appointments/{id}` | OWNER/STAFF được giao | Chi tiết lịch | DESIGN |
| `PATCH` | `/api/viewing-appointments/{id}/assignment` | OWNER | Chọn/đổi STAFF hoặc OWNER tự dẫn | DESIGN |
| `PATCH` | `/api/viewing-appointments/{id}/result` | OWNER/STAFF được giao | Kết quả `COMPLETED`/`CANCELLED`, ghi chú | DESIGN |

**Mẫu tạo lịch (đề xuất):**

```json
{"roomId":"<uuid>","guestName":"Khách A","guestPhone":"0900000000","startAt":"2026-11-08T09:00:00+07:00","endAt":"2026-11-08T09:30:00+07:00","note":"Liên hệ qua điện thoại"}
```

Không có endpoint `POST /api/public/viewing-appointments` hoặc endpoint `reservations` cho GUEST trong SRS hiện tại. Lịch xem không tạo trạng thái giữ phòng.

## 5. Rental / Contract — Sáng (`rental-service`)

| Method | Path | Quyền | Nội dung | Trạng thái |
|---|---|---|---|---|
| `POST` | `/api/tenant-profiles` | OWNER/STAFF theo khu | Lập hồ sơ người thuê, người ở cùng | DESIGN |
| `GET` | `/api/tenant-profiles/{id}` | OWNER/STAFF theo khu | Xem hồ sơ thuê | DESIGN |
| `POST` | `/api/contracts` | OWNER/STAFF theo khu | Lập hợp đồng `DRAFT` cho phòng | DESIGN |
| `GET` | `/api/contracts` | OWNER/STAFF theo khu | Danh sách hợp đồng trong phạm vi | DESIGN |
| `GET` | `/api/contracts/{id}` | OWNER/STAFF theo khu; TENANT sở hữu | Chi tiết hợp đồng theo quyền | DESIGN |
| `GET` | `/api/contracts/me` | TENANT | Danh sách hợp đồng của tôi | DESIGN |
| `POST` | `/api/contracts/{id}/activate` | OWNER | Kiểm tra và kích hoạt `ACTIVE` | DESIGN |
| `POST` | `/api/contracts/{id}/deposit-records` | OWNER/STAFF theo khu | Ghi nhận tiền cọc/điều chỉnh hợp lệ; có lịch sử | DESIGN |
| `POST` | `/api/contracts/{id}/extension-requests` | TENANT sở hữu | Gửi yêu cầu gia hạn `PENDING` | DESIGN |
| `GET` | `/api/extension-requests` | OWNER/STAFF theo khu | Danh sách yêu cầu gia hạn | DESIGN |
| `PATCH` | `/api/extension-requests/{id}/decision` | OWNER/STAFF theo khu được phép | `APPROVED`/`REJECTED` theo quy trình | DESIGN |
| `POST` | `/api/contracts/{id}/move-out-requests` | TENANT sở hữu | Gửi yêu cầu trả phòng `REQUESTED` | DESIGN |
| `GET` | `/api/move-out-requests` | OWNER/STAFF theo khu | Danh sách yêu cầu trả phòng | DESIGN |
| `PATCH` | `/api/move-out-requests/{id}/status` | OWNER/STAFF theo khu | Xác nhận và theo dõi bàn giao/quyết toán | DESIGN |
| `POST` | `/api/contracts/{id}/settlements` | OWNER/STAFF theo khu | Quyết toán công nợ, khấu trừ/hoàn cọc | DESIGN |
| `POST` | `/api/contracts/{id}/end` | OWNER/STAFF theo khu được phép | Kết thúc hợp đồng sau quyết toán hợp lệ | DESIGN |

**Quy tắc:** Không có hai hợp đồng `ACTIVE` chồng thời gian trên một phòng. Chỉ OWNER kích hoạt hợp đồng; kích hoạt `ACTIVE` làm phòng `OCCUPIED` qua tích hợp an toàn với Property Service. Yêu cầu gia hạn/trả phòng không tự đổi hợp đồng; trả phòng chưa quyết toán không tự giải phóng phòng.

**Mẫu lập DRAFT (đề xuất):**

```json
{"roomId":"<uuid>","tenantProfileId":"<uuid>","startDate":"2026-11-15","endDate":"2027-11-15","rentAmount":2000000,"depositAmount":2000000}
```

## 6. Billing / Utilities — Quốc (`billing-service`)

| Method | Path | Quyền | Nội dung | Trạng thái |
|---|---|---|---|---|
| `POST` | `/api/meter-readings` | OWNER/STAFF theo khu | Ghi điện/nước theo kỳ, kèm ảnh minh chứng | DESIGN |
| `GET` | `/api/meter-readings?roomId={id}&period={yyyy-MM}` | OWNER/STAFF theo khu; TENANT có hợp đồng liên quan | Tra cứu chỉ số theo kỳ | DESIGN |
| `POST` | `/api/invoices` | OWNER | Lập hóa đơn `DRAFT` theo kỳ hoặc thay bản nháp đã hủy bằng `replacesInvoiceId` | IMPLEMENTED |
| `GET` | `/api/invoices` | OWNER/STAFF theo khu | Danh sách hóa đơn/phân trang | DESIGN |
| `GET` | `/api/invoices/{id}` | OWNER/STAFF theo khu; TENANT sở hữu | Chi tiết hóa đơn | DESIGN |
| `GET` | `/api/invoices/me` | TENANT | Danh sách hóa đơn của tôi | DESIGN |
| `POST` | `/api/invoices/{id}/issue` | OWNER | Phát hành hóa đơn `ISSUED` | IMPLEMENTED |
| `POST` | `/api/invoices/{id}/manual-payments` | OWNER nghiệp vụ toàn cục | Ghi nhận tiền mặt/chuyển khoản thực nhận | IMPLEMENTED |
| `POST` | `/api/invoices/{id}/payment-collections` | STAFF được Property phân công khu của hóa đơn | Lưu khoản đã thực nhận chờ OWNER xác minh | IMPLEMENTED SOA-10D.1 |
| `GET` | `/api/invoices/{id}/payment-collections` | OWNER nghiệp vụ toàn cục; STAFF đang được phân công property của invoice chỉ xem collection do chính principal UUID đó ghi nhận | Tra cứu bằng chứng collection và trạng thái đối soát. STAFF được lọc tại truy vấn theo `invoiceId` + `staffUserId`; không trả tổng hoặc metadata của collection người khác. Auth/Property không khả dụng hoặc assignment bị thu hồi thì fail-closed. | SOA-10D.2 / SOA-10D.4.1 |
| `POST` | `/api/invoices/{id}/payment-collections/{collectionId}/verify` | OWNER nghiệp vụ toàn cục; khác STAFF đã ghi nhận | Xác minh và apply ledger nếu đủ điều kiện; body `{ "idempotencyKey": "<UUID>" }` | SOA-10D.2 |
| `POST` | `/api/invoices/{id}/payment-collections/{collectionId}/cash-handover` | STAFF được giao property, chủ sở hữu collection | Ghi nhận đã bàn giao toàn bộ khoản tiền mặt; body `{ "reference": "...", "idempotencyKey": "<UUID>" }` | SOA-10D.3 |
| `GET` | `/api/invoices/{id}/payment-collections/{collectionId}/cash-handover` | OWNER nghiệp vụ toàn cục hoặc STAFF tạo collection được giao property | Tra cứu chứng từ bàn giao và xác nhận | SOA-10D.3 |
| `POST` | `/api/invoices/{id}/payment-collections/{collectionId}/cash-handover/confirm` | OWNER nghiệp vụ toàn cục, khác STAFF bàn giao | Xác nhận đã nhận tiền; body `{ "idempotencyKey": "<UUID>" }` | SOA-10D.3 |
| `GET` | `/api/invoices/{id}/manual-payments/{key}` | OWNER nghiệp vụ toàn cục | Tra cứu kết quả ghi nhận theo UUID idempotency | IMPLEMENTED |
| `PUT` | `/api/invoices/{id}/partial-payment-approvals/{approvalId}` | OWNER nghiệp vụ toàn cục | Ghi nhận phê duyệt trước khi thu tiền | IMPLEMENTED |
| `GET` | `/api/invoices/{id}/partial-payment-approvals` | OWNER nghiệp vụ toàn cục | Lịch sử phê duyệt và liên kết ledger | IMPLEMENTED |
| `GET` | `/api/debts` | OWNER/STAFF theo khu | Tổng hợp công nợ theo quyền | DESIGN |
| `GET` | `/api/debts/me` | TENANT | Công nợ của tôi | DESIGN |
| `POST` | `/api/invoices/{id}/payment-extensions` | TENANT sở hữu hóa đơn còn dư nợ | Gửi yêu cầu xin gia hạn | IMPLEMENTED |
| `GET` | `/api/invoices/{id}/payment-extensions` | OWNER nghiệp vụ toàn cục; TENANT sở hữu hóa đơn đã phát hành | Lịch sử yêu cầu | IMPLEMENTED |
| `GET` | `/api/invoices/{id}/payment-extensions/details` | OWNER nghiệp vụ toàn cục; TENANT sở hữu hóa đơn đã phát hành | Hạn gốc, hạn hiệu lực, giới hạn, số lần duyệt và lịch sử | IMPLEMENTED |
| `POST` | `/api/invoices/{id}/payment-extensions/{requestId}/approve` | OWNER nghiệp vụ toàn cục | Chấp thuận và cập nhật hạn hiệu lực | IMPLEMENTED |
| `POST` | `/api/invoices/{id}/payment-extensions/{requestId}/reject` | OWNER nghiệp vụ toàn cục | Từ chối và giữ nguyên hạn | IMPLEMENTED |

**STAFF invoice payment collection (SOA-10D.1).** POST nhận `amount` (số nguyên VND dương), `paymentMethod` (`CASH` hoặc `BANK_TRANSFER`), `reference` (không rỗng, tối đa 100 ký tự), `idempotencyKey` (UUID) và `approvalId` (UUID tùy chọn). Billing lấy STAFF Auth UUID từ principal và property từ invoice, rồi kiểm tra danh sách khu do Property trả bằng bearer STAFF. Thiếu scope hoặc Property lỗi thì từ chối ghi. OWNER tiếp tục dùng manual payments.

HTTP 200 trả collection gồm `id`, `invoiceId`, `propertyId`, `staffUserId`, `amount`, `paymentMethod`, `approvalId`, `reference`, `idempotencyKey`, `recordedAt` (UTC), `status=PENDING_OWNER_VERIFICATION` và `discrepancyCode` (nullable). Retry cùng key và dữ liệu chuẩn hóa trả lại bản ghi gốc. Đổi invoice, STAFF hoặc payload với cùng key trả 409. Dữ liệu đầu vào sai trả 400. Khoản thực nhận đủ dữ liệu vẫn được lưu khi có sai lệch như invoice đã tất toán, reservation đang hoạt động, chứng từ trùng hoặc approval thiếu/sai/đã dùng. Mã sai lệch là kết quả tại thời điểm ghi, cần đánh giá lại khi xác minh.

STAFF chỉ được thu từng phần sau khi OWNER phê duyệt. Collection chỉ lưu bằng chứng thực nhận và không giữ hoặc tiêu thụ approval. SOA-10D.2 phải kiểm tra lại approval, dư nợ, reservation và chứng từ dưới khóa invoice, đồng thời áp dụng ledger tối đa một lần cho mỗi collection và mỗi approval. Bàn giao tiền mặt độc lập với công nợ. Collection chưa xác minh không thay đổi điều kiện checkout.

**OWNER authorization và collection verification (SOA-OWNER.1 / SOA-10D.2).** Hệ thống có một OWNER nghiệp vụ toàn cục; OWNER được quản lý mọi property. Billing lấy Auth UUID và role từ bearer đã introspect bởi Auth Service. Auth xác minh chữ ký/issuer/expiry, user tồn tại và ACTIVE, tokenVersion chưa bị thu hồi, và role trong token khớp role hiện hành trong Auth DB. Auth chỉ bootstrap OWNER khi chưa có OWNER và API quản trị không tạo, sửa role hoặc khóa OWNER. Billing không dùng OWNER–Property mapping/snapshot; property lấy từ invoice. `SingleBusinessOwnerAuthorization` chấp nhận UUID OWNER hợp lệ mà `BillingAccess.owner` đã xác thực; Auth unavailable trả 503 trước khi vào nghiệp vụ, token inactive trả 401, role khác trả 403. Header identity tự khai không cấp quyền. Cơ chế Auth hiện không có constraint DB hoặc introspection claim để phát hiện nhiều OWNER do dữ liệu lịch sử/can thiệp ngoài API; cần xác nhận production Auth DB duy trì singleton. STAFF assignment theo Property và TENANT invoice ownership không đổi. Người STAFF đã ghi nhận không được tự xác minh. Quyết định lưu `APPLIED` hoặc `RECONCILIATION_REQUIRED`, verifier, thời điểm quyết định, decision idempotency key và ledger application ID nếu có. Retry cùng OWNER/key trả quyết định trước; key khác hoặc quyết định khác trả 409.

Verification khóa invoice trước collection và tái kiểm tra trạng thái, dư nợ, reservation, approval, reference và trạng thái thanh toán hiện tại. Full payment đủ điều kiện ghi `payment_applications` hiện có và cập nhật invoice/collection cùng transaction; tất toán đóng extension đang `PENDING`. Sai lệch giữ nguyên chứng từ và được lưu riêng dưới `verificationDiscrepancyCode`; không hoàn tiền, sửa ledger cũ hoặc giải phóng reservation. Approval partial được kiểm tra invoice, property, amount, thời điểm `approved_at` so với `recorded_at` và trạng thái USED. Schema hiện tại V13 chưa có `actualReceivedAt`; `recordedAt` không chứng minh lúc nhận tiền. Vì vậy partial payment, kể cả approval trước `recordedAt`, được giữ `RECONCILIATION_REQUIRED` với `ACTUAL_RECEIPT_TIME_UNPROVEN`, không ghi ledger và không tiêu thụ approval. Không backfill thời điểm thực nhận.

**Invoice cash handover (SOA-10D.3).** STAFF bàn giao toàn bộ số tiền của đúng một collection `CASH`; request không nhận amount từ client. Chứng từ lưu collection/reference gốc, reference bàn giao, collection/invoice/property, STAFF, request key và thời điểm `handedOverAt`. OWNER lấy UUID từ Auth-introspected principal, phải khác STAFF, và xác nhận với idempotency key; lưu `confirmedBy`, `confirmedAt` và trạng thái `CONFIRMED`. Trạng thái đi từ `PENDING_OWNER_CONFIRMATION` sang `CONFIRMED`. Mỗi collection chỉ có một handover; request/retry khớp trả lại cùng bản ghi. Không hỗ trợ chia nhỏ một collection thành nhiều lần bàn giao. Bất kỳ collection tiền mặt nào, kể cả `RECONCILIATION_REQUIRED` do invoice/reservation/approval discrepancy, vẫn có thể được bàn giao vì discrepancy không chứng minh rằng STAFF chưa giữ tiền. Bank transfer bị từ chối. Handover chỉ quản lý custody: không tạo ledger, đổi debt/status, consume approval, đóng extension, giải phóng reservation hoặc hoàn tiền. Migration V14 tạo schema rỗng, không backfill lịch sử.

**Đề xuất riêng cho VER-08 (chưa triển khai):** bổ sung thời điểm server-attested khi STAFF xác nhận vừa nhận tiền, kèm chứng từ bất biến (reference và metadata/hash của ảnh/biên nhận nếu có) và audit actor/time; không nhận client timestamp làm bằng chứng. OWNER attestation phải ghi actor/time và chỉ cho áp dụng partial approval nếu approval được tạo trước thời điểm thực nhận đã được xác thực. Migration thêm cột nullable, không backfill V12/V13; collection cũ tiếp tục reconciliation thủ công. Thiết kế cần được thống nhất trước khi thay đổi schema/nghiệp vụ.


Chi tiết hợp đồng gia hạn, quyền và lỗi API được ghi trong [Invoice lifecycle](INVOICE_LIFECYCLE.md#payment-extensions). Contract sự kiện và structured payload đề xuất được ghi trong [Billing notification events](INVOICE_LIFECYCLE.md#billing-notification-events-soa-11d3-ab). Quyền STAFF lập và phát hành hóa đơn đang chờ Rental Billing Context. Hai thao tác này cùng ghi nhận thanh toán thủ công hiện vẫn dành cho OWNER.

**Quy tắc:** Chỉ số mới không nhỏ hơn kỳ trước; không có hai chỉ số cùng loại/phòng/kỳ. Mỗi hợp đồng/kỳ có tối đa một hóa đơn chưa hủy. OWNER có thể lập bản thay thế có liên kết với bản nháp đã hủy theo [Invoice lifecycle](INVOICE_LIFECYCLE.md#replacing-a-cancelled-draft). Hóa đơn `DRAFT → ISSUED → PARTIALLY_PAID/PAID` (và `OVERDUE`, `CANCELLED` theo điều kiện). Không điều chỉnh số tiền hóa đơn đã phát hành dựa trên thay đổi bảng giá sau đó.

### Manual invoice payment (SOA-10C)

- POST là xác nhận đã thực nhận tiền ngoài hệ thống. Chỉ gửi sau khi OWNER kiểm tra tiền mặt hoặc chuyển khoản. Yêu cầu dự định thanh toán và checkout online dùng luồng riêng. Payload gồm `amount` là số nguyên VND dương, `paymentMethod` là `CASH` hoặc `BANK_TRANSFER`, `reference` tối đa 100 ký tự và `idempotencyKey` là UUID.
- OWNER manual payment, partial approval, payment extension history/review, STAFF collection history/verification dùng cùng Auth-introspected OWNER principal. Không còn cấu hình hay snapshot `owner-properties`; `ManualPaymentOwnerScope` dùng global business-owner port. STAFF collection vẫn kiểm tra assignment Property trực tiếp qua bearer; TENANT vẫn phải sở hữu invoice. OWNER authorization phụ thuộc Auth introspection đang sẵn sàng và Auth data duy trì đúng một OWNER nghiệp vụ.
- Retry cùng khóa dùng lại cùng hóa đơn, số tiền, phương thức, tham chiếu sau khi trim, UUID người ghi nhận và `approvalId` nếu có. Billing so sánh trực tiếp các trường đã lưu. Khớp với ledger trả hóa đơn hiện tại mà không ghi lần thứ hai. Payload khác với bản ghi đã ràng buộc trả `409 IDEMPOTENCY_KEY_REUSED`. Khi kết quả chưa rõ, giữ khóa và payload để tra cứu hoặc gửi lại. Rollback kỹ thuật giải phóng khóa đã tạo trong transaction để có thể retry.
- GET trả hóa đơn hiện tại nếu tìm thấy giao dịch manual đã áp dụng theo khóa và hóa đơn, `409 MANUAL_PAYMENT_RECONCILIATION_REQUIRED` nếu khoản đã được lưu đối soát theo khóa gốc của OWNER, hoặc `404` khi không có kết quả tương ứng. FE chỉ cập nhật công nợ từ phản hồi backend hoặc tải lại. Phản hồi đối soát không cập nhật công nợ.
- Billing dùng cùng khóa hóa đơn với online reservation và online ledger. Khoản hợp lệ bằng toàn bộ dư nợ được áp dụng trong một transaction cùng ledger, hóa đơn và việc đóng extension `PENDING` sang `CLOSED_PAID`. Khoản đã thực nhận nhưng gặp reservation online còn hiệu lực, vượt dư nợ, hóa đơn không thể thanh toán hoặc thiếu phê duyệt từng phần được lưu đối soát và trả `409 MANUAL_PAYMENT_RECONCILIATION_REQUIRED`. Đối soát giữ bằng chứng, không tự ghi giảm công nợ và không tự hoàn tiền.
- Billing V9 thêm `manual_payment_request_keys` để tuần tự hóa cùng khóa qua ledger và reconciliation. Migration chỉ thêm bảng, giữ nguyên dữ liệu lịch sử và các migration cũ. Payment ở V8.
- SOA-10C.2 bổ sung luồng phê duyệt từng phần trước khi thu. Xem [Partial payment approval](#partial-payment-approval-soa-10c2).

### Partial payment approval (SOA-10C.2)

- PUT dùng `approvalId` là UUID do client tạo, giữ nguyên khi retry. Body ví dụ `{"amount":300000,"reason":"Hai bên đã thống nhất khoản đầu đợt"}`. `amount` là số nguyên VND dương và nhỏ hơn dư nợ tại lúc phê duyệt. `reason` không rỗng, tối đa 500 ký tự. Server lấy OWNER từ principal và khu trọ từ hóa đơn trong database. Thao tác này không ghi ledger hoặc reconciliation.
- PUT và GET trả dữ liệu phê duyệt gồm `id`, `invoiceId`, `propertyId`, `approvedBy`, `amount`, `reason`, `approvedAt` (UTC), `status` và `applicationId` (nullable). GET trả mảng theo thời gian giảm dần. `AVAILABLE` nghĩa là chưa sử dụng. Dư nợ và reservation vẫn được kiểm tra lại lúc ghi nhận tiền. Retry PUT cùng OWNER, invoice, amount và reason đã chuẩn hóa trả bản ghi hiện tại, kể cả sau khi đã sử dụng. Đổi payload trả `409 APPROVAL_ID_REUSED`. Dữ liệu đầu vào không hợp lệ trả 400, thiếu quyền hoặc mapping trả 403, hóa đơn không tồn tại trả 404, số tiền không còn là một phần dư nợ trả `409 APPROVAL_AMOUNT_MUST_BE_PARTIAL` khi tạo mới.
- Sau khi OWNER xác minh tiền đã nhận, gửi POST manual payment với `approvalId` nếu áp dụng phê duyệt. Ví dụ `{"amount":300000,"paymentMethod":"CASH","reference":"QA-RECEIPT-01","idempotencyKey":"10000000-0000-4000-8000-000000000001","approvalId":"10000000-0000-4000-8000-000000000002"}`. Không gửi POST này để thử khả năng thanh toán hoặc chỉ để lưu thỏa thuận.
- **Thiết kế MVP chờ Leader xác nhận:** mỗi phê duyệt cho phép một khoản thu đúng số tiền, thuộc cùng hóa đơn và khu trọ. Billing kiểm tra phạm vi OWNER ghi nhận, khóa hóa đơn, kiểm tra dư nợ và reservation, liên kết approval với payment application và cập nhật hóa đơn trong cùng transaction. Trạng thái `USED` được suy ra từ ledger đã commit. Nếu lỗi kỹ thuật, toàn bộ khoản ghi và liên kết rollback. Không thêm hết hạn, hủy phê duyệt hoặc yêu cầu từ TENANT.
- Khoản đã thực nhận mà không thể apply giữ evidence trong manual reconciliation, gồm approval UUID đã gửi nếu có. API trả `409 MANUAL_PAYMENT_RECONCILIATION_REQUIRED`. Lý do lưu gồm approval thiếu, sai hóa đơn, sai amount, đã dùng, reservation active hoặc số thu lớn hơn dư nợ. Khoản không hợp lệ ở tầng request hoặc thao tác chỉ tạo approval không tạo evidence thực nhận. Không release, hoàn tiền hoặc sửa ledger tự động.
- Billing V10 thêm bảng approval, FK/unique nullable từ ledger và trường UUID approval đã gửi trên reconciliation. Dữ liệu lịch sử giữ nguyên, không backfill approval. Payment giữ V8. Online vẫn yêu cầu toàn bộ dư nợ. Billing giữ trạng thái lưu `PARTIALLY_PAID` sau lần thu một phần; API hiện có tiếp tục diễn giải hóa đơn đã quá hạn là `OVERDUE`. Sau tất toán, `PAID` đóng extension đang `PENDING`.
- Không dùng OWNER–Property mapping. Blocker production còn lại là xác nhận dữ liệu Auth thực tế chỉ có một OWNER và giải quyết VER-08; Auth API hiện chặn các thay đổi OWNER qua API nhưng không có unique constraint hoặc kiểm tra singleton trong từng introspection. Workload transport Payment–Billing và checkout thật vẫn khóa. Cash handover cơ bản được triển khai trong SOA-10D.3; actualReceivedAt và quy tắc gia hạn 2 lần/15 ngày vẫn ngoài phạm vi.
- MAN-02, MAN-04 và MAN-05 **PASS trong QA**. Test Billing MySQL áp dụng approval mới, xác minh `PARTIALLY_PAID` và dư nợ thực tế, rồi ghi hai khoản từng phần với approval độc lập và tất toán với ba bút toán lịch sử.

| Tiêu chí SOA-10C.2 | Kết quả QA và phạm vi |
|---|---|
| PART-01–06 | PASS. Tạo approval không thay đổi công nợ, kiểm tra role, phạm vi, mặc định từ chối và dữ liệu không hợp lệ. |
| PART-07–13 | PASS. Điều kiện apply, approval sai hoặc đã dùng, idempotency và conflict. |
| PART-14–18 | PASS. Dư nợ sau nhiều khoản từng phần, manual/online tất toán và đóng extension. |
| PART-19–24 | PASS. Race cùng approval, reservation và online ledger, rollback/retry, bảo toàn bằng chứng đối soát. |
| PART-25 | PASS. MySQL từ schema sạch và V9→V10 với dữ liệu lịch sử, gồm ACK đã commit. |
| PART-26–28 | PASS. Hai thao tác FE độc lập, quyền hiển thị, validation, retry và conflict. |
| PART-29–32 | PASS. Billing, Payment, Angular regression, package/build và kiểm tra khóa workload/checkout thật. |

## 7. Payment — Quốc (`payment-service`)

[Online payment foundation](ONLINE_PAYMENT_FOUNDATION.md) and [payOS configuration](PAYOS_CONFIGURATION.md) describe the SOA-12B adapter, access scope and FR-20 decision. TENANT pays the full outstanding VND amount. Manual partial payment requires OWNER approval. STAFF cannot authorize it.

SOA-13A adds [Billing payment reservation](BILLING_PAYMENT_RESERVATION.md), including the internal reserve, lookup, prepare and release contract. SOA-13C.2-B.2 implements the six secured Billing internal controllers, and SOA-13C.2-B.3 connects Payment with workload-specific transport and full durable ACK validation. `WORKLOAD_BILLING_INTERNAL_ENABLED` and `PAYMENT_BILLING_OUTBOX_ENABLED` remain `false` by default. New TENANT checkout with real payOS still returns 503. Return and cancel URLs are informational. SOA-13B implements webhook verification, durable deduplication, inquiry and a Payment outbox. SOA-13C.1 adds Billing ledger apply and durable ACK in the domain. Adapter evidence remains internal. Payment returns a nullable qrPayload on both online checkout responses when the authenticated TENANT has a payable PENDING reservation and validated Provider QR metadata. See [payOS webhook and reconciliation](PAYOS_WEBHOOK_RECONCILIATION.md).

Billing's internal reservation and online ledger/ACK routes remain disabled by default behind the workload authentication gate. Real checkout stays disabled. See the SOA-10C manual payment contract above for reported collections blocked by an active reservation.

| Method | Path | Quyền | Nội dung | Trạng thái |
|---|---|---|---|---|
| `POST` | `/api/payments/transactions` | TENANT sở hữu hóa đơn còn nợ | Khởi tạo PENDING với adapter được cấu hình, header UUID `Idempotency-Key` | SOA-12A foundation |
| `GET` | `/api/payments/transactions/{id}` | TENANT sở hữu | Trạng thái giao dịch và xác nhận đã áp vào Billing | SOA-12A foundation |
| `GET` | `/api/payments/me` | TENANT | Lịch sử thanh toán của tôi | DESIGN |
| `POST` | `/api/payments/provider/payos/webhook` | payOS HMAC-SHA256 | Returns 204 after durable inbox commit or verified retry. Maximum JSON body 256 KiB. | SOA-13B, disabled by default |

**Quy tắc:** `PENDING`/`FAILED`/`CANCELLED`/timeout **không giảm công nợ**. Chỉ `SUCCESS` đã xác minh mới ghi nhận vào Billing Service **đúng một lần**; không tạo thanh toán kép khi callback lặp. `Idempotency-Key`, mã giao dịch phía provider, chữ ký/xác thực callback, timeout và retry phải được thống nhất trước khi tích hợp thật. Thao tác thanh toán thủ công thuộc Billing, **không** tự gắn `SUCCESS` cho giao dịch provider.

**Mẫu tạo giao dịch (đề xuất):**

```http
POST /api/payments/transactions
Authorization: Bearer <token>
Idempotency-Key: 11111111-1111-4111-8111-111111111111
Content-Type: application/json

{"invoiceId":"<uuid>","amount":2200000}
```

### Billing online ledger ACK

SOA-13C.1 consumes the verified `PaymentSucceeded` v1 evidence under the same invoice lock as reservation and manual payment. The Payment workload must establish authenticity before invoking this domain operation. The proposed `POST /internal/online-payment-applications` and `GET /internal/online-payment-applications/{eventId}` are explicitly denied and have no production controller.

The verified event includes eventId, eventType, schemaVersion, paymentTransactionId, invoiceId, propertyId, reservationId, amount, currency, provider, orderCode, paymentLinkId, optional providerReference and verifiedAt. Billing requires PAYOS, VND, a matching CHECKOUT_STARTED reservation, the correct active invoice and entire outstanding amount. Billing obtains tenant identity from the reservation and invoice. It commits the payment application, invoice PAID, reservation APPLIED and pending extension CLOSED_PAID in one transaction.

The ACK includes eventId, paymentTransactionId, applicationId, invoiceId, reservationId, appliedAmount, currency and appliedAt. appliedAt follows Billing ledger timestamp semantics. A retry of identical evidence returns the original application ID and timestamp. A new eventId for identical transaction evidence gets an ACK tied to that delivery and the same application. Both identity bindings are durable. Lookup returns an ACK only for a matching committed application. Business conflict returns a durable reconciliation result and no ACK. A transport implementation should map that result to HTTP 409. A lost ACK can be recovered by replay or lookup.

Billing preserves the original and effective due dates, invoice lines and payment history. Conflicting or unappliable receipts remain OPEN for reconciliation. Workload authorization, dispatcher wiring and Payment's billingApplied update remain SOA-13C.2.


## 8. Notification — Quân (`notification-service`)

| Method | Path | Quyền | Nội dung | Trạng thái |
|---|---|---|---|---|
| `GET` | `/api/notifications/me` | JWT | Thông báo của user đang đăng nhập | W1-CODE |
| `PATCH` | `/api/notifications/{id}/read` | JWT, đúng chủ thông báo | Đánh dấu thông báo đã đọc | W1-CODE |

Các sự kiện `CONTRACT_ACTIVATED`, `VIEWING_ASSIGNED`, `INVOICE_ISSUED`, `PAYMENT_SUCCEEDED`, `REQUEST_RESOLVED` chỉ là **tên sự kiện đề xuất**, chưa phải schema RabbitMQ đã chốt. Cần thống nhất `eventId`, `eventType`, `occurredAt`, `recipientUserId`, `entityId`, `payload`, retry/idempotency và phiên bản schema trước khi phát sự kiện liên service.

## 9. Dashboard / báo cáo chung

| Method | Path | Quyền | Nội dung | Trạng thái |
|---|---|---|---|---|
| `GET` | `/api/reports/overview` | OWNER/STAFF theo khu | Số phòng, công nợ, doanh thu, lịch xem theo phạm vi | DESIGN — chưa chốt service tổng hợp |

Service nào tổng hợp báo cáo và cách lấy snapshot từ Property/Rental/Billing/Payment cần được cả nhóm chốt trước khi triển khai. Không nên dùng API Gateway làm nơi chứa logic nghiệp vụ báo cáo.

## 10. Quy trình liên service cần kiểm thử tích hợp

1. **Hiển thị phòng:** Property Service chỉ trả phòng trống được OWNER công khai; GUEST xem và liên hệ OWNER ngoài website.
2. **Xem phòng:** OWNER ghi lịch → Property Service lọc STAFF theo khu/lịch → OWNER gán STAFF hoặc tự dẫn → STAFF báo kết quả; **không phát sinh giữ phòng**.
3. **Kích hoạt thuê:** Rental Service tạo DRAFT → OWNER kích hoạt → xác minh phòng và tránh hợp đồng chồng → đồng bộ Property `OCCUPIED` → **thiết kế Rental xác minh hợp đồng và tích hợp Auth để chuyển CUSTOMER thành TENANT** (chưa triển khai, không cấp TENANT trực tiếp) → Notification thông báo.
4. **Hóa đơn:** Billing nhận hợp đồng ACTIVE/chỉ số/đơn giá, tạo DRAFT → phát hành ISSUED → TENANT xem trong cổng cá nhân.
5. **Thanh toán:** TENANT khởi tạo giao dịch Payment → Payment/Property/Billing introspect JWT qua Auth khi cần → Provider sandbox trả kết quả → Payment xác minh, chống callback trùng → Billing ghi nhận công nợ đúng một lần → Notification gửi thông báo. Callback provider hoặc lời gọi thuần backend dùng xác thực service-to-service riêng.
6. **Trả phòng:** TENANT gửi yêu cầu → OWNER/STAFF xử lý, chốt công nợ/cọc → Rental kết thúc ENDED → Property đưa phòng về AVAILABLE khi đủ điều kiện.

## 11. Checklist trước khi merge PR của mỗi service

- Đúng đường dẫn `/api/...` và khai báo Gateway, không có `/v1`. Riêng `/internal/auth/introspect` chỉ dùng nội bộ, **không public qua Gateway**.
- Controller/DTO/validation phù hợp hợp đồng, status code và phân quyền theo bảng.
- Không lộ `passwordHash`, `JWT_SECRET`, `AUTH_INTERNAL_SERVICE_KEY`; không cho STAFF đọc khu khác, TENANT đọc hồ sơ người khác, CUSTOMER vượt quyền TENANT.
- Có xử lý `400`, `401`, `403`, `404`, `409`; không trả lỗi 500 cho xung đột nghiệp vụ dự đoán trước. Service nhận Bearer JWT phải introspect Auth; `active:false` nghĩa là token không hợp lệ; timeout/không thể kết nối Auth thì fail closed.
- Không tự ghi DB service khác; quy tắc trạng thái, chống trùng kỳ và chống giao dịch lặp có kiểm thử.
- Thêm request/response mẫu vào Postman của module; thông báo thay đổi contract trước khi tạo PR vào `dev`.

## 12. Điểm cần thống nhất thêm (chưa được coi là đã hoàn thành)

- **Chưa triển khai:** quy tắc chuyển CUSTOMER ↔ TENANT sau khi Rental xác minh hợp đồng; caller backend nào được phép kích hoạt chuyển role và quyền OWNER/STAFF liên quan.
- Phân vùng dữ liệu STAFF theo `propertyId` và kiểm tra quyền nghiệp vụ. **Đã có trong Auth:** thu hồi JWT qua `token_version` và introspection; **chưa xác nhận** các service khác đã tích hợp xác thực.
- Cơ chế cập nhật trạng thái phòng/hợp đồng giữa Property và Rental khi một service gặp lỗi.
- Quy tắc tính giá dịch vụ, tiền cọc, hoàn cọc và đối soát công nợ giữa Rental/Billing/Payment.
- Schema sự kiện RabbitMQ, retry/DLQ/outbox; bảo vệ mạng cho introspection và quản lý/luân chuyển khóa; xác thực service-to-service cho những lời gọi không đại diện người dùng.
- Chuẩn lỗi JSON chung, phân trang, tải ảnh, logs/audit, migration database.
- Chuẩn callback sandbox và dịch vụ chịu trách nhiệm tổng hợp dashboard.

**Nguồn nghiệp vụ:** SRS nền trước đây của dự án (GUEST/OWNER/STAFF/TENANT, FR-01 → FR-22, UC-01 → UC-10) cùng mã Auth thực tế hiện bổ sung role CUSTOMER, đăng ký public và JWT introspection. **Những thay đổi ảnh hưởng các nghiệp vụ Property/Rental/Billing/Payment cần được đồng bộ SRS riêng**, không tự coi các API DESIGN là đã triển khai. Danh sách endpoint DESIGN chỉ là đề xuất tích hợp, không phải đường dẫn được SRS quy định cố định.

## 13. Trợ lý Rental — Quân (`ai-service`)

Cả hai API nhận `Authorization: Bearer <User JWT>` qua Gateway và mở cho người dùng đã đăng nhập. Gateway và AI Service xác thực qua Auth introspection.

| Method | Path | Phản hồi thành công |
|---|---|---|
| `POST` | `/api/ai/chat` | `200 application/json` với câu trả lời và các đoạn trích |
| `GET` | `/api/ai/documents?name=pricing-and-fees.md` | `200 text/markdown;charset=UTF-8` với tệp gốc |

### Gửi câu hỏi

Gửi `Content-Type: application/json` và body như sau.

```json
{"question":"Tiền Wi-Fi mỗi tháng bao nhiêu?"}
```

`question` là văn bản tối đa 1.000 ký tự. `answer` là chuỗi văn bản có thể chứa Markdown. Mỗi phần tử của `sources` có các trường dưới đây.

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `title` | string | Tiêu đề tài liệu |
| `source` | string | Tên tệp gốc dùng cho tham số `name` |
| `chunkId` | string | Định danh đoạn trích |
| `score` | number | Điểm tương đồng từ Neo4j |
| `content` | string | Nguyên văn nội dung đoạn đã được đưa vào context cho Gemini |

`sources` có tối đa 5 mục, theo thứ tự các đoạn được dùng. Một tài liệu có thể có nhiều mục. AI Service đính kèm các đoạn từ kết quả truy xuất thực tế. Khi thiếu đoạn phù hợp, API trả `200` với thông báo thiếu thông tin và `sources: []`.

### Tải tệp gốc

Truyền tên tệp qua tham số truy vấn `name`. Response thành công có header `Content-Disposition: attachment; filename="pricing-and-fees.md"` tương ứng với tệp đã chọn. Body chứa toàn bộ tệp Markdown trong bản chạy hiện tại.

Danh sách tài liệu cho phép tải gồm `rental-regulations.md`, `room-booking.md`, `rental-contract.md`, `billing-and-payment.md`, `system-user-guide.md`, `property-information.md`, `pricing-and-fees.md` và `tenant-support.md`. Tên phải khớp chính xác.

| HTTP | Điều kiện hoặc mã lỗi |
|---|---|
| `400` | Câu hỏi không hợp lệ (`AI_INVALID_QUESTION`) hoặc thiếu tham số `name` khi tải |
| `401` | Phiên đăng nhập thiếu, không hợp lệ, hết hạn hoặc đã bị thu hồi |
| `404` | `AI_DOCUMENT_NOT_FOUND` khi tên tài liệu nằm ngoài danh sách hoặc tệp không có trong bản chạy |
| `413` | Body chat vượt giới hạn 16 KB của Gateway |
| `429` | `AI_BUSY` |
| `503` | Auth, tuyến Gateway hoặc thành phần truy xuất và sinh câu trả lời tạm thời không khả dụng |

Lỗi nghiệp vụ có JSON `{"code":"...","message":"..."}`. Lỗi từ xác thực, Gateway hoặc thiếu tham số có thể dùng định dạng lỗi của tầng trả về. Xem các bước cấu hình, giới hạn và bộ request mẫu trong [hướng dẫn Rental RAG](../setup/RENTAL_RAG.md).
