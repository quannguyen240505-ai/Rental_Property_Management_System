# Hướng dẫn hợp đồng thuê

`OWNER` lập hợp đồng nháp (`DRAFT`) sau khi đã có hồ sơ người thuê và phòng đủ điều kiện ký. Hợp đồng nháp ghi phòng, hồ sơ người thuê, ngày bắt đầu, ngày kết thúc, tiền thuê và tiền cọc yêu cầu. Ngày kết thúc phải sau ngày bắt đầu. Trường hợp ký từ một lượt giữ phòng đã duyệt, lượt giữ và người thuê phải khớp hồ sơ. `OWNER` kiểm tra điều kiện trước khi kích hoạt hợp đồng.

## Hợp đồng mẫu — dữ liệu minh họa

- Bên cho thuê và bên thuê: điền khi ký.
- Phòng, thời hạn thuê: ghi theo lựa chọn và thời gian hai bên thống nhất.
- Giá thuê, tiền cọc, kỳ thanh toán và điều kiện hoàn cọc: điền theo thỏa thuận thực tế.

Mẫu minh họa chỉ liệt kê trường thông tin. Tài liệu chưa có mức tiền mặc định hoặc điều khoản tính phạt.

## Gia hạn hợp đồng

API Contract mô tả luồng **thiết kế** cho phép `TENANT` sở hữu hợp đồng gửi yêu cầu gia hạn ở trạng thái `PENDING`, sau đó người có thẩm quyền duyệt hoặc từ chối. Yêu cầu gửi đi chưa làm đổi hạn hợp đồng. Luồng gửi và duyệt gia hạn chưa có endpoint triển khai ở baseline này.
