# API hoàn thiện nghiệp vụ tài chính

## Cọc bổ sung bằng tiền mặt

1. OWNER ghi nhận khoản đã nhận bằng `POST /api/payments/contracts/{contractId}/deposit-topups`. Payment đối chiếu hợp đồng nháp, phòng, khu trọ, khách hàng, Hold nếu có và hạn mức tiền cọc chưa thu. Tạo phiếu ở trạng thái `REPORTED`. Tiếp tục dùng cùng `idempotencyKey` khi đối chiếu lại đúng lần thu.
2. CUSTOMER xem phiếu của chính mình bằng `GET /api/deposit-receipts/me?includeTopups=true`. Nếu bỏ tham số, API trả danh sách phiếu giữ phòng như trước. Các dòng TOPUP có thêm `contractId`. `customerConfirmed` cho biết khách đã xác nhận. TENANT có quyền đọc lịch sử của cùng UUID.
3. CUSTOMER xác nhận đã thực giao tiền mặt bằng `POST /api/deposit-receipts/{receiptId}/topup-customer-confirm` với body `{}`. Payment lấy danh tính từ phiên đã xác thực và khóa dòng phiếu theo mã phiếu và UUID khách. Phản hồi 200 trả dòng TOPUP đã xác nhận. Gửi lại cùng phiếu đã xác nhận trả 200 mà chỉ có một bản ghi xác nhận. UUID ngoài tài khoản trả 404. TENANT và các vai trò khác trả 403. Phiếu chuyển khoản và phiếu lịch sử đã xác minh trước thay đổi này trả 409 nếu chưa từng xác nhận.
4. OWNER tải lại danh sách TOPUP để xem `customerConfirmedAt`, sau đó xác minh bằng `POST /api/payments/contracts/{contractId}/deposit-topups/{receiptId}/verify`. Phiếu tiền mặt chưa có xác nhận trả 409 với mã `TOPUP_CASH_CONFIRMATION_REQUIRED`. Bước xác minh tiếp tục đối chiếu danh tính, trạng thái và giới hạn cọc hiện tại. Phiếu chuyển khoản tiếp tục xác minh theo luồng hiện có. Phiếu `OWNER_VERIFIED` lịch sử tiếp tục giữ trạng thái và lịch sử đã ghi.
5. Rental áp dụng phiếu `OWNER_VERIFIED` đủ điều kiện bằng `POST /api/contracts/{id}/deposits/topups` với `receiptId`. Đối chiếu số cọc yêu cầu, đã áp dụng, còn thiếu và các dòng thực tế qua `GET /api/contracts/{id}/deposits` và `GET /api/contracts/{id}/deposit-summary`. Payment chỉ ghi dấu xác nhận ở bước 3. Sổ cọc chỉ thay đổi ở bước áp dụng phiếu trong Rental. Cọc là nghĩa vụ phải hoàn/cấn trừ theo hợp đồng.

## Chỉ số công tơ hợp đồng

Khi ghi hoặc xác minh chỉ số, Billing kiểm tra tính liên tục dưới khóa phòng và loại tiện ích. Chỉ số phải nằm giữa các chỉ số hiện hành trước và sau của cùng công tơ. Chỉ số công tơ mới không được thấp hơn giá trị ban đầu lúc thay. Hiệu chỉnh giá trị ban đầu phải phù hợp các chỉ số đã ghi cho công tơ mới. Bản ghi bị tranh chấp hoặc đã bị thay thế khỏi phiên bản hiện hành được loại khỏi phép so sánh. Chỉ số sai thứ tự trả 409 `METER_INDEX_DECREASED`. Thời điểm lắp hoặc đo trong tương lai trả 400 `INVALID_MEASURED_AT`. Gửi lại cùng dữ liệu, ảnh và người ghi trả bản ghi gốc theo cơ chế hiện có.

## Đọc tiến độ quyết toán

`GET /api/settlements/{settlementId}/ledger/progress` dành cho OWNER. Phản hồi gồm `billing` từ sổ quyết toán và `payment` từ xác minh chứng từ hiện có. `payment` bằng `null` trước khi sổ được hoàn tất hoặc khi Payment chưa có kế hoạch. Billing gọi Payment qua quyền workload `payment.refunds.read` và kiểm tra khớp mã quyết toán, hợp đồng và trả phòng. Sai định danh trả 409. Lỗi kết nối dịch vụ trả lỗi để giao diện yêu cầu đối chiếu lại.

FE dùng GET khi tải lại trạng thái và hiển thị chứng từ theo kết quả đã lưu. Các lệnh giữ cọc, ghi cấn trừ, xác nhận chứng từ, hoàn tất và hủy tiếp tục đi qua các API ghi riêng. Billing và Rental vẫn kiểm tra số tiền, ACK và trạng thái ở từng lệnh.
