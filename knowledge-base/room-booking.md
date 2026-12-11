# Tìm phòng, đăng ký xem và giữ phòng

Khách có thể xem danh sách và chi tiết các phòng còn trống đã công khai mà chưa cần đăng nhập. Sau khi đăng nhập, `CUSTOMER` hoặc `TENANT` chọn phòng và gửi yêu cầu xem với thời gian bắt đầu, kết thúc. Khách xem các lịch của mình. `OWNER` hoặc `STAFF` trong phạm vi được giao tiếp nhận và cập nhật kết quả xem phòng.

Lịch xem phòng và lượt giữ phòng là hai nghiệp vụ riêng. Sau khi lịch xem có kết quả `COMPLETED`, `OWNER` hoặc `STAFF` được phân công có thể lập lượt giữ phòng từ lịch đó. Khi lập lượt giữ, trạng thái chờ xác minh là `PENDING_VERIFICATION` và phòng chuyển sang `RESERVED_PENDING`. `OWNER` thực hiện duyệt lượt giữ sau bước xác minh cọc. Khi duyệt thành công, lượt giữ là `APPROVED` và phòng là `RESERVED`.

Lượt giữ đã duyệt có thể là căn cứ để lập hợp đồng nháp khi Rental xác minh phòng, lượt giữ và hồ sơ khách khớp nhau.
