# Hóa đơn, thanh toán và thu cọc

## Hóa đơn

Chủ trọ (`OWNER`) lập hóa đơn theo hợp đồng và kỳ thanh toán. Hóa đơn mới có trạng thái `DRAFT`. Hóa đơn đủ điều kiện phát hành chuyển sang `ISSUED`. Hệ thống chặn tạo trùng hóa đơn cùng hợp đồng và kỳ. Các dòng hóa đơn lưu số lượng, đơn giá và thành tiền tại thời điểm lập, nên không dùng bảng giá mới để tính lại hóa đơn đã phát hành.

## Thu cọc giữ phòng

`OWNER` hoặc `STAFF` được phép phụ trách khu có thể ghi nhận khoản thu cọc khi lượt giữ phòng còn hiệu lực và đủ điều kiện. Phiếu thu mới mang trạng thái `REPORTED`. Chủ trọ xác minh phiếu thu ở bước riêng. Phiếu thu `REPORTED` chưa xác nhận tiền cọc. Gửi lại yêu cầu thu cọc giống hệt từ cùng người thu trả về phiếu cũ khi quyền truy cập còn hợp lệ.

## Thanh toán trực tuyến

API Contract mô tả giao dịch thanh toán hóa đơn qua sandbox là **thiết kế**. Theo thiết kế, chỉ giao dịch `SUCCESS` đã xác minh mới được ghi nhận giảm công nợ một lần. Trạng thái đang chờ, thất bại hoặc hủy chưa giảm công nợ. Tài liệu chưa xác nhận phương thức thanh toán trực tuyến đang vận hành.
