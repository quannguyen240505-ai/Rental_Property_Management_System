# Rental AI Assistant — RAG backend

Gateway chuyển yêu cầu chat và tải tệp tới AI Service qua Eureka. Gateway và AI Service đều xác thực User JWT qua Auth introspection. AI Service gửi câu hỏi đến embedding-worker, đọc tối đa 5 chunk từ vector index Neo4j, lọc theo similarity rồi gửi câu hỏi và context đến Gemini. Phản hồi gắn nguồn và nguyên văn từng chunk đã dùng. Worker và Neo4j dùng kết nối nội bộ.

| Thành phần | Bản và cấu hình local |
|---|---|
| Java và Maven | Java 25, Spring Boot 4.1.1, Spring Cloud 2025.1.3, Neo4j Java Driver 6.1.0 |
| Python | 3.13.13, FastAPI 0.167.0, Uvicorn 0.56.0, Sentence Transformers 6.3.0, PyTorch 2.15.0 CPU, Neo4j Python Driver 5.28.8 |
| Embedding | `intfloat/multilingual-e5-small` revision `614241f`. Các tiền tố `query: ` và `passage: ` được tính trong giới hạn 512 token cùng token đặc biệt. Cửa sổ 384 token, overlap 64, stride 320, vector 384 chiều chuẩn hóa L2. [Model E5](https://huggingface.co/intfloat/multilingual-e5-small/tree/614241f622f53c4eeff9890bdc4f31cfecc418b3) |
| Neo4j | RentalRAG, Neo4j 5.26.34, database `neo4j`, vector index `rental_chunk_embedding` dùng cosine |
| Sinh câu trả lời | Gemini Flash-Lite qua `generateContent` |

## Khởi động local

Chạy Service Registry (`8761`), Auth Service (`8081`) và Gateway (`8080`) bằng cấu hình local hiện có. Gateway và AI Service dùng `AUTH_INTERNAL_SERVICE_KEY` của Auth theo cơ chế introspection `LEGACY`, hoặc nhánh shared key của `TRANSITION`.

### 1. Tạo venv và chạy Python Worker

Mở PowerShell ở thư mục gốc repository. Dùng interpreter trong `.venv` cho toàn bộ lệnh Python của worker.

```powershell
Set-Location embedding-worker
py -3.13 --version
py -3.13 -m venv .venv
.\.venv\Scripts\python.exe -m pip install --dry-run --only-binary=:all: -r requirements.txt
.\.venv\Scripts\python.exe -m pip install --only-binary=:all: -r requirements.txt
.\.venv\Scripts\python.exe -m pip check
.\.venv\Scripts\python.exe app.py
```

Lần đầu chạy worker cần tải model E5 về cache Hugging Face nếu cache chưa có model. Worker chỉ lắng nghe trên `127.0.0.1`. Khi model đã nạp xong, `GET http://127.0.0.1:8001/health` trả `{"status":"UP"}`. `POST /embed` nhận `{"text":"Tôi muốn gia hạn hợp đồng thuê trọ","type":"query"}`. `type` nhận `query` hoặc `passage`. Phản hồi thành công gồm `dimension: 384` và `embedding` chứa 384 số thực. Input rỗng, sai kiểu hoặc quá giới hạn trả `422`.

### 2. Xác nhận RentalRAG và ingest

Trong Neo4j Desktop, kiểm tra **RentalRAG** là instance đang chạy trên Bolt `127.0.0.1:7687` và HTTP `7474`, dùng phiên bản `5.26.34`. Kiểm tra tên instance ngay trong Desktop vì các instance nghiên cứu có thể dùng cùng địa chỉ mặc định. Chỉ chạy lệnh có `--confirm-rentalrag` khi đã xác nhận đúng instance. Mở một PowerShell khác ở thư mục gốc backend.

```powershell
Set-Location embedding-worker
$env:NEO4J_PASSWORD = [System.Net.NetworkCredential]::new(
    '', (Read-Host 'Mật khẩu RentalRAG' -AsSecureString)
).Password
.\.venv\Scripts\python.exe ingest.py --confirm-rentalrag
```

Script đọc `knowledge-base/*.md`, tạo constraint duy nhất cho `Document.id` và `Chunk.id`, rồi cập nhật Document và Chunk qua `HAS_CHUNK`. Chạy lại dùng ID theo tên tệp và thứ tự chunk. Mỗi lần cập nhật ghi trong một transaction theo tài liệu và dọn các chunk cũ của tài liệu đó. Dòng cuối báo vector index đã `ONLINE`. Chạy lại sau khi sửa tài liệu để các đoạn trích và tệp tải về cùng phiên bản.

### 3. Chạy AI Service trong STS

1. Import dự án dưới dạng **Existing Maven Projects** từ `pom.xml` ở gốc. Chọn JDK 25 và chạy **Maven → Update Project** cho `ai-service`.
2. Tạo **Run Configurations → Spring Boot App** với project `ai-service` và main class `com.rental.ai.AiServiceApplication`.
3. Trong **Environment**, đặt `AUTH_INTERNAL_SERVICE_KEY` khớp Auth và `NEO4J_PASSWORD` khớp RentalRAG. Để `GEMINI_API_KEY` và `GEMINI_MODEL` trống khi chưa có key.
4. Chạy cấu hình và kiểm tra `http://127.0.0.1:8088/actuator/health`. Tại Service Registry, đợi `AI-SERVICE` hiển thị `UP` để Gateway định tuyến được.

Có thể chạy AI Service từ thư mục gốc bằng wrapper sẵn có sau khi đặt biến cho process PowerShell.

```powershell
.\service-registry\mvnw.cmd -f ai-service/pom.xml spring-boot:run
```

Maven đưa tệp gốc từ `knowledge-base/` vào classpath của AI Service. Sau khi sửa tài liệu, chạy lệnh dưới đây từ thư mục gốc để làm mới tài liệu cho bản STS, rồi khởi động lại AI Service.

```powershell
.\service-registry\mvnw.cmd -f ai-service/pom.xml process-resources
```

Để chạy bản JAR, dùng cùng biến môi trường cho process PowerShell.

```powershell
.\service-registry\mvnw.cmd -B -ntp -f pom.xml -pl ai-service,api-gateway -am package
java -jar .\ai-service\target\ai-service-0.0.1-SNAPSHOT.jar
```

Khi có Gemini key, đặt `GEMINI_API_KEY` và `GEMINI_MODEL`, ví dụ model `gemini-3.1-flash-lite`, rồi khởi động lại AI Service. Ứng dụng truyền key qua `x-goog-api-key` và gửi câu hỏi cùng context tài liệu trong request `generateContent`. User JWT và thông tin từ Auth introspection chỉ dùng trong luồng xác thực. Hãy nhập câu hỏi chung và bỏ thông tin tài khoản khỏi nội dung câu hỏi. [Gemini 3.1 Flash-Lite](https://aistudio.google.com/docs/models/gemini-3.1-flash-lite) · [generateContent](https://aistudio.google.com/api-reference/generate-content/generate-content)

## Biến môi trường

| Biến | Mặc định hoặc yêu cầu | Thành phần |
|---|---|---|
| `AI_PORT` | `8088` | AI Service |
| `EMBEDDING_PORT` | `8001` | Python Worker |
| `EMBEDDING_WORKER_URL` | `http://127.0.0.1:8001`. Đổi cùng `EMBEDDING_PORT` nếu cần | AI Service |
| `EUREKA_ENABLED`, `EUREKA_URL` | `true`, `http://localhost:8761/eureka/` | Gateway, AI Service |
| `AUTH_INTERNAL_BASE_URL` | `http://localhost:8081` | Gateway, AI Service |
| `AUTH_INTERNAL_SERVICE_KEY` | Dùng cấu hình nội bộ hiện có của Auth, tối thiểu 32 byte UTF-8 | Gateway, AI Service |
| `NEO4J_URI`, `NEO4J_DATABASE`, `NEO4J_USERNAME` | `bolt://127.0.0.1:7687`, `neo4j`, `neo4j` | AI Service, ingestion |
| `NEO4J_PASSWORD` | Mật khẩu local của RentalRAG | AI Service, ingestion |
| `AI_SIMILARITY_THRESHOLD` | `0.915`, khoảng `[0, 1]` | AI Service |
| `GEMINI_API_KEY`, `GEMINI_MODEL` | Trống. Điền cả hai khi dùng Gemini | AI Service |

## API chat và tài liệu gốc

Gửi `POST http://localhost:8080/api/ai/chat` với `Authorization: Bearer <User JWT>` và `Content-Type: application/json`.

```json
{"question":"Hóa đơn đã phát hành tính lại theo bảng giá mới không?"}
```

Ví dụ phản hồi `200` khi có context và Gemini trả lời thành công.

```json
{
  "answer": "Hóa đơn đã phát hành giữ nguyên **đơn giá lúc lập**.",
  "sources": [
    {
      "title": "Hóa đơn, thanh toán và thu cọc",
      "source": "billing-and-payment.md",
      "chunkId": "rental-rag:billing-and-payment:001",
      "score": 0.95,
      "content": "Hóa đơn đã phát hành giữ nguyên đơn giá dù bảng giá sau đó thay đổi."
    }
  ]
}
```

Trong ví dụ, `content` được rút gọn để minh họa. Phản hồi thực tế chứa nguyên văn chunk đã đưa vào context. Khi không có chunk phù hợp, API trả `200`, thông báo thiếu thông tin và `sources: []`. Câu hỏi tối đa 1.000 ký tự và phải vừa cửa sổ 512 token của E5. Gateway giới hạn body 16 KB. AI Service xử lý đồng thời tối đa hai luồng RAG. Context tối đa 10.000 ký tự. Timeout đọc của Auth, Worker và Gemini lần lượt là 3, 8, 18 giây. Transaction đọc Neo4j giới hạn 3 giây và Gateway chờ chat upstream tối đa 35 giây.

| HTTP | Điều kiện hoặc `code` |
|---|---|
| `400` | `AI_INVALID_QUESTION` |
| `401` | User JWT thiếu, sai, hết hạn hoặc bị thu hồi |
| `413` | Body vượt giới hạn Gateway |
| `429` | `AI_BUSY` |
| `503` | `AI_GENERATION_NOT_CONFIGURED`, `AI_GENERATION_UNAVAILABLE`, `AI_EMBEDDING_UNAVAILABLE`, `AI_NEO4J_UNAVAILABLE`, `AI_VECTOR_INDEX_UNAVAILABLE`, hoặc Auth/route không khả dụng |

Lỗi từ nghiệp vụ AI có JSON `{"code":"...","message":"..."}`. Lỗi tại Gateway hoặc tầng xác thực có thể chỉ có HTTP status.

Tải tệp gốc qua `GET http://localhost:8080/api/ai/documents?name=pricing-and-fees.md` với cùng User JWT. Tệp trả về ở dạng Markdown UTF-8. Xem các trường nguồn, tên tệp hợp lệ và lỗi tải trong [API Contract](../api-contract/API_CONTRACT.md#13-trợ-lý-rental--quân-ai-service).

Import [Postman collection](../../postman/Rental_RAG_Chat.postman_collection.json) và lưu User JWT đăng nhập trong Postman Local Vault dưới tên `rental-user-jwt`. Collection có các request hỏi hóa đơn, hỏi ngoài chủ đề, gửi câu hỏi rỗng, kiểm tra thiếu JWT và tải tài liệu. [Postman Local Vault](https://learning.postman.com/docs/use/postman-vault/use-vault-secrets)

## Kiểm thử

Từ thư mục gốc, chạy kiểm thử tự động của AI Service và Gateway. Sau đó chạy pytest trong thư mục worker.

```powershell
.\service-registry\mvnw.cmd -B -ntp -f pom.xml -pl ai-service,api-gateway -am test
Push-Location embedding-worker
.\.venv\Scripts\python.exe -m pytest -q
Pop-Location
```

Mặc định các bài kiểm thử dùng fixture hoặc mock. Chạy riêng smoke test của model thật từ thư mục `embedding-worker`.

```powershell
$env:RAG_TEST_REAL_EMBEDDING = '1'
.\.venv\Scripts\python.exe -m pytest -q -k test_real_cpu_model
```

Sau khi xác nhận RentalRAG và ingest, chạy kiểm thử tích hợp chỉ đọc từ thư mục gốc. Dùng PowerShell đã đặt `NEO4J_PASSWORD`.

```powershell
$env:RAG_TEST_RENTALRAG = '1'
.\service-registry\mvnw.cmd -B -ntp -f ai-service/pom.xml '-Dtest=Neo4jVectorStoreIT' test
```

Dùng [bộ 30 câu đánh giá](RAG_EVALUATION.md) để đối chiếu nguồn tài liệu, điều chỉnh ngưỡng và kiểm tra câu trả lời khi đã cấu hình Gemini. Nghiệp vụ trong bộ tài liệu dựa trên source tại baseline và [API Contract](../api-contract/API_CONTRACT.md). Các luồng còn ở trạng thái thiết kế được ghi ngay trong tài liệu.
