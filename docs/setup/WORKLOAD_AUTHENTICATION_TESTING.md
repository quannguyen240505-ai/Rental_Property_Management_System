# Workload Authentication — kiểm thử bằng STS và Postman

Hướng dẫn này dùng workspace backend, Java 25, MySQL test cô lập và cả ba service bind vào loopback. Hợp đồng request, response, JWT, scope và rotation nằm trong [API Contract Workload Authentication](../api-contract/WORKLOAD_AUTHENTICATION.md).

## 1. Cấu hình Spring Tool Suite

Trong STS, mở **Run → Run Configurations → Spring Boot App → Environment**. Tạo launch configuration riêng cho từng service thử nghiệm. Nhập giá trị ở cột ví dụ sau khi thay placeholder. Dùng `SERVER_ADDRESS=127.0.0.1` ở Registry, Auth, Billing và Gateway ở lần chạy local này. Giữ cấu hình đang sử dụng của các service khác trong launch configuration riêng.

### Auth Service

| Biến | Bắt buộc | Mục đích | Ví dụ |
| --- | --- | --- | --- |
| `WORKLOAD_AUTH_ENABLED` | Có khi chạy thử WA, mặc định `false` | Bật cấp và xác minh workload JWT tại Auth, đồng thời xuất JWKS | `true` |
| `WORKLOAD_AUTH_ISSUER` | Có khi bật WA | Issuer của workload JWT | `http://127.0.0.1:8081` |
| `WORKLOAD_AUTH_TOKEN_TTL_SECONDS` | Tùy chọn, mặc định `300` | Vòng đời token tính bằng giây, từ 1 đến 3600 | `300` |
| `WORKLOAD_AUTH_ACTIVE_KID` | Có khi bật WA | ID khóa RSA đang ký, duy nhất trong JWKS | `local-test-1` |
| `WORKLOAD_AUTH_PRIVATE_KEY_PATH` | Có khi bật WA | Đường dẫn file RSA private PEM PKCS#8 | `C:/<test-key-dir>/workload-private.pem` |
| `WORKLOAD_AUTH_PUBLIC_KEY_PATH` | Có khi bật WA | Đường dẫn file RSA public PEM X.509 | `C:/<test-key-dir>/workload-public.pem` |
| `WORKLOAD_AUTH_ROTATION_PUBLIC_KEYS` | Tùy chọn | Public key bổ sung theo dạng `kid=path,kid=path` | `local-test-2=C:/<test-key-dir>/next-public.pem` |
| `WORKLOAD_AUTH_INTROSPECTION_MODE` | Tùy chọn, mặc định `LEGACY` | Chọn `LEGACY`, `TRANSITION` hoặc `WORKLOAD_ONLY` | `TRANSITION` |
| `AUTH_INTERNAL_SERVICE_KEY` | Bắt buộc khi `LEGACY` hoặc `TRANSITION` | Shared key introspection test, ít nhất 32 byte UTF-8 | `<test-service-key>` |
| `WORKLOAD_AUTH_PAYMENT_CHECKOUT_ENABLED` | Tùy chọn, mặc định `false` | Bật client checkout | `true` |
| `WORKLOAD_AUTH_PAYMENT_CHECKOUT_SECRET_HASH` | Có khi bật checkout | Hash BCrypt cost 12 cho checkout | `<bcrypt-cost-12-checkout>` |
| `WORKLOAD_AUTH_PAYMENT_RECONCILIATION_ENABLED` | Tùy chọn, mặc định `false` | Bật client reconciliation | `true` |
| `WORKLOAD_AUTH_PAYMENT_RECONCILIATION_SECRET_HASH` | Có khi bật reconciliation | Hash BCrypt cost 12 cho reconciliation | `<bcrypt-cost-12-reconciliation>` |
| `WORKLOAD_AUTH_PAYMENT_OUTBOX_ENABLED` | Tùy chọn, mặc định `false` | Bật client outbox | `true` |
| `WORKLOAD_AUTH_PAYMENT_OUTBOX_SECRET_HASH` | Có khi bật outbox | Hash BCrypt cost 12 cho outbox | `<bcrypt-cost-12-outbox>` |

Các cờ client dưới đây mặc định `false`. Với từng client cần thử, đặt cờ thành `true` và nhập BCrypt cost 12 hash tương ứng. STS nhận nguyên giá trị hash có ký tự `$`.

| Client | Biến bật client | Biến chứa hash |
| --- | --- | --- |
| `property-rental-lookup` | `WORKLOAD_AUTH_PROPERTY_RENTAL_LOOKUP_ENABLED` | `WORKLOAD_AUTH_PROPERTY_RENTAL_LOOKUP_SECRET_HASH` |
| `rental-property-lookup` | `WORKLOAD_AUTH_RENTAL_PROPERTY_LOOKUP_ENABLED` | `WORKLOAD_AUTH_RENTAL_PROPERTY_LOOKUP_SECRET_HASH` |
| `property-owner-lookup` | `WORKLOAD_AUTH_PROPERTY_OWNER_LOOKUP_ENABLED` | `WORKLOAD_AUTH_PROPERTY_OWNER_LOOKUP_SECRET_HASH` |
| `billing-owner-lookup` | `WORKLOAD_AUTH_BILLING_OWNER_LOOKUP_ENABLED` | `WORKLOAD_AUTH_BILLING_OWNER_LOOKUP_SECRET_HASH` |
| `gateway-introspection` | `WORKLOAD_AUTH_GATEWAY_INTROSPECTION_ENABLED` | `WORKLOAD_AUTH_GATEWAY_INTROSPECTION_SECRET_HASH` |
| `billing-introspection` | `WORKLOAD_AUTH_BILLING_INTROSPECTION_ENABLED` | `WORKLOAD_AUTH_BILLING_INTROSPECTION_SECRET_HASH` |
| `payment-introspection` | `WORKLOAD_AUTH_PAYMENT_INTROSPECTION_ENABLED` | `WORKLOAD_AUTH_PAYMENT_INTROSPECTION_SECRET_HASH` |
| `property-introspection` | `WORKLOAD_AUTH_PROPERTY_INTROSPECTION_ENABLED` | `WORKLOAD_AUTH_PROPERTY_INTROSPECTION_SECRET_HASH` |
| `rental-introspection` | `WORKLOAD_AUTH_RENTAL_INTROSPECTION_ENABLED` | `WORKLOAD_AUTH_RENTAL_INTROSPECTION_SECRET_HASH` |
| `notification-introspection` | `WORKLOAD_AUTH_NOTIFICATION_INTROSPECTION_ENABLED` | `WORKLOAD_AUTH_NOTIFICATION_INTROSPECTION_SECRET_HASH` |
| `billing-settlement-rental` | `WORKLOAD_AUTH_BILLING_SETTLEMENT_RENTAL_ENABLED` | `WORKLOAD_AUTH_BILLING_SETTLEMENT_RENTAL_SECRET_HASH` |
| `billing-settlement-payment` | `WORKLOAD_AUTH_BILLING_SETTLEMENT_PAYMENT_ENABLED` | `WORKLOAD_AUTH_BILLING_SETTLEMENT_PAYMENT_SECRET_HASH` |
| `rental-billing-settlement` | `WORKLOAD_AUTH_RENTAL_BILLING_SETTLEMENT_ENABLED` | `WORKLOAD_AUTH_RENTAL_BILLING_SETTLEMENT_SECRET_HASH` |
| `rental-payment-settlement` | `WORKLOAD_AUTH_RENTAL_PAYMENT_SETTLEMENT_ENABLED` | `WORKLOAD_AUTH_RENTAL_PAYMENT_SETTLEMENT_SECRET_HASH` |
| `rental-property-lifecycle` | `WORKLOAD_AUTH_RENTAL_PROPERTY_LIFECYCLE_ENABLED` | `WORKLOAD_AUTH_RENTAL_PROPERTY_LIFECYCLE_SECRET_HASH` |

Điền `AUTH_DB_URL`, `AUTH_DB_USERNAME`, `AUTH_DB_PASSWORD` và `JWT_SECRET` của môi trường test. Trỏ `AUTH_DB_URL` tới schema test trên MySQL QA cổng `3307`. Cấu hình `AUTH_INTERNAL_SERVICE_KEY` theo chế độ introspection. Secret ký User JWT chỉ dùng ở Auth và dài ít nhất 32 byte UTF-8. Đặt `OWNER_BOOTSTRAP_PASSWORD` và `OWNER_BOOTSTRAP_EMAIL` test nếu cần tạo OWNER cho lần chạy mới.

### Billing Service

| Biến | Bắt buộc | Mục đích | Ví dụ |
| --- | --- | --- | --- |
| `WORKLOAD_BILLING_INTERNAL_ENABLED` | Có khi chạy case Billing có JWT, mặc định `false` | Bật xác minh workload và bảng scope | `true` |
| `WORKLOAD_BILLING_ISSUER` | Có khi bật chain | Issuer chính xác đã đặt ở Auth | `http://127.0.0.1:8081` |
| `WORKLOAD_BILLING_AUDIENCE` | Tùy chọn, mặc định `billing-service` | Audience Billing chấp nhận | `billing-service` |
| `WORKLOAD_BILLING_JWKS_URL` | Có khi bật chain | URL JWKS tin cậy của Auth | `http://127.0.0.1:8081/oauth2/jwks` |

Đặt `SPRING_DATASOURCE_URL` tới schema Billing test trên instance cô lập, ví dụ `jdbc:mysql://127.0.0.1:<MYSQL_TEST_PORT>/rental_billing_it_local`. Cấp `MYSQL_USER` và `MYSQL_PASSWORD` của schema test để Flyway và JPA khởi động. Giữ `AUTH_BASE_URL=http://127.0.0.1:8081` và cùng `AUTH_INTERNAL_SERVICE_KEY` test để kiểm tra User API.

### Registry, Gateway và Payment

- Dùng Eureka local ở `http://127.0.0.1:8761/eureka/`. Đặt `EUREKA_URL` nếu dùng địa chỉ khác. Registry dùng cổng `8761`, Auth `8081`, Billing `8084` và Gateway `8080` theo mặc định.
- Gateway dùng `AUTH_INTERNAL_BASE_URL=http://127.0.0.1:8081`, `AUTH_INTERNAL_SERVICE_KEY` test dùng chung với Auth và `FRONTEND_ORIGIN=http://localhost:4200` cho preflight local. Cấu hình Gateway chỉ cần các biến hiện có.
- Payment adapter thuộc phần tích hợp sau của Quốc. Các biến đề xuất dưới đây dành cho adapter tương lai. Dùng Postman đứng vào vị trí Payment khi chạy các case của nhánh này.

| Biến Payment dự kiến | Bắt buộc khi tích hợp | Mục đích | Ví dụ |
| --- | --- | --- | --- |
| `WORKLOAD_PAYMENT_TOKEN_URL` | Có | Gọi Auth trực tiếp | `https://auth.internal.example/oauth2/token` |
| `WORKLOAD_PAYMENT_BILLING_BASE_URL` | Có | Gửi request tới Billing nội bộ | `https://billing.internal.example` |
| `WORKLOAD_PAYMENT_CHECKOUT_CLIENT_SECRET` | Có cho checkout | Secret gốc của `payment-checkout` | `<checkout-client-secret>` |
| `WORKLOAD_PAYMENT_RECONCILIATION_CLIENT_SECRET` | Có cho reconciliation | Secret gốc của `payment-reconciliation` | `<reconciliation-client-secret>` |
| `WORKLOAD_PAYMENT_OUTBOX_CLIENT_SECRET` | Có cho outbox | Secret gốc của `payment-outbox` | `<outbox-client-secret>` |

## 2. Tạo khóa và credential test

Chạy PowerShell với Java 25 và OpenSSL. Trên Windows, Git for Windows có thể cung cấp `C:/Program Files/Git/usr/bin/openssl.exe` nếu `openssl.exe` chưa có trong `PATH`. Dùng thư mục test ngoài Git có quyền đọc giới hạn cho tài khoản chạy Auth.

```powershell
$waDir = Join-Path ([System.IO.Path]::GetTempPath()) ('rental-wa-test-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $waDir | Out-Null
$waOpenSsl = (Get-Command openssl.exe -ErrorAction SilentlyContinue).Source
if (-not $waOpenSsl) { $waOpenSsl = 'C:/Program Files/Git/usr/bin/openssl.exe' }
$waPrivate = Join-Path $waDir 'workload-private.pem'
$waPublic = Join-Path $waDir 'workload-public.pem'
& $waOpenSsl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out $waPrivate
if ($LASTEXITCODE -ne 0) { throw 'Could not generate the test RSA key' }
& $waOpenSsl pkey -in $waPrivate -pubout -out $waPublic
if ($LASTEXITCODE -ne 0) { throw 'Could not export the test public key' }
```

Dùng `$waPrivate` và `$waPublic` cho hai biến path trong STS. Đặt ID `local-test-1`. Tạo một secret ngẫu nhiên 32 byte và hash BCrypt cho mỗi client cần thử. Trước khi chạy, build module Auth để Maven tải Spring Security Crypto và Commons Logging vào local repository.

```powershell
$waRepo = Join-Path $env:USERPROFILE '.m2/repository'
$waCrypto = Join-Path $waRepo 'org/springframework/security/spring-security-crypto/7.1.1/spring-security-crypto-7.1.1.jar'
$waLogging = Join-Path $waRepo 'commons-logging/commons-logging/1.3.6/commons-logging-1.3.6.jar'
$waHashTool = Join-Path $waDir 'HashWorkloadSecret.java'
@'
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class HashWorkloadSecret {
    public static void main(String[] args) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        System.out.println(new BCryptPasswordEncoder(12).encode(input.readLine()));
    }
}
'@ | Set-Content -LiteralPath $waHashTool -Encoding ascii

$waSecrets = @{}
$waHashes = @{}
$waClientIds = @(
    'payment-checkout',
    'payment-reconciliation',
    'payment-outbox',
    'property-rental-lookup',
    'rental-property-lookup',
    'property-owner-lookup',
    'billing-owner-lookup',
    'gateway-introspection',
    'billing-introspection',
    'payment-introspection',
    'property-introspection',
    'rental-introspection',
    'notification-introspection',
    'billing-settlement-rental',
    'billing-settlement-payment',
    'rental-billing-settlement',
    'rental-payment-settlement',
    'rental-property-lifecycle',
    'rental-property-pricing'
)
$waRng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try {
    foreach ($waClient in $waClientIds) {
        $waBytes = New-Object byte[] 32
        $waRng.GetBytes($waBytes)
        $waSecrets[$waClient] = [Convert]::ToBase64String($waBytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
        $waHashes[$waClient] = $waSecrets[$waClient] | & java --class-path "$waCrypto;$waLogging" $waHashTool
        if ($LASTEXITCODE -ne 0) { throw 'Could not hash the test client secret' }
    }
} finally {
    $waRng.Dispose()
}
```

Dùng `Set-Clipboard -Value $waHashes['payment-checkout']` để dán hash vào STS. Dùng `Set-Clipboard -Value $waSecrets['payment-checkout']` để dán secret gốc vào Basic Auth của Postman. Lặp lại với các ID còn lại cần chạy. Dùng biến local hoặc Postman Vault cho giá trị test. Đặt lại clipboard bằng `Set-Clipboard -Value 'CLEARED'` sau khi chuyển giá trị và chỉ xuất bằng chứng đã che credential. Các file Java hỗ trợ và RSA test ở `$waDir` chỉ dùng trong lần chạy local này.

## 3. Import Postman và chạy bộ Workload

1. Import [Workload Authentication](../../postman/Rental%20Property%20-%20Workload%20Authentication.postman_collection.json) và [Rental Workload - LOCAL](../../postman/Rental%20Workload%20-%20LOCAL.postman_environment.json). Chọn environment này, nhập `checkoutSecret`, `reconciliationSecret`, `outboxSecret`, `testUsername`, `testPassword` vào giá trị local và đối chiếu `expectedIssuer`, `expectedKid` với STS. Để trống các biến token khi import. Với `WA-M03`, đặt collection variable `auth_password_077h` thành một giá trị test cố ý sai.
2. Dùng Run Configuration ở bước 1. Khởi động MySQL test trên `127.0.0.1:3307`, rồi **Service Registry → Auth Service → Billing Service → API Gateway**. Kiểm tra health của các service và đăng ký Eureka trước lần gọi qua Gateway.
3. Chạy theo thứ tự folder `WA-M01` đến `WA-M09`. Chạy từng folder hoặc các request cần cấu hình riêng ở `WA-M05`, `WA-M06` và `WA-M07` theo preconditions bên dưới. Khôi phục audience `billing-service` và TTL `300`, rồi bật chain Billing cho lần chạy `WA-M09`. Các nhóm này yêu cầu đổi cấu hình hoặc đợi qua thời gian hết hạn giữa các bước.
4. `WA-M01` dùng Basic Auth và `POST {{authBase}}/oauth2/token` với form `grant_type=client_credentials`. Postman dùng client ID và secret Base64url sinh ở bước 2. Đối chiếu scope với bảng sau.

| Username Basic Auth | `scope` để thử |
| --- | --- |
| `payment-checkout` | `billing.reservations.reserve billing.reservations.read billing.reservations.prepare` |
| `payment-reconciliation` | `billing.reservations.read billing.reservations.release` |
| `payment-outbox` | `billing.ledger.apply billing.ledger.ack.read` |

5. Dùng `WA-M02.1` để gọi `GET {{authBase}}/oauth2/jwks`. Lưu JSON public vào `$waDir/jwks.json` để kiểm chữ ký ở bước sau.

| Biến URL | Dùng cho | Giá trị local |
| --- | --- | --- |
| `baseUrl` | User API trong Auth Regression, Introspection và Gateway Integration | Template mặc định `http://localhost:8081`. Chọn `http://127.0.0.1:8080` trong environment local khi chạy qua Gateway. |
| `authBase` | Token, JWKS, OWNER Lookup và introspection gọi Auth trực tiếp | `http://127.0.0.1:8081` |
| `billingBase` | API Billing nội bộ gọi trực tiếp | `http://127.0.0.1:8084` |
| `gatewayBase` | Gateway trong Workload collection | `http://127.0.0.1:8080` |
| `propertyBaseUrl` | Các nhóm Property, Viewing, Staff Assignment, Room Hold và liên service | Template mặc định `http://localhost:8082` |

### Chạy riêng Auth Regression, Introspection và Gateway Integration

Import [Rental Auth - LOCAL (template)](../../postman/Rental%20Auth%20-%20LOCAL%20%28template%29.postman_environment.json) và điền các mật khẩu test cần thiết vào giá trị local. Dùng `ownerPassword` cho các bước OWNER, `customerPassword`, `customerNewPassword`, `staffPassword` cho các bước đăng nhập, đổi mật khẩu và phân quyền. Điền `internalServiceKey` test cho introspection và credential `recovery*` khi thực hiện luồng khôi phục tương ứng.

| Bộ | Cách chạy |
| --- | --- |
| Auth Regression, 57 request Auth | Import [Auth Regression](../../postman/Rental%20Property%20-%20Auth%20Service%20-%20Automated%20API%20Regression.postman_collection.json). Trong Runner, chọn các folder `01`, `02`, `03`, `04`, `05`, `06`, `07`, `08` theo tên. Dùng `baseUrl` của Auth trực tiếp hoặc Gateway của môi trường test. |
| Introspection, 30 request | Import [Introspection](../../postman/Rental_Auth_Introspection_30_RUN_COLLECTION.postman_collection.json). Dùng `WORKLOAD_AUTH_INTROSPECTION_MODE=LEGACY` cho collection này. `baseUrl` dùng cho API user. `authBase` gọi trực tiếp 14 request `/internal/auth/introspect`. |
| Gateway Integration, 15 request | Import [Gateway Integration](../../postman/Rental_Property_API_Gateway_15_Tests.postman_collection.json). Dùng bản local của Auth environment với `baseUrl` là Gateway và điền `customerPassword` test. Chạy khi Auth đã đăng ký Eureka. |
| Auth và liên service, 138 request | Chạy toàn bộ Auth Regression khi Auth, Property và các service downstream cần cho cấu hình test đã sẵn sàng. Kiểm tra `propertyBaseUrl`. Khởi động thêm Gateway và Eureka khi định tuyến qua Gateway. Mốc PASS trước đây áp dụng cho nhóm 57 request Auth, còn kết quả 138 request cần một lượt Runner riêng. |

### Kiểm chữ ký và claims tại máy local

Nạp public JWKS vừa lấy vào trình xác minh Nimbus. Chép riêng access token test từ Postman vào clipboard cho lần chạy này. Trình xác minh in claims sau khi xác minh chữ ký.

```powershell
$waNimbus = Join-Path $waRepo 'com/nimbusds/nimbus-jose-jwt/10.9.1/nimbus-jose-jwt-10.9.1.jar'
$waVerifier = Join-Path $waDir 'VerifyWorkloadJwt.java'
@'
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;

class VerifyWorkloadJwt {
    public static void main(String[] args) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var token = SignedJWT.parse(input.readLine().strip());
        var header = token.getHeader();
        var jwks = JWKSet.parse(Files.readString(Path.of(args[0])));
        if (!JWSAlgorithm.RS256.equals(header.getAlgorithm()) || header.getType() == null
                || !"at+jwt".equals(header.getType().toString())
                || !(jwks.getKeyByKeyId(header.getKeyID()) instanceof RSAKey key)
                || key.isPrivate() || !token.verify(new RSASSAVerifier(key))) {
            throw new IllegalStateException("Invalid workload signature or header");
        }
        System.out.println(token.getJWTClaimsSet());
    }
}
'@ | Set-Content -LiteralPath $waVerifier -Encoding ascii
Get-Clipboard -Raw | & java --class-path $waNimbus $waVerifier (Join-Path $waDir 'jwks.json')
Set-Clipboard -Value 'CLEARED'
```

Đối chiếu `iss` với STS, `aud` với audience trong registry, `sub` và `client_id` với ID được dùng trong Postman, `scope` với scope đã gửi, `exp - iat` với `expires_in` và `jti` giữa hai token cấp cho cùng client. Dùng trường `kid` từ JWKS và `WORKLOAD_AUTH_ACTIVE_KID` để xác nhận khóa đang hoạt động.

## 4. Test cases thủ công

Đường dẫn mẫu Billing bên dưới là `/internal/payment-reservations/11111111-1111-4111-8111-111111111111`. Dùng một thư mục evidence local cho ảnh chụp và kết quả, chỉ lưu status, header an toàn, claims test và `traceId`. Dùng case `WA-M06` để phân biệt quyền được cấp với controller nghiệp vụ.

| ID | Mục tiêu | Preconditions | Request hoặc thao tác | Kết quả mong đợi | Nội dung kiểm tra | Vị trí minh chứng |
| --- | --- | --- | --- | --- | --- | --- |
| `WA-M01` | Cấp token cho ba client | Auth bật, hash/secret đúng, TTL 300 | Gửi ba request ở bước 3 | `200` cả ba lượt | `Bearer`, `expires_in=300`, `scope`, hai cache header, bốn trường trong response | Postman response headers và body đã che token |
| `WA-M02` | Xác minh JWKS và chữ ký | Có token M01 và JWKS từ Auth | GET `{{authBase}}/oauth2/jwks`, chạy trình xác minh cho ba token | JWKS `200` và chữ ký hợp lệ | `alg`, `typ`, `kid`, đủ claims, `jti` thay đổi khi cấp lại, JWK chỉ có `kty`, `kid`, `use`, `alg`, `n`, `e` | Response JWKS public và output claims local |
| `WA-M03` | Từ chối sai secret | Client checkout đang bật | Gửi lại M01 với secret test sai | `401 invalid_client` | Basic challenge và cache header | Postman status, `WWW-Authenticate`, mã lỗi |
| `WA-M04` | Từ chối scope ngoài quyền | Secret checkout đúng | Yêu cầu `billing.reservations.release`, rồi gửi lần nữa với scope rỗng | `400 invalid_scope` cả hai lượt | Body OAuth và hai cache header | Postman response |
| `WA-M05` | Từ chối audience sai ở Auth và Billing | Auth và Billing cô lập, token checkout có quyền đọc | Gửi `audience=another-service` cho Auth. Sau đó đặt `WORKLOAD_BILLING_AUDIENCE=another-service`, khởi động lại Billing và gọi GET path mẫu với token có `aud=billing-service` | Auth `400 invalid_request`, Billing `401 UNAUTHORIZED` | JWT vẫn có `aud=billing-service`, lỗi Billing đủ 5 trường. Trả biến audience về `billing-service` sau test. | Claims đã xác minh, response Postman và `traceId` |
| `WA-M06` | Phân biệt gate, scope và controller | Auth và Billing chạy với cờ Billing mặc định, sau đó chạy với cờ `true` trên instance test | Gọi GET path mẫu với token checkout trước và sau khi bật. Sau khi bật, thử token outbox và request thiếu bearer. | Cờ tắt `401`, cờ bật và checkout đúng scope `404`, outbox `403`, thiếu bearer `401` | `404` xác nhận request qua security đến MVC khi `dev` chưa có controller. Với fixture trong test, request được cấp quyền trả `200` và client principal. | Postman status và `billing-service/target/surefire-reports/TEST-com.rental.billing.config.BillingWorkloadSecurityTest.xml` |
| `WA-M07` | Từ chối token hết hạn | Chain Billing bật và đúng issuer/audience | Đặt TTL Auth `5`, khởi động lại, cấp token checkout mới rồi đợi ít nhất `36` giây và GET path mẫu | `401 UNAUTHORIZED` | `exp - iat=5` và thời gian request qua cả 30 giây skew. Trả TTL về 300 sau test. | Postman status, claims và giờ chạy đã che token |
| `WA-M08` | Gateway chặn namespace nội bộ | Gateway đang chạy | Gọi `{{gatewayBase}}/internal`, `POST /oauth2/token`, `GET /oauth2/jwks` và `OPTIONS /oauth2/token` trên Gateway | `403` cho bốn request | Response Gateway và thời điểm. Auth trực tiếp trả kết quả M01/M02 theo cấu hình test. | Postman request URL, status và headers đã che |
| `WA-M09` | Xác minh hai luồng bearer tách biệt | Có tài khoản test, Billing chain bật và Gateway kết nối Auth | Chạy riêng folder `WA-M09` bằng **Collection Runner**, từ `WA-M09.0` trong cùng một iteration. Login, GET `/api/users/me`, cấp checkout JWT, gọi Billing với checkout JWT, rồi mới gửi hai request chéo. | Login, profile và cấp token `200`. Positive control Billing `404` từ MVC trên `dev`. Hai negative test `401`. | User JWT HS256 đang sống và profile khớp tài khoản. Checkout JWT RS256 đúng issuer, audience, client, scope và đang sống. Setup lỗi làm Runner kết thúc iteration trước negative tests. | Runner summary và status đã che credential |

Luồng `WA-M09` cấp token mới trong cùng lượt chạy, dọn `userToken` cũ và lưu hai token của lượt đó trong biến run-local. Chạy cả folder để có positive controls. `404` của Billing ở `WA-M09.0D` chỉ xác nhận JWT đã qua security chain và đến MVC khi controller Finance còn thiếu. [Postman Collection Runner](https://learning.postman.com/docs/tests-and-scripts/running-collections/building-workflows/)

### Kiểm OWNER Lookup và Introspection mới

1. Chạy Auth ở loopback với RSA test. Bật `property-owner-lookup`, `billing-owner-lookup` và `gateway-introspection` trong cấu hình test. Dùng Auth database QA đã có OWNER đang `ACTIVE` và đăng nhập để lấy User JWT test.
2. Với mỗi OWNER client, xin token ở `POST {{authBase}}/oauth2/token` và scope `auth.owner.read`. Gọi `GET {{authBase}}/internal/auth/owner` bằng Bearer Workload JWT. Chờ `200` với đúng `ownerUserId` của OWNER trong dữ liệu QA. Dùng fixture `InternalAuthSecurityTest` để kiểm trường hợp `404 OWNER_NOT_FOUND` và `409 OWNER_DATA_CONFLICT`.
3. Chuẩn bị token `gateway-introspection` với scope `auth.tokens.introspect`. Gọi `POST {{authBase}}/internal/auth/introspect` với JSON `{"token":"<raw-user-jwt>"}`. Thử lần lượt các chế độ dưới đây trên Run Configuration test. Ở mỗi lượt hợp lệ, so sánh `active` và các trường response với contract User JWT.

| Chế độ | Kiểm tra |
| --- | --- |
| `LEGACY` | Key hợp lệ trả `200 active:true`. Bearer-only trả `401 INVALID_SERVICE_KEY`. |
| `TRANSITION` | Key riêng hoặc bearer đúng đều trả `200 active:true`. Gửi cả hai header hoặc bearer lỗi trả `401 UNAUTHORIZED`. Owner lookup JWT dùng làm caller introspection trả `403 ACCESS_DENIED`. |
| `WORKLOAD_ONLY` | Bearer đúng trả `200 active:true`. Key riêng trả `401 UNAUTHORIZED`. Caller hợp lệ gửi một User JWT đã thu hồi trong body nhận `200 active:false`. |

4. Trả chế độ Auth test về `LEGACY` trước khi chạy lại các collection cũ. Kiểm `GET {{gatewayBase}}/internal/auth/owner` và `POST {{gatewayBase}}/internal/auth/introspect` để xác nhận Gateway chặn đường dẫn nội bộ.

`InternalAuthSecurityTest` và `BillingWorkloadSecurityTest` dùng MockMvc. `WorkloadOAuthEndpointTest` dùng Auth HTTP loopback và mock repository. Có thể chạy targeted mà không cần MySQL.

```powershell
.\service-registry\mvnw.cmd -B -ntp -f pom.xml -pl auth-service,api-gateway,billing-service -am '-Dtest=WorkloadClientRegistryTest,WorkloadOAuthEndpointTest,InternalAuthSecurityTest,GatewayWorkloadPolicyTest,BillingWorkloadSecurityTest' test
```

## 5. Chạy lại Maven với MySQL QA

Khởi chạy instance MySQL test đang dùng cho QA và xác minh port `3307`. Chạy các lệnh trong cửa sổ PowerShell riêng từ repository root. Đóng cửa sổ sau khi lấy báo cáo để bỏ biến môi trường của phiên. Hai tên schema có đuôi `_qa` là ví dụ và phải khớp các schema test được cấp cho `rental_qa`.

```powershell
if (-not (Test-NetConnection 127.0.0.1 -Port 3307 -InformationLevel Quiet)) {
    throw 'QA MySQL is required on 127.0.0.1:3307'
}
$waPassword = Read-Host 'Password of the local MySQL QA account rental_qa' -AsSecureString
$waQa = [System.Net.NetworkCredential]::new('rental_qa', $waPassword)
$waJdbc = 'jdbc:mysql://127.0.0.1:3307'
$waWrapper = '.\service-registry\mvnw.cmd'
Remove-Item Env:SPRING_DATASOURCE_URL, Env:SPRING_DATASOURCE_USERNAME, Env:SPRING_DATASOURCE_PASSWORD -ErrorAction SilentlyContinue

$env:AUTH_TEST_DB_URL = "$waJdbc/auth_test_db"
$env:AUTH_TEST_DB_USERNAME = $waQa.UserName
$env:AUTH_TEST_DB_PASSWORD = $waQa.Password
& $waWrapper -B -ntp -f pom.xml clean test

$env:BILLING_IT_DB_URL = "$waJdbc/rental_billing_it_qa"
$env:MYSQL_USER = $waQa.UserName
$env:MYSQL_PASSWORD = $waQa.Password
& $waWrapper -B -ntp -f pom.xml -pl billing-service -am -Pmysql-it verify

$env:PAYMENT_IT_DB_URL = "$waJdbc/rental_payment_it_qa"
$env:PAYMENT_IT_DB_USER = $waQa.UserName
$env:PAYMENT_IT_DB_PASSWORD = $waQa.Password
& $waWrapper -B -ntp -f pom.xml -pl payment-service -am '-Dtest=DepositReceiptMySqlIT' test

$env:PROPERTY_TEST_DB_USERNAME = $waQa.UserName
$env:PROPERTY_TEST_DB_PASSWORD = $waQa.Password
$env:SPRING_DATASOURCE_URL = "$waJdbc/rental_property_test_db"
& $waWrapper -B -ntp -f pom.xml -pl property-service -am -Pmysql-it verify

$env:RENTAL_TEST_DB_PASSWORD = $waQa.Password
$env:SPRING_DATASOURCE_USERNAME = $waQa.UserName
$env:SPRING_DATASOURCE_URL = "$waJdbc/rental_test"
& $waWrapper -B -ntp -f pom.xml -pl rental-service -am -Pmysql-it verify
```

`SPRING_DATASOURCE_URL` ở hai lượt cuối ghi đè port 3306 trong profile test của Property và Rental. Surefire ghi XML trong `target/surefire-reports`. Failsafe ghi XML trong `target/failsafe-reports`.
## 6. Settlement Workload Regression

### Điều kiện kiểm thử

- Auth Service đang chạy.
- Workload Authentication được bật.
- Bốn client Settlement được bật với BCrypt hash hợp lệ.
- RSA signing key, issuer và TTL được cấu hình đúng.
- TTL sử dụng trong bộ test là 300 giây.

### Postman Environment

Sử dụng environment Rental Workload - LOCAL.

| Biến | Giá trị |
| --- | --- |
| `billingSettlementPaymentSecret` | Secret gốc của billing-settlement-payment |
| `billingSettlementRentalSecret` | Secret gốc của billing-settlement-rental |
| `rentalBillingSettlementSecret` | Secret gốc của rental-billing-settlement |
| `rentalPaymentSettlementSecret` | Secret gốc của rental-payment-settlement |

Không commit, export hoặc chia sẻ credential thực tế.

### Thực hiện

Trong collection Rental Property - Workload Authentication,
chọn folder WA-ST - Settlement Workload regression và Run folder.

Không cần đăng nhập người dùng hoặc khởi động Billing,
Rental và Payment khi chỉ kiểm thử cấp Workload JWT.

| Test case | Nội dung | Expected HTTP |
| --- | --- | --- |
| WA-ST01 | Billing gọi Payment | 200 |
| WA-ST02 | Billing gọi Rental | 200 |
| WA-ST03 | Rental gọi Billing | 200 |
| WA-ST04 | Rental gọi Payment | 200 |
| WA-ST05 | Client chỉ đọc yêu cầu ghi kế hoạch | 400 |
| WA-ST06 | Sai client secret | 401 |
| WA-ST07 | Client chỉ đọc yêu cầu cancel | 400 |
| WA-ST08 | Kết hợp scope hợp lệ và không hợp lệ | 400 |
| WA-ST09 | Scope rỗng | 400 |
| WA-ST10 | Chỉ yêu cầu một scope hợp lệ | 200 |

Các assertion kiểm tra HTTP status, OAuth response,
JWT header, claims, audience, client ID, scope,
TTL và cache headers.

### Kết quả thực nghiệm

- Ngày kiểm thử: 14/12/2026.
- Tổng số request: 10.
- Tổng số assertions: 36.
- Passed: 36.
- Failed: 0.
- Errors: 0.
- Thời gian thực thi: 7.476 giây.

Kết quả: PASS.

Bộ kiểm thử xác nhận khả năng cấp token và giới hạn
scope tại Auth Service. Việc decode JWT không thay thế
xác minh chữ ký RSA. Kiểm thử bảo mật tại service nhận
và tích hợp nghiệp vụ Settlement thuộc giai đoạn tiếp theo.
## 7. Property Lifecycle Workload Regression

### 7.1. Điều kiện kiểm thử

- Auth Service đang chạy.
- Client `rental-property-lifecycle` được bật và có BCrypt hash cost 12 hợp lệ.
- Client `rental-property-lookup` được bật để kiểm thử cô lập quyền đọc và ghi.
- Sử dụng RSA key và JWKS hiện tại.
- Không lưu credential thực tế vào Git.

### 7.2. Postman Environment

| Variable | Nội dung |
|---|---|
| `rentalPropertyLifecycleSecret` | Secret gốc của Lifecycle client |
| `rentalPropertyLookupSecret` | Secret gốc của Lookup client |

Chạy hai folder:

- WA-PL - Property Lifecycle Workload regression.
- WA-PL-ISO - Read Write Client Isolation.

### 7.3. Test cases

| ID | Nội dung | HTTP mong đợi |
|---|---|---|
| WA-PL01 | Cấp token Lifecycle hợp lệ | 200 |
| WA-PL02 | Sai client secret | 401 |
| WA-PL03 | Sai audience | 400 |
| WA-PL04 | Lifecycle yêu cầu quyền đọc | 400 |
| WA-PL05 | Kết hợp scope hợp lệ và không hợp lệ | 400 |
| WA-PL06 | Scope rỗng | 400 |
| WA-PL07 | Lookup yêu cầu quyền đọc | 200 |
| WA-PL08 | Lookup yêu cầu quyền ghi | 400 |

### 7.4. Kết quả kiểm thử ngày 15/12/2026

- WA-PL: 6 requests, 20/20 assertions PASS, 4.680 giây.
- WA-PL-ISO: 2 requests, 7/7 assertions PASS, 1.944 giây.
- Tổng cộng: 8 requests, 27/27 assertions PASS.
- Maven Auth Regression: 152/152 PASS, BUILD SUCCESS, 30.645 giây.
- MySQL QA: auth_test_db, port 3307.

Bộ Postman này kiểm tra cấp token, JWT header và claims thông qua decode, OAuth error response và cô lập scope. Không thay thế kiểm thử xác minh chữ ký và thực thi nghiệp vụ tại Property Service.
## 8. Property Pricing Workload Regression

### 8.1. Điều kiện kiểm thử

- Auth Service đang chạy.
- Workload Authentication được bật.
- Client `rental-property-pricing` và `rental-property-lookup` được bật với BCrypt hash cost 12 hợp lệ.
- RSA signing key và issuer được cấu hình đúng.
- TTL của token là 300 giây.

### 8.2. Postman Environment

Sử dụng environment Rental Workload - LOCAL.

| Variable | Nội dung |
|---|---|
| `rentalPropertyPricingSecret` | Secret gốc của Pricing client |
| `rentalPropertyPricingToken` | Access token được cấp cho Pricing client |
| `rentalPropertyLookupSecret` | Secret gốc của Lookup client |

Secret gốc được sử dụng trong Postman Basic Auth. BCrypt hash được cấu hình tại Auth Service. Không commit credential hoặc access token thực tế.

### 8.3. Test cases

Chạy folder WA-PP - Property Pricing Workload regression bằng Collection Runner.

| ID | Nội dung | HTTP | OAuth error |
|---|---|---|---|
| WA-PP-01 | Cấp Pricing token hợp lệ | 200 | — |
| WA-PP-02 | Pricing yêu cầu quyền đọc phòng | 400 | invalid_scope |
| WA-PP-03 | Pricing yêu cầu quyền ghi phòng | 400 | invalid_scope |
| WA-PP-04 | Sai audience | 400 | invalid_request |
| WA-PP-05 | Sai client secret | 401 | invalid_client |
| WA-PP-06 | Lookup yêu cầu Pricing scope | 400 | invalid_scope |

### 8.4. Kết quả kiểm thử ngày 20/12/2026

- Tổng số request: 6.
- Tổng số assertions: 26.
- Passed: 26.
- Failed: 0.
- Skipped: 0.
- Errors: 0.
- Thời gian thực thi: 4.998 giây.
- Maven Auth Regression: 160/160 PASS.

Kết quả: PASS.

Bộ kiểm thử xác nhận khả năng cấp token và giới hạn scope tại Auth Service. Kiểm thử xác minh token tại Property Service và tích hợp nghiệp vụ Pricing thuộc giai đoạn tiếp theo.
