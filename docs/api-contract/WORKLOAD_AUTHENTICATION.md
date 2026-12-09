# Workload Authentication — Payment → Auth → Billing

| Luồng | Hợp đồng xác thực |
| --- | --- |
| Payment → Auth | `client_secret_basic` và grant `client_credentials` tại `POST /oauth2/token` |
| Payment → Billing | `Authorization: Bearer <workload-access-token>` trên mạng nội bộ |
| Billing → Auth | Tải public signing keys từ `GET /oauth2/jwks` |
| Frontend → Gateway và các User API | User JWT HS256, quyền người dùng và `tokenVersion`. Gateway và Billing xác thực qua `POST /internal/auth/introspect` với `X-Service-Key`. |

Billing có chain riêng cho `/internal` và `/internal/**`. Cờ `WORKLOAD_BILLING_INTERNAL_ENABLED` mặc định `false`. Cả sáu thao tác trong bảng scope cần controller và transport của Finance trước khi triển khai. Fixture HTTP trong test chỉ dùng để xác minh chính sách bảo mật.

## 1. Client registry

Auth đọc registry từ `app.workload.clients`. Mỗi mục có `enabled`, `secret-hash`, `audience` và `scopes`. Secret hash dùng BCrypt cost 12. Auth cấp token cho client đang bật khi secret hợp lệ, audience đúng cấu hình và toàn bộ scope yêu cầu nằm trong quyền đã đăng ký. Scope phải được gửi tường minh và phân cách bằng một dấu cách. Scope token bắt đầu bằng chữ thường, theo sau bởi chữ thường, số, `.`, `_`, `:` hoặc `-`, tối đa 128 ký tự. Scope lặp được gộp theo thứ tự xuất hiện.

| Client ID | Audience | Allowed scopes |
| --- | --- | --- |
| `payment-checkout` | `billing-service` | `billing.reservations.reserve`, `billing.reservations.read`, `billing.reservations.prepare` |
| `payment-reconciliation` | `billing-service` | `billing.reservations.read`, `billing.reservations.release` |
| `payment-outbox` | `billing-service` | `billing.ledger.apply`, `billing.ledger.ack.read` |

Registry được nạp khi Auth khởi động. Thêm client bằng cấu hình nội bộ, chẳng hạn qua `SPRING_APPLICATION_JSON` với một mục `app.workload.clients.<client-id>` có đủ bốn trường. Việc tắt client chặn cấp token mới sau khi triển khai cấu hình. Token đã phát hành được xác minh đến `exp` cộng clock skew khi khóa công khai còn hiệu lực.

## 2. Cấp access token

| Thuộc tính | Giá trị |
| --- | --- |
| URL nội bộ | `https://auth.internal.example/oauth2/token` |
| URL dev loopback | `http://127.0.0.1:8081/oauth2/token` |
| Method | `POST` |
| Content-Type | `application/x-www-form-urlencoded` UTF-8 |
| Client authentication | HTTP Basic với client ID và secret. Form-encode UTF-8 từng phần rồi nối bằng `:` và Base64 theo OAuth2. |
| Form bắt buộc | `grant_type=client_credentials` và `scope` |
| Form tùy chọn | `audience` phải trùng audience đã cấp. Khi bỏ qua, Auth dùng audience đã đăng ký. |

```http
POST /oauth2/token HTTP/1.1
Host: auth.internal.example
Authorization: Basic <base64-client-credentials>
Content-Type: application/x-www-form-urlencoded

grant_type=client_credentials&scope=billing.reservations.reserve+billing.reservations.read
```

HTTP `200` trả về bốn trường sau.

```json
{
  "access_token": "<signed-access-token>",
  "token_type": "Bearer",
  "expires_in": 300,
  "scope": "billing.reservations.reserve billing.reservations.read"
}
```

Tất cả response từ `POST /oauth2/token` có `Cache-Control: no-store` và `Pragma: no-cache`. Client gia hạn bằng một request `client_credentials` mới. [OAuth 2.0 — RFC 6749](https://www.rfc-editor.org/rfc/rfc6749.html#section-4.4)

| HTTP | OAuth `error` | Điều kiện |
| --- | --- | --- |
| `401` | `invalid_client` | Basic thiếu/sai, client không xác định, sai secret hoặc client bị tắt. Response có `WWW-Authenticate: Basic realm="workload"`. |
| `400` | `invalid_request` | Form sai định dạng, thiếu `grant_type`, tham số trùng, có query string, có tham số xác thực trong form, dùng `resource` hoặc yêu cầu audience ngoài cấu hình. |
| `400` | `invalid_scope` | Thiếu, rỗng, sai cú pháp, wildcard hoặc ngoài quyền đã đăng ký. |
| `400` | `unsupported_grant_type` | Grant khác `client_credentials`. |
| `503` | `temporarily_unavailable` | Tính năng cấp token đang tắt hoặc bộ ký tạm thời không khả dụng. |

OAuth lỗi có dạng `{"error":"invalid_client"}`.

## 3. JWT và JWKS

| JWT header | Giá trị |
| --- | --- |
| `alg` | `RS256` |
| `typ` | `at+jwt` |
| `kid` | ID của khóa ký đang hoạt động |

| JWT claim | Giá trị |
| --- | --- |
| `iss` | Issuer workload cấu hình đồng nhất tại Auth và Billing |
| `aud` | Mảng chứa đúng audience đã đăng ký, mặc định `billing-service` |
| `sub`, `client_id` | Cùng là ID của workload client |
| `iat`, `exp` | NumericDate UTC. TTL mặc định 300 giây, cấu hình từ 1 đến 3600 giây. |
| `jti` | UUID riêng cho mỗi token |
| `scope` | Chuỗi scope OAuth2 phân cách bằng một dấu cách |

Billing chỉ chấp nhận JWT có chữ ký RS256 từ khóa trong JWKS nội bộ đã cấu hình, đúng `kid`, `typ`, issuer và audience. Billing kiểm tra đủ claims, `sub == client_id`, clock skew tối đa 30 giây cho `iat`, `exp` và `nbf` nếu có, cùng thứ tự và độ dài vòng đời token. Quyền được ánh xạ từ `scope` sang `SCOPE_...`. Token có claim `roles` hoặc `role` bị từ chối. [JWT Profile for OAuth 2.0 Access Tokens — RFC 9068](https://www.rfc-editor.org/rfc/rfc9068.html)

`GET https://auth.internal.example/oauth2/jwks` trả `{"keys":[...]}`. URL dev là `http://127.0.0.1:8081/oauth2/jwks`. Mỗi JWK gồm `kty`, `kid`, `use`, `alg`, `n`, `e`. Response JWKS có `Cache-Control: max-age=300`. Billing giữ JWKS 5 phút trong bộ nhớ và thử tải lại khi gặp `kid` chưa biết. Kết nối và đọc JWKS mỗi bước có timeout 2 giây. Billing xác minh chữ ký với khóa còn hiệu lực trong cache khi JWKS tạm lỗi. Cache đã hết hạn hoặc thiếu khóa cần thiết khi JWKS tạm lỗi dẫn đến `503`. `kid` vắng trong JWKS trả về thành công dẫn đến `401`.

### Refresh JWKS và giới hạn lưu lượng

Nimbus JOSE JWT 10.9.1 tải đồng bộ khi cache rỗng, hết hạn hoặc bộ chọn khóa chưa tìm được `kid`. Refresh được tuần tự hóa trong từng Billing instance. Các request cùng nhìn thấy một bản JWKS có thể dùng lại kết quả của refresh thành công vừa hoàn tất. Thời gian đợi lock tối đa 5 giây. Các cache miss nối tiếp hoặc refresh lỗi vẫn có thể dẫn đến thêm lượt gọi Auth. Billing giới hạn JWKS ở 64 KiB, từ chối redirect và dùng timeout kết nối/đọc 2 giây. [Nimbus JWKSourceBuilder](https://www.javadoc.io/static/com.nimbusds/nimbus-jose-jwt/10.9.1/src-html/com/nimbusds/jose/jwk/source/JWKSourceBuilder.html)

Billing giữ `.rateLimited(false)` và `.outageTolerant(false)`. Bộ giới hạn mặc định của Nimbus dùng cửa sổ 30 giây cho lượt tải JWKS. Hết lượt trong cửa sổ có thể chặn refresh cần thiết khi gặp `kid` vừa luân chuyển hoặc ngay sau khi Auth phục hồi. Auth dùng BCrypt cost 12 cho cả tra cứu client hợp lệ và kiểm tra hash dự phòng của client không xác định. Cả lượt cấp token lẫn lượt xác thực thất bại vì vậy cần ngân sách lưu lượng ở ingress nội bộ.

Trước khi merge `dev`, review lại test rotation và fail-closed, xác nhận các cờ mặc định tắt và ghi nhận yêu cầu rate limiting. Trước khi bật production, cấu hình và xác minh rate limits cho cả `POST /oauth2/token` và `GET /oauth2/jwks` trên private ingress Auth. Đặt giới hạn theo nguồn hoặc identity đã xác thực ở ingress và giới hạn tổng. Kiểm tra ngân sách theo chi phí BCrypt, số Billing instance, lần nạp cache đầu, rotation và phục hồi sau outage.

### Luân chuyển khóa

1. Tạo cặp RSA mới và `kid` mới. Triển khai public key mới vào `WORKLOAD_AUTH_ROTATION_PUBLIC_KEYS` của tất cả Auth instance. Giữ bộ ký hiện tại trong giai đoạn công bố.
2. Kiểm tra JWKS từ mạng của Billing có cả hai khóa. Chừa ít nhất một chu kỳ cache 5 phút và tính thêm cache của proxy nếu có.
3. Cập nhật `WORKLOAD_AUTH_ACTIVE_KID` và cặp PEM cho khóa mới. Chuyển public key cũ vào danh sách rotation trong cùng lần triển khai. Xác minh token mới dùng `kid` mới và token đã cấp vẫn dùng được theo TTL.
4. Tính giờ từ lần ký cuối bằng khóa cũ. Duy trì public key cũ ít nhất **TTL lớn nhất của token đã cấp + 30 giây + thời gian cache hiệu lực**. Ví dụ TTL 300 giây và cache 300 giây cho thời gian giữ ít nhất 630 giây.
5. Gỡ public key cũ khỏi JWKS sau thời gian chuyển tiếp. Khi xử lý sự cố khóa, phối hợp buộc làm mới cache Billing vì xóa JWK ở Auth có độ trễ lan truyền.

## 4. Chính sách Billing

| Method | Endpoint | Scope bắt buộc | Client được cấp theo registry gốc |
| --- | --- | --- | --- |
| `PUT` | `/internal/payment-reservations/{paymentTransactionId}` | `billing.reservations.reserve` | `payment-checkout` |
| `GET` | `/internal/payment-reservations/{paymentTransactionId}` | `billing.reservations.read` | `payment-checkout`, `payment-reconciliation` |
| `POST` | `/internal/payment-reservations/{paymentTransactionId}/prepare` | `billing.reservations.prepare` | `payment-checkout` |
| `POST` | `/internal/payment-reservations/{paymentTransactionId}/release` | `billing.reservations.release` | `payment-reconciliation` |
| `POST` | `/internal/online-payment-applications` | `billing.ledger.apply` | `payment-outbox` |
| `GET` | `/internal/online-payment-applications/{eventId}` | `billing.ledger.ack.read` | `payment-outbox` |

Release yêu cầu cả scope và `sub=payment-reconciliation`. Các method/path nội bộ ngoài bảng bị từ chối. Billing lấy định danh từ JWT đã xác minh. Một bearer user HS256 hoặc `X-Service-Key` riêng lẻ không đáp ứng chain bảo vệ này.

```json
{
  "code": "UNAUTHORIZED",
  "message": "Authentication is required",
  "status": 401,
  "timestamp": "2026-12-06T00:00:00Z",
  "traceId": "<server-generated-uuid>"
}
```

| HTTP | `code` | Hành vi |
| --- | --- | --- |
| `401` | `UNAUTHORIZED` | Thiếu token, token không hợp lệ hoặc chain nội bộ đang đóng. |
| `403` | `FORBIDDEN` | JWT hợp lệ và bị từ chối bởi scope, client identity hoặc chính sách method/path. |
| `503` | `JWKS_UNAVAILABLE` | Billing chưa thể tải khóa cần để xác minh chữ ký. |
| `409` | Theo hợp đồng Finance | Xung đột nghiệp vụ do Billing controller xử lý khi tích hợp. |

Khi bật chain trong môi trường thử nghiệm, request được authorization cho phép sẽ nhận `404` tại runtime `dev` vì controller Finance chưa được tích hợp. Error envelope ở trên dùng cho lỗi bảo mật của chain, còn `404` do Spring MVC xử lý.

## 5. Public Gateway và điều kiện mở nội bộ

- Gateway trả `403` cho `/internal`, `/internal/**`, `/oauth2/token`, `/oauth2/jwks` và dạng cùng namespace sau phân tích path. Spring Security firewall từ chối path mơ hồ bằng `400`. Gateway kiểm tra cả đường dẫn đến và đích downstream sau rewrite.
- Route công khai loại bỏ `X-Service-Key`, `X-User-Id`, `X-User-Role`, `X-Username` từ request trước khi forward. User API xác thực bearer qua Auth introspection. JWT RS256 workload bị từ chối ở luồng này.
- Chỉ ingress Gateway được mở công khai. Giới hạn trực tiếp Auth và Billing bằng private ingress, firewall hoặc network policy. Cho phép Payment đến token endpoint và đến các API Billing cần thiết, cho phép Billing đọc JWKS và giữ kết nối introspection đang dùng. Công bố JWKS chỉ trong mạng nội bộ.
- Dùng HTTPS/TLS và xác minh hostname/chứng thư trên các kết nối giữa service. Issuer và JWKS URL hỗ trợ HTTP cho loopback dev. Nếu TLS kết thúc ở sidecar, giữ chặng HTTP ở loopback. Đồng bộ giờ giữa các service và giữ private key cùng credential trong secret store có ACL theo workload.
- Xác minh rate limits của hai endpoint OAuth2 ở private ingress và loại `Authorization`, form token, query string nhạy cảm khỏi access log/APM. Khi kiểm tra rollout, xác minh cả truy cập từ public ingress lẫn truy cập trực tiếp đến service port.
- Chỉ bật `WORKLOAD_BILLING_INTERNAL_ENABLED` trên môi trường triển khai sau khi review controller Finance, transport, kiểm tra reservation/evidence/ACK, test E2E cô lập, TLS/network policy và diễn tập rotation. Cổng checkout payOS thuộc quy trình phát hành Finance.

## 6. Handover cho Quốc

1. Dùng URL Auth nội bộ và secret riêng cho từng client. Áp dụng bảng scope theo thao tác. URL JWKS dùng ở Billing. Các biến và giá trị ví dụ có trong [hướng dẫn cấu hình](../setup/WORKLOAD_AUTHENTICATION_TESTING.md#1-cấu-hình-spring-tool-suite).
2. Cache access token trong bộ nhớ theo bộ `(client ID, audience, scope)`. Xin token mới khoảng 30 giây trước khi hết hạn dựa trên `expires_in`. Với TTL dev ≤ 30 giây, xin token theo lần gọi. Lưu payload hoặc kết quả nghiệp vụ theo hợp đồng Finance và giữ thông tin xác thực ngoài các bản ghi đó.
3. Với `invalid_client` hoặc `invalid_scope`, kiểm tra cấu hình cấp quyền. `401` từ Billing yêu cầu xử lý xác thực và kiểm tra thời hạn. `403` báo vấn đề phân quyền. `503` là lỗi tạm thời. Xử lý retry theo idempotency của thao tác và quy trình khôi phục Finance. `409` giữ nghĩa xung đột nghiệp vụ.
4. Các hạng mục tích hợp còn lại gồm token adapter/cache/renewal trong Payment, transport, controller Billing, vòng đời reservation, ledger/ACK, evidence khi release và test E2E. Xem [checkpoint Finance Backend #35](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/pull/35).
