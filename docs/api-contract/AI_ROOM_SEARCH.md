# Tìm phòng theo ngữ nghĩa

## Phạm vi và kiến trúc

| Giai đoạn | Trạng thái |
| --- | --- |
| Phase 1 | Workload authentication cho Property → AI và AI → Property |
| Phase 2 | Room Vector Index, đồng bộ snapshot và truy xuất ngữ nghĩa nội bộ |
| Phase 3 | Property Snapshot API, lọc cứng, Keyword Search và hợp nhất bằng RRF |
| Phase 4 | Xếp hạng lại bằng Cross-Encoder |
| Phase 5 | Tích hợp FE |

Chatbot RAG tiếp tục dùng /api/ai/chat, /api/ai/documents, endpoint worker /embed, Document, Chunk và index rental_chunk_embedding. Tìm phòng dùng đường nội bộ riêng và /embed-room của cùng Embedding Worker. Worker chia sẻ một mô hình intfloat/multilingual-e5-small đã nạp và khóa inference với RAG. Tìm phòng không gọi Gemini.

Hai chiều tích hợp qua URL nội bộ. Gateway hiện chặn /internal/** trước khi xác thực người dùng và chỉ định tuyến hai endpoint RAG công khai. Phase 2 chưa cung cấp Hybrid Search cho người dùng vì Property chưa hợp nhất kết quả bằng RRF.

## Workload authentication

| Client ID | Audience | Scope |
| --- | --- | --- |
| property-ai-room-search | ai-service | ai.rooms.search |
| ai-property-room-sync | property-service | property.rooms.search-snapshot.read |

Auth cấp JWT qua POST /oauth2/token với grant client_credentials. Hai đăng ký mặc định vô hiệu hóa và dùng BCrypt cost 12. AI xác minh chữ ký RS256 từ JWKS, typ=at+jwt, kid, issuer, đúng một audience, hạn và thời gian phát hành, sub == client_id, client ID và scope. Hai endpoint room dùng security chain riêng. User JWT và X-Service-Key không cấp quyền. Đồng hồ cho phép chênh lệch 30 giây. JWKS có cache và timeout hữu hạn.

AI lấy token outbound theo đúng audience và scope, giữ token đến 30 giây trước hạn. Property trả 401 hoặc 403 thì trạng thái token cache bị xóa. Lượt đồng bộ sau có thể lấy token mới sau khi xử lý cấu hình. Cùng một HTTP request không được gửi lại tự động. Token, secret, response upstream và nội dung phòng không được ghi log.

## API nội bộ của AI

POST /internal/ai/rooms/search với Content-Type application/json.

~~~json
{
  "query": "phòng có gác, mát mẻ, nhà vệ sinh riêng",
  "eligibleRoomIds": ["11111111-1111-4111-8111-111111111111"],
  "topK": 30
}
~~~

~~~json
{
  "matches": [
    {"roomId": "11111111-1111-4111-8111-111111111111", "score": 0.94}
  ]
}
~~~

- Body tối đa 64 KiB. Query từ 1 đến 200 ký tự sau khi bỏ khoảng trắng đầu/cuối. topK là số nguyên từ 1 đến 50.
- eligibleRoomIds là mảng tối đa 1.000 UUID dạng chuẩn. UUID chuẩn hóa thành chữ thường trước khi kiểm tra trùng. Danh sách rỗng trả matches rỗng mà không gọi Neo4j hay Worker.
- Chỉ đọc vector của các ID đã truyền và đúng modelVersion. Nếu chưa có vector phù hợp, trả danh sách rỗng. Property chịu trách nhiệm lọc giá, diện tích, trạng thái sẵn sàng và công khai trước khi gọi, đồng thời kiểm tra lại tính đủ điều kiện trước khi trả kết quả công khai ở Phase 3.
- Tính cosine chính xác trên tập ứng viên đã lọc. E5 trả vector chuẩn hóa L2, nên tích vô hướng là cosine. Điểm trả là (1 + clamp(cosine, -1, 1)) / 2, hữu hạn và trong miền [0,1]. Sắp xếp giảm dần theo điểm, rồi tăng dần theo UUID chuẩn hóa. Ngưỡng riêng xét theo thang điểm này, mặc định 0 để giữ ứng viên trước khi đánh giá chất lượng.
- Tối đa hai tác vụ tìm phòng đồng thời theo mặc định, cấu hình được trong miền 1–2. Luồng xử lý không có hàng đợi. Thời hạn trả kết quả 15 giây, Worker tối đa 8 giây mỗi request, Neo4j có thời hạn giao dịch 5 giây cùng giới hạn kết nối của driver. Response chỉ trả ID và điểm.

| HTTP | Mã | Trường hợp |
| --- | --- | --- |
| 400 | ROOM_SEARCH_INVALID_REQUEST, ROOM_SEARCH_INVALID_QUERY | JSON, giới hạn đầu vào hoặc giới hạn token |
| 401 | ROOM_SEARCH_UNAUTHORIZED | Thiếu token, token không hợp lệ hoặc sai issuer/audience |
| 403 | ROOM_SEARCH_FORBIDDEN | JWT hợp lệ nhưng sai client hoặc scope |
| 413 | ROOM_SEARCH_REQUEST_TOO_LARGE | Body vượt giới hạn |
| 429 | ROOM_SEARCH_BUSY | Hết chỗ xử lý |
| 503 | ROOM_EMBEDDING_UNAVAILABLE, ROOM_VECTOR_STORE_UNAVAILABLE, ROOM_SEARCH_TIMEOUT, ROOM_SEARCH_UNAVAILABLE, ROOM_SEARCH_JWKS_UNAVAILABLE | Thành phần phụ thuộc, phiên bản mô hình hoặc thời hạn không đáp ứng |
| 501 | ROOM_RERANK_NOT_IMPLEMENTED | POST /internal/ai/rooms/rerank đã qua xác thực, chưa có nghiệp vụ |

Property có thể fallback sang Keyword Search khi tích hợp Phase 3. Endpoint tìm phòng không tự thực hiện fallback.

## Snapshot Property, nội dung và Neo4j

AI gửi GET /internal/rooms/search-snapshot với workload token. API này do Property triển khai ở Phase 3. Response phải là **toàn bộ** các phòng AVAILABLE và công khai, không phân trang hoặc gửi delta.

~~~json
{
  "rooms": [
    {
      "roomId": "11111111-1111-4111-8111-111111111111",
      "code": "M304",
      "title": "Phòng có gác lửng",
      "description": "Có máy lạnh và WC riêng",
      "propertyName": "Minh An",
      "address": "Quy Nhơn"
    }
  ]
}
~~~

- Property chỉ cung cấp văn bản đã được duyệt công khai và bỏ dữ liệu khách thuê, liên hệ, hợp đồng và tài chính. AI đọc đúng sáu trường trên. roomId chỉ làm định danh. AI chuẩn hóa Unicode NFKC và khoảng trắng, bỏ URL, email, chuỗi số liên hệ, UUID, giá hoặc diện tích có đơn vị nhận diện được, và dòng có nhãn dữ liệu nhạy cảm. Văn bản tự do không có nhãn vẫn cần được Property kiểm tra từ nguồn.
- contentHash là SHA-256 dạng hex của UTF-8 với dòng phiên bản room-text-v1, rồi tên phòng, khu trọ, vị trí, mã phòng và mô tả chuẩn hóa. Các dòng phân cách bằng LF. Hash không gồm ID phòng và không gồm thời điểm lập chỉ mục. Không lưu văn bản phòng hoặc địa chỉ trực tiếp trong Neo4j.
- Worker dùng tiền tố passage: cho phòng và query: cho câu tìm kiếm. Mỗi tiêu đề có ngân sách token riêng, giữ các trường quan trọng trước khi cắt mô tả bằng tokenizer. Tiền tố và token đặc biệt nằm trong giới hạn 512. Vector có 384 chiều. modelVersion mặc định là tên mô hình kèm Git revision và phiên bản xử lý room-v1. Worker trả version thực tế, AI kiểm tra khớp trước khi lập chỉ mục và tính điểm. Khi đổi mô hình hoặc hợp đồng token hóa, triển khai đồng thời hai phía và đồng bộ lại.
- Node RoomVector có roomId duy nhất, contentHash, embedding, modelVersion và indexedAt. Index rental_room_embedding có 384 chiều và cosine. AI khởi tạo schema khi đồng bộ snapshot hợp lệ và khác rỗng, kiểm tra lại cấu hình để tránh dùng nhầm chỉ mục. [Neo4j 5 Vector Indexes](https://neo4j.com/docs/cypher-manual/5/indexes/semantic-indexes/vector-indexes/)
- Scheduler mặc định OFF. Sau khi bật, chu kỳ mặc định 60 giây, tính sau khi lượt trước hoàn tất. Mỗi tiến trình dùng guard cục bộ. Một lease có hạn trên node điều phối riêng bảo vệ giữa các tiến trình cùng database. Upsert và xóa kiểm tra chủ lease trong giao dịch ghi. Snapshot bị từ chối nếu thiếu rooms, sai JSON, trùng UUID, quá 5.000 phòng hoặc quá 8 MiB. description và address có thể là null, các trường phải hiện diện. Timeout hoặc API lỗi không được diễn giải thành danh sách rỗng.
- Chỉ tạo embedding khi chưa có phòng, hash đổi hoặc version đổi. Đọc metadata và upsert theo batch tối đa 16. Một lượt lỗi có thể đã ghi xong một số batch, nhưng chưa thực hiện xóa. Prune chạy một lần sau khi snapshot đầy đủ, hợp lệ và tất cả upsert thành công. Snapshot rỗng luôn bỏ qua prune, kể cả khi hệ thống hết phòng thật. Việc dọn toàn bộ cần một quy trình vận hành xác nhận riêng. Query ghi/xóa không động tới node mang label Document hoặc Chunk.

## Cấu hình và chạy thử PowerShell

| Biến | Mặc định hoặc yêu cầu |
| --- | --- |
| WORKLOAD_AUTH_ENABLED, WORKLOAD_AUTH_ISSUER, WORKLOAD_AUTH_ACTIVE_KID, WORKLOAD_AUTH_PRIVATE_KEY_PATH, WORKLOAD_AUTH_PUBLIC_KEY_PATH | Thiết lập workload Auth hiện hữu. Dùng khóa riêng cho môi trường QA |
| WORKLOAD_AUTH_PROPERTY_AI_ROOM_SEARCH_ENABLED, WORKLOAD_AUTH_AI_PROPERTY_ROOM_SYNC_ENABLED | false ở Auth |
| WORKLOAD_AUTH_PROPERTY_AI_ROOM_SEARCH_SECRET_HASH, WORKLOAD_AUTH_AI_PROPERTY_ROOM_SYNC_SECRET_HASH | BCrypt cost 12 của hai secret riêng, cấp qua secret store |
| WORKLOAD_AI_ISSUER, WORKLOAD_AI_JWKS_URL | Cấu hình AI khi dùng endpoint room. Ví dụ issuer http://127.0.0.1:8081, JWKS http://127.0.0.1:8081/oauth2/jwks |
| AI_ROOM_PROPERTY_BASE_URL, AI_ROOM_TOKEN_BASE_URL | http://127.0.0.1:8082 và http://127.0.0.1:8081 |
| AI_ROOM_SYNC_CLIENT_SECRET | Secret bản rõ chỉ cấp cho AI |
| AI_ROOM_SYNC_ENABLED, AI_ROOM_SYNC_INTERVAL_MS, AI_ROOM_SYNC_BUDGET_MS | false, 60000, 120000. Chu kỳ 1.000–3.600.000 ms, ngân sách 10.000–300.000 ms |
| AI_ROOM_SEARCH_THRESHOLD, AI_ROOM_SEARCH_CONCURRENCY | 0.0, 2 |
| AI_ROOM_MODEL_VERSION | intfloat/multilingual-e5-small@614241f622f53c4eeff9890bdc4f31cfecc418b3:room-v1 |
| NEO4J_URI, NEO4J_DATABASE, NEO4J_USERNAME, NEO4J_PASSWORD, EMBEDDING_WORKER_URL | Cấu hình hiện hữu của AI. Dùng Neo4j QA riêng để thử đồng bộ |

URL workload dùng HTTPS hoặc HTTP loopback. EMBEDDING_WORKER_URL cũng hỗ trợ HTTP trên mạng nội bộ tin cậy. Chỉ dùng URL gốc của dịch vụ cho ba biến base URL. Issuer phải khớp chính xác giá trị Auth dùng để cấp token. Giữ scheduler OFF khi trỏ vào Property hiện hành vì endpoint snapshot chính thức chưa có.

1. Kiểm tra tự động với JWT, Property và RAG giả lập. Không cần Gemini, model hoặc database demo.

~~~powershell
mvn.cmd -B -ntp -f auth-service/pom.xml '-Dtest=WorkloadOAuthEndpointTest,WorkloadClientRegistryTest' verify
mvn.cmd -B -ntp -f ai-service/pom.xml '-Dtest=Room*Test,ChatApiTest,Neo4jVectorStoreTest' verify
mvn.cmd -B -ntp -f api-gateway/pom.xml '-Dtest=GatewayWorkloadPolicyTest' test
Push-Location embedding-worker
try { .\.venv\Scripts\python.exe -m pytest -q tests/test_embedding.py } finally { Pop-Location }
~~~

2. Để kiểm tra HTTP trực tiếp, bật client Property ở Auth QA, cấp hash và cấu hình workload AI. Đưa secret thử nghiệm từ secret store vào QA_PROPERTY_AI_SECRET. Gọi trực tiếp AI.

~~~powershell
$authBase = 'http://127.0.0.1:8081'
$aiBase = 'http://127.0.0.1:8088'
$credential = 'property-ai-room-search:' + [Net.WebUtility]::UrlEncode($env:QA_PROPERTY_AI_SECRET)
$header = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($credential))
$grant = Invoke-RestMethod -Method Post -Uri "$authBase/oauth2/token" -Headers @{ Authorization = $header } -ContentType 'application/x-www-form-urlencoded' -Body @{
  grant_type = 'client_credentials'
  audience = 'ai-service'
  scope = 'ai.rooms.search'
}
$headers = @{ Authorization = 'Bearer ' + $grant.access_token }
$body = @{ query = 'Phòng có gác'; eligibleRoomIds = @(); topK = 5 } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri "$aiBase/internal/ai/rooms/search" -Headers $headers -ContentType 'application/json' -Body $body
Remove-Variable credential,header,grant,headers
~~~

Kết quả là matches rỗng. Cùng token gọi rerank nhận 501. Qua Gateway đường dẫn nội bộ bị chặn. Thử gọi AI với thiếu token để đối chiếu 401.

3. Để thử đồng bộ và search qua HTTP trên máy QA, lưu JSON mẫu ở trên vào tập tin room-snapshot.json bằng UTF-8. Chạy mock dưới đây trong PowerShell ở thư mục chứa tập tin. Mock chỉ lắng nghe loopback, kiểm tra sự hiện diện của Bearer ở endpoint snapshot và trả vector cố định để thử tích hợp.

~~~powershell
@'
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

class Handler(BaseHTTPRequestHandler):
    def reply(self, status, data):
        body = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path != "/internal/rooms/search-snapshot":
            return self.reply(404, {})
        if not self.headers.get("Authorization", "").startswith("Bearer "):
            return self.reply(401, {})
        try:
            self.reply(200, json.loads(Path("room-snapshot.json").read_text(encoding="utf-8-sig")))
        except (OSError, ValueError):
            self.reply(503, {})

    def do_POST(self):
        if self.path != "/embed-room":
            return self.reply(404, {})
        self.rfile.read(int(self.headers["Content-Length"]))
        self.reply(200, {"dimension": 384, "embedding": [1.0] + [0.0] * 383,
                         "modelVersion": "intfloat/multilingual-e5-small@614241f622f53c4eeff9890bdc4f31cfecc418b3:room-v1"})

HTTPServer(("127.0.0.1", 18082), Handler).serve_forever()
'@ | python -
~~~

Bật client AI ở Auth QA và cấp secret tương ứng cho AI. Đặt AI_ROOM_PROPERTY_BASE_URL và EMBEDDING_WORKER_URL thành http://127.0.0.1:18082. Giữ AI_ROOM_MODEL_VERSION mặc định. Trỏ Neo4j vào instance QA mới trước khi bật AI_ROOM_SYNC_ENABLED. Chờ log đồng bộ thành công, rồi gọi search như bước 2 với eligibleRoomIds chứa ID trong snapshot mẫu. Mock cho điểm 1.0. Với cùng snapshot, indexedAt phải giữ nguyên. Thay đổi mô tả thì indexedAt phải thay đổi. Thử tiếp response lỗi, ID trùng hoặc danh sách rỗng và kiểm tra vector đã lập còn nguyên. Tắt lịch QA và dừng mock sau kiểm thử. Khi muốn thử Worker thật bằng model đã cache, đặt HF_HUB_OFFLINE=1 và TRANSFORMERS_OFFLINE=1.

4. Kiểm tra Cypher bằng Neo4j Community 5.26 trên một instance tạm chỉ lắng nghe Bolt 127.0.0.1:17689 với database mới roomsearchqa. Test dùng xác thực tắt trong riêng instance QA loopback và từ chối chạy nếu database đã có node. Kịch bản kiểm tra Document, Chunk và index knowledge giả lập giữ nguyên, lease cũ bị từ chối, và chỉ vector phòng hết hiệu lực bị prune.

~~~powershell
$env:AI_ROOM_TEST_ISOLATED_NEO4J = '1'
mvn.cmd -B -ntp -f ai-service/pom.xml '-Dtest=RoomVectorStoreQaIT' test
Remove-Item Env:AI_ROOM_TEST_ISOLATED_NEO4J
~~~

Phase 3 còn triển khai snapshot và phân quyền workload nhận ở Property, tìm từ khóa, lọc cứng và RRF, sau đó nối gọi search và fallback. Rerank và FE thuộc hai phase sau.
