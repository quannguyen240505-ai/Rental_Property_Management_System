# Kiểm tra và triển khai Tenant Profile V16

Rental cho phép một hồ sơ cho mỗi `user_id` có giá trị và nhiều hợp đồng cho mỗi hồ sơ. Hồ sơ legacy có `user_id IS NULL` vẫn tồn tại độc lập. V16 kiểm tra nhóm trùng và hợp đồng tham chiếu hồ sơ bị thiếu, sau đó thêm một UNIQUE index trên `user_id`. V16 dùng MySQL/InnoDB và gồm một lệnh DDL nguyên tử. Flyway ghi schema history riêng với DDL.

## Đối chiếu trước khi migration

1. Tạm dừng các tiến trình ghi Rental và các worker liên quan đến hợp đồng, cọc, thanh toán, thanh toán khi trả phòng và cấp quyền. Ghi lại phiên bản Flyway hiện tại, lấy một bản backup nhất quán và khôi phục đủ sáu schema trên MySQL độc lập. Kiểm tra danh tính máy chủ trước khi kết nối.
2. Chạy [SQL kiểm tra](../../database/tenant_profile_integrity_checks.sql) trên bản khôi phục. Với mỗi nhóm trùng, lưu danh sách hồ sơ, hợp đồng và cọc liên quan vào biên bản nội bộ. Đối chiếu Auth `users`, `tenant_role_grants`, trạng thái Room Hold, chứng từ Payment và số dư Rental. Khi kiểm tra role grant, đối chiếu đồng thời `tenant_profile_id`, `target_id` và `contract_id`.
3. Tìm các UUID hồ sơ ở dạng BINARY(16), dạng chuỗi và JSON trong các schema, outbox và kho sự kiện đang dùng. Đối chiếu cả dữ liệu ngoài bản dump, chẳng hạn bản tin còn chờ xử lý, tích hợp độc lập và bản xuất kiểm toán. Payment và Billing thường tham chiếu gián tiếp qua `contract_id` hoặc Auth user ID. Kiểm tra luồng này cùng với các foreign key.
4. Dừng nếu có UUID chưa rõ nguồn gốc, hồ sơ có liên kết xung đột, quyền TENANT hoặc chứng từ tài chính chưa đối chiếu được. Lập và xin duyệt ánh xạ từng nhóm trùng. Ưu tiên giữ UUID đã gắn với hợp đồng và chứng từ nếu kết quả đối chiếu đầy đủ cho phép. Việc xử lý các hồ sơ còn lại cần quyết định riêng, gồm cách lưu lịch sử, chủ thể phê duyệt và cách phục hồi. Diễn tập kế hoạch trên bản khôi phục, đối chiếu từng hợp đồng và số dư, rồi mới thực hiện kế hoạch đã duyệt trên môi trường đích.
5. Chạy lại SQL kiểm tra. Điều kiện chạy V16 gồm 0 nhóm trùng, 0 tham chiếu mồ côi, bảng InnoDB và đối chiếu hợp đồng, tiền cọc, số dư, chứng từ đạt yêu cầu. Chạy Flyway khi các tiến trình ghi vẫn đang dừng. Chạy lại SQL sau V16 và kiểm tra schema history, UNIQUE index, hồ sơ NULL và số liệu trước/sau. Khởi động Rental và Property từ cùng phiên bản backend rồi kiểm tra UC06.


Khi cả Auth và Rental được khôi phục cùng máy chủ, truy vấn sau đếm role grant có bằng chứng sai lệch. Chạy trên bản sao và xác minh tên schema trước.

```sql
SELECT COUNT(*) AS inconsistent_tenant_grants
FROM auth_db.tenant_role_grants AS g
LEFT JOIN rental_rental_db.tenant_profiles AS p ON p.id = g.tenant_profile_id
LEFT JOIN rental_rental_db.rental_contracts AS c ON c.id = g.contract_id
WHERE p.id IS NULL OR c.id IS NULL
   OR NOT (p.user_id <=> g.target_id)
   OR NOT (c.tenant_profile_id <=> g.tenant_profile_id);
```

## Phục hồi khi V16 thất bại

- Giữ các tiến trình ghi ở trạng thái dừng. Đối chiếu `flyway_schema_history`, UNIQUE index và dữ liệu với bản backup đã diễn tập. DDL có implicit commit, vì vậy cần kiểm tra schema thực tế ngay cả khi Flyway báo lỗi.
- Nếu V16 có một hàng thất bại và index chưa tồn tại, xử lý nguyên nhân theo biên bản đã duyệt. Xác nhận các migration trước vẫn khớp, rồi chạy `flyway repair` với cùng cấu hình và locations đã kiểm tra. Thử lại V16 sau khi chạy lại truy vấn kiểm tra.
- Nếu index đã tồn tại nhưng schema history có trạng thái bất nhất, hoặc bất kỳ dữ liệu tài chính nào khác với đối chiếu, giữ nguyên hiện trường. Xác minh và phê duyệt phương án phục hồi trên bản sao trước. Khi cần khôi phục sau thao tác đối soát dữ liệu, dùng bản backup nhất quán của các schema liên quan cùng phiên bản ứng dụng. Kiểm tra đầy đủ trước khi mở lại luồng ghi.

## API áp dụng cho UC06

`POST /api/tenant-profiles` dùng bearer của OWNER. Rental xác minh UUID qua Auth `GET /api/users/{id}`. Tài khoản đích phải là CUSTOMER hoặc TENANT và ở trạng thái ACTIVE. Rental lấy địa chỉ Auth từ origin của `AUTH_INTROSPECT_URL`. Với payload hợp lệ, API trả `201` khi tạo mới, `200` khi tái sử dụng, `404` khi thiếu tài khoản, `422` khi tài khoản bị khóa hoặc sai vai trò, và `503` khi Auth không khả dụng hoặc trả dữ liệu không hợp lệ. Hợp đồng dùng `id` của hồ sơ trả về. Với `userId: null`, OWNER vẫn có thể tạo hồ sơ legacy riêng.
