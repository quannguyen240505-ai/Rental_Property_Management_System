# Hướng dẫn tài khoản và sử dụng hệ thống

## Đăng ký và đăng nhập

Đăng ký công khai tạo tài khoản `CUSTOMER`. Dùng tên đăng nhập và mật khẩu để đăng nhập. Với API yêu cầu đăng nhập, dùng access token được cấp sau khi đăng nhập. Người dùng có thể xem và sửa các trường hồ sơ của mình theo API tài khoản. Sau khi đăng xuất hoặc đổi mật khẩu, access token cũ bị thu hồi.

Khi quên mật khẩu, gửi yêu cầu qua chức năng quên mật khẩu. Phản hồi của chức năng này giống nhau dù email có tồn tại hay không. Việc gửi thư khôi phục phụ thuộc cấu hình SMTP của môi trường đang chạy.

## Thông báo và trợ lý

Khi đăng nhập, người dùng có thể xem thông báo của mình và đánh dấu thông báo đã đọc. Trợ lý RAG trả lời các câu hỏi chung dựa trên bộ tài liệu hướng dẫn và kèm tên tài liệu tham khảo. Ví dụ có thể hỏi về cách xem phòng, điều kiện giữ phòng, hợp đồng và hóa đơn.
