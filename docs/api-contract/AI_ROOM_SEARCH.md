# Tìm phòng theo ngữ nghĩa

## Phạm vi và kiến trúc

| Giai đoạn | Trạng thái |
| --- | --- |
| Phase 1 | Workload authentication cho Property → AI và AI → Property |
| Phase 2 | Room Vector Index, đồng bộ snapshot và truy xuất ngữ nghĩa nội bộ |
| Phase 3 | Property Snapshot API, Hybrid Search bằng Weighted RRF và tích hợp trang tìm phòng công khai |
| Phase 4 | Xếp hạng lại bằng Cross-Encoder |

Chatbot RAG tiếp tục dùng /api/ai/chat, /api/ai/documents, endpoint worker /embed, Document, Chunk và index rental_chunk_embedding. Tìm phòng dùng đường nội bộ riêng và /embed-room của cùng Embedding Worker. Worker chia sẻ một mô hình intfloat/multilingual-e5-small đã nạp và khóa inference với RAG. Tìm phòng không gọi Gemini.

Hai chiều tích hợp qua URL nội bộ. Gateway chặn /internal/** trước khi xác thực. Các đường dẫn công khai của RAG và danh mục phòng đi qua định tuyến hiện có. Từ Phase 3, Property lọc điều kiện nghiệp vụ, kết hợp tìm kiếm từ khóa và ngữ nghĩa, rồi trả kết quả cho trang danh mục phòng hiện có.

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
- Chỉ đọc vector của các ID đã truyền và đúng modelVersion. Nếu chưa có vector phù hợp, trả danh sách rỗng. Property chịu trách nhiệm lọc giá, diện tích, trạng thái sẵn sàng và công khai trước khi gọi, đồng thời kiểm tra lại tính đủ điều kiện trước khi trả kết quả công khai.
- Tính cosine chính xác trên tập ứng viên đã lọc. E5 trả vector chuẩn hóa L2, nên tích vô hướng là cosine. Điểm trả là (1 + clamp(cosine, -1, 1)) / 2, hữu hạn và trong miền [0,1]. Sắp xếp giảm dần theo điểm, rồi tăng dần theo UUID chuẩn hóa. Ngưỡng phòng mặc định 0.905 trên thang điểm API, tương ứng raw cosine 0.81. Ngưỡng có thể cấu hình độc lập với chatbot RAG.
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

Property thực hiện fallback sang Keyword Search khi thành phần ngữ nghĩa không khả dụng. AI trả mã lỗi nội bộ theo bảng trên.

## Snapshot Property, nội dung và Neo4j

AI gửi GET /internal/rooms/search-snapshot. Property chỉ chấp nhận workload **ai-property-room-sync**, audience **property-service** và đúng scope **property.rooms.search-snapshot.read**. Response là **toàn bộ** các phòng AVAILABLE và đã công khai theo cùng điều kiện với Public Room API. Property đọc snapshot trong một giao dịch chỉ đọc với repeatable read. Nếu vượt 5.000 phòng hoặc 8 MiB sau khi mã hóa UTF-8, trả 503 ROOM_SNAPSHOT_LIMIT_EXCEEDED. Property trả 503 ROOM_SNAPSHOT_INVALID_PUBLIC_DATA nếu thiếu trường bắt buộc sau khi lọc, và ROOM_SNAPSHOT_UNAVAILABLE khi không đọc được dữ liệu. Khi không có phòng, trả rooms rỗng. AI luôn bỏ qua prune đối với snapshot rỗng.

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

- Property chỉ đưa vào snapshot sáu trường công khai trên, không đưa contactPhone, dữ liệu chủ trọ, khách thuê hoặc tài chính có cấu trúc. Trước khi gửi, Property lọc URL, email, mẫu số điện thoại, mã định danh, giá, diện tích và các dòng có nhãn thông tin riêng tư nhận diện được. Tên, vị trí và mô tả được giới hạn độ dài theo contract. Nhân viên vận hành vẫn cần rà nội dung văn bản tự do trước khi công khai vì quy tắc mẫu không nhận diện được mọi PII. AI chỉ đọc đúng sáu trường. roomId chỉ làm định danh. AI chuẩn hóa Unicode NFKC và khoảng trắng, bỏ URL, email, chuỗi số liên hệ, UUID, giá hoặc diện tích có đơn vị nhận diện được, và dòng có nhãn dữ liệu nhạy cảm. Văn bản tự do không có nhãn vẫn cần được Property kiểm tra từ nguồn.
- contentHash là SHA-256 dạng hex của UTF-8 với dòng phiên bản room-text-v1, rồi tên phòng, khu trọ, vị trí, mã phòng và mô tả chuẩn hóa. Các dòng phân cách bằng LF. Hash không gồm ID phòng và không gồm thời điểm lập chỉ mục. Không lưu văn bản phòng hoặc địa chỉ trực tiếp trong Neo4j.
- Worker dùng tiền tố passage: cho phòng và query: cho câu tìm kiếm. Mỗi tiêu đề có ngân sách token riêng, giữ các trường quan trọng trước khi cắt mô tả bằng tokenizer. Tiền tố và token đặc biệt nằm trong giới hạn 512. Vector có 384 chiều. modelVersion mặc định là tên mô hình kèm Git revision và phiên bản xử lý room-v1. Worker trả version thực tế, AI kiểm tra khớp trước khi lập chỉ mục và tính điểm. Khi đổi mô hình hoặc hợp đồng token hóa, triển khai đồng thời hai phía và đồng bộ lại.
- Node RoomVector có roomId duy nhất, contentHash, embedding, modelVersion và indexedAt. Index rental_room_embedding có 384 chiều và cosine. AI khởi tạo schema khi đồng bộ snapshot hợp lệ và khác rỗng, kiểm tra lại cấu hình để tránh dùng nhầm chỉ mục. [Neo4j 5 Vector Indexes](https://neo4j.com/docs/cypher-manual/5/indexes/semantic-indexes/vector-indexes/)
- Scheduler mặc định OFF. Sau khi bật, chu kỳ mặc định 60 giây, tính sau khi lượt trước hoàn tất. Mỗi tiến trình dùng guard cục bộ. Một lease có hạn trên node điều phối riêng bảo vệ giữa các tiến trình cùng database. Upsert và xóa kiểm tra chủ lease trong giao dịch ghi. Snapshot bị từ chối nếu thiếu rooms, sai JSON, trùng UUID, quá 5.000 phòng hoặc quá 8 MiB. description và address có thể là null, các trường phải hiện diện. Timeout hoặc API lỗi không được diễn giải thành danh sách rỗng.
- Chỉ tạo embedding khi chưa có phòng, hash đổi hoặc version đổi. Đọc metadata và upsert theo batch tối đa 16. Một lượt lỗi có thể đã ghi xong một số batch, nhưng chưa thực hiện xóa. Prune chạy một lần sau khi snapshot đầy đủ, hợp lệ và tất cả upsert thành công. Snapshot rỗng luôn bỏ qua prune, kể cả khi hệ thống hết phòng thật. Việc dọn toàn bộ cần một quy trình vận hành xác nhận riêng. Query ghi/xóa không động tới node mang label Document hoặc Chunk.

## Public Room Search tại Property

GET /api/public/rooms/search dành cho khách chưa đăng nhập. Gateway giữ đường dẫn và query parameters. GET /api/public/rooms và GET /api/public/rooms/{id} tiếp tục phục vụ các caller hiện có. GET /api/public/rooms/properties trả mảng {id, name} của các khu có ít nhất một phòng AVAILABLE đã công khai, để bộ lọc FE độc lập với trang kết quả.

| Tham số tùy chọn | Quy tắc |
| --- | --- |
| q | Bỏ khoảng trắng hai đầu, tối đa 200 Unicode code points. Rỗng chuyển sang BROWSE |
| propertyId | UUID dạng chuẩn |
| maxRent | Số thập phân không âm, tối đa 19 chữ số phần nguyên và 12 số lẻ. Giá VND lưu dạng số nguyên nên so với phần nguyên của ngưỡng. Phần nguyên phải nằm trong phạm vi Long |
| minArea | Số thập phân không âm, tối đa 19 chữ số phần nguyên và 12 số lẻ. Phòng thiếu diện tích bị loại khi có bộ lọc |
| sort | RELEVANCE mặc định, PRICE_ASC hoặc PRICE_DESC |
| page, size | page bắt đầu từ 0, mặc định 0. size từ 1 đến 50, mặc định 12 |

~~~powershell
$q = [Uri]::EscapeDataString('phòng có gác và WC riêng')
Invoke-RestMethod "http://127.0.0.1:8080/api/public/rooms/search?q=$q&maxRent=3000000&sort=RELEVANCE&page=0&size=12"
~~~

Response có items sử dụng PublicRoomResponse hiện có, page, size, totalElements, totalPages, searchMode và reranked=false. Tham số không hợp lệ trả HTTP 400 INVALID_ROOM_SEARCH. Không đọc được Property catalog trả HTTP 503 ROOM_SEARCH_CATALOG_UNAVAILABLE. Phản hồi công khai không chứa điểm, vector hoặc thông tin xác thực.

- **BROWSE** chạy điều kiện AVAILABLE, Published, khu trọ, giá và diện tích trên Property, tính tổng chính xác và phân trang tại database. RELEVANCE trong BROWSE mặc định dùng mã phòng rồi ID.
- **HYBRID** có một lượt gọi AI thành công, kể cả khi AI trả matches rỗng. **KEYWORD** được dùng khi không có ứng viên đủ điều kiện, khi có hơn 1.000 ID, chưa cấp secret, quá ngân sách, hết chỗ xử lý, lỗi gọi Auth hoặc AI, hoặc response không hợp lệ. Truy vấn có nội dung không tự trả toàn bộ phòng.
- Với HYBRID và KEYWORD, totalElements là số phần tử trong tập kết quả sau fusion và xác nhận lại trên Property. Đây là tổng để phân trang, có thể nhỏ hơn số phòng liên quan về ngữ nghĩa do semantic Top K. Tính totalPages theo size đã yêu cầu. Giá lấy từ dữ liệu mới ở lần xác nhận lại. PRICE_ASC và PRICE_DESC sắp theo tiền thuê và UUID, bỏ ưu tiên exact code. Phân trang diễn ra sau xác nhận và sắp xếp. Khi người dùng đổi truy vấn hoặc bộ lọc, FE về trang 0.

### Truy vấn tiếng Việt trong Public Room Search

q có thể chứa điều kiện rõ ràng như dưới 2 triệu, không quá 2 triệu, tối đa 2tr, dưới 2 củ, dưới 2.500.000đ, từ 20m2, ít nhất 20m² hoặc trên 25m². VND lưu dạng số nguyên nên dưới 2 triệu tương đương tối đa 1.999.999đ. Diện tích lưu tới 0,01 m² nên trên 25m² bắt đầu ở 25,01 m². Các mô tả ước lượng như khoảng 2 triệu và sở thích như ưu tiên phòng rộng từ 30 m² không tạo bộ lọc bắt buộc. Tên khu và địa phương được đối chiếu theo tên và các phần địa chỉ trong Property khi có cụm địa danh rõ. Các từ chỉ gần hoặc khoảng cách không được suy ra thành địa chỉ chính xác.

Bộ lọc nhận diện được giao với bộ lọc UI. Khi mâu thuẫn trả danh sách rỗng. q chỉ gồm điều kiện giá, diện tích hoặc vị trí đã hiểu và từ đệm thì dùng BROWSE trực tiếp. q còn nội dung tự do đi qua retrieval như trước. Các mẫu hành chính rõ ngoài miền và chuỗi gõ phím vô nghĩa có thể trả rỗng trước khi gọi AI. Cách làm hộ chiếu không còn khớp từ hộ đã bỏ dấu với Hồ trong địa chỉ.

Property kiểm tra chín tiện nghi trong Title và Description. Máy lạnh/điều hòa, bếp/chỗ nấu ăn, WC riêng, ban công, cửa sổ, nội thất, gác lửng, chỗ để xe và hồ bơi. Yêu cầu có cần bằng chứng hiện diện. Yêu cầu không có cần phủ định rõ ràng. Thiếu thông tin hoặc hai mô tả mâu thuẫn được xử lý là UNKNOWN. Không cần và ưu tiên không trở thành điều kiện bắt buộc. Gần hồ bơi không đủ bằng chứng có hồ bơi. Với truy vấn chỉ gồm điều kiện đã hiểu và tiện nghi bắt buộc, nếu chữ gốc không khớp, Keyword fallback có thể dùng từ đồng nghĩa của tiện nghi đã xác minh và giữ nhóm này sau keyword match gốc.

Điều kiện địa lý, giá và diện tích được áp dụng trước retrieval. Tiện nghi bắt buộc cũng giới hạn ID gửi AI và được kiểm tra lại trên dữ liệu Property mới nhất trước khi đếm và phân trang. Exact code vẫn ưu tiên trong tập đủ điều kiện. Hệ thống chỉ hiểu các mẫu đã nêu. Với câu có lựa chọn hoặc cấu trúc mơ hồ, hệ thống tiếp tục dùng retrieval hiện có. Không suy ra khoảng cách, tiện nghi ngoài danh sách hoặc mọi trường hợp ngoài miền.

### Keyword Retrieval và Weighted RRF

Keyword chuẩn hóa NFKD, chữ thường, bỏ dấu, đổi đ thành d và gom ký tự phân cách về khoảng trắng. Exact code so toàn bộ mã sau chuẩn hóa. Phrase khớp theo ranh giới từ. Token được tính tối đa một lần trong mỗi trường. Khi có từ cụ thể, bỏ các từ tìm kiếm thông dụng như phòng, tìm, có hoặc cho khỏi phần tính token. Nếu truy vấn chỉ chứa các từ đó, dùng chúng như token bình thường.

| Trường | Điểm phrase | Điểm mỗi token |
| --- | ---: | ---: |
| Mã phòng | 32 | 8 |
| Tiêu đề phòng | 24 | 6 |
| Khu trọ | 16 | 4 |
| Địa chỉ | 12 | 3 |
| Mô tả | 8 | 2 |

Chỉ giữ phòng có điểm dương. Keyword sắp theo exact code, điểm giảm dần rồi UUID tăng dần. Property gửi danh sách đầy đủ các ID qua bộ lọc sang AI nếu tập này từ 1 đến 1.000 phòng. AI mặc định trả top 30. Property xác minh ID nằm trong tập yêu cầu, duy nhất, điểm hữu hạn trong [0,1] và JSON đúng contract. Một sai lệch làm bỏ cả nhánh semantic cho request đó.

Công thức mặc định là RRF(d) = 0.7 / (60 + semanticRank(d)) + 0.3 / (60 + keywordRank(d)). Rank bắt đầu từ 1. Phòng vắng mặt ở một nhánh đóng góp 0 cho nhánh đó. Hai trọng số dương có tổng bằng 1, k từ 1 đến 10000. RELEVANCE chọn exact code trước, sau đó điểm fusion giảm dần rồi UUID tăng dần. Các ứng viên được deduplicate theo ID và đối chiếu lại với Property sau khi AI trả về để loại phòng vừa đổi trạng thái hoặc bộ lọc.

### Cấu hình Property và giới hạn

| Biến | Mặc định hoặc yêu cầu |
| --- | --- |
| WORKLOAD_PROPERTY_INTERNAL_ENABLED | false. Bật trong môi trường đã sẵn sàng nhận snapshot |
| WORKLOAD_PROPERTY_ISSUER, WORKLOAD_PROPERTY_JWKS_URL | Issuer Auth và URL JWKS dùng cho workload vào Property |
| PROPERTY_AI_ROOM_SEARCH_CLIENT_SECRET | Secret của property-ai-room-search cấp từ secret store. Bỏ trống chạy keyword |
| PROPERTY_ROOM_SEARCH_AUTH_BASE_URL, PROPERTY_ROOM_SEARCH_AI_BASE_URL | http://127.0.0.1:8081 và http://127.0.0.1:8088 |
| PROPERTY_ROOM_SEARCH_TOP_K | 30. Từ 1 đến 50 |
| PROPERTY_ROOM_SEARCH_BUDGET_MS | 3000. Từ 100 đến 5000 ms, gồm lấy token và chờ AI |
| PROPERTY_ROOM_SEARCH_SEMANTIC_WEIGHT, PROPERTY_ROOM_SEARCH_KEYWORD_WEIGHT, PROPERTY_ROOM_SEARCH_RRF_K | 0.7, 0.3, 60 |

Property tái sử dụng token tới 30 giây trước hạn. Phản hồi 401 hoặc 403 loại token hiện tại khỏi cache. Mỗi lần tìm kiếm có tối đa một cuộc gọi AI và không retry trong cùng request. Nhánh semantic có tối đa bốn tác vụ đồng thời và không xếp hàng. Budget của Property kết thúc trước deadline nội bộ 15 giây của AI. Khi triển khai Gateway với timeout riêng cho tuyến Property, chừa thời gian cho budget semantic cộng với đọc catalog và dựng trang. Keyword hiện dùng quét projection theo batch, việc tăng quy mô cần đo trên dữ liệu thực. Tìm kiếm từ khóa không hiểu phủ định hoặc quan hệ ngữ nghĩa. Snapshot theo chu kỳ nên dữ liệu mô tả có thể có độ trễ, còn khả dụng, giá và diện tích được kiểm tra trực tiếp trên Property.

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
| AI_ROOM_SEARCH_THRESHOLD, AI_ROOM_SEARCH_CONCURRENCY | 0.905, 2 |
| AI_ROOM_MODEL_VERSION | intfloat/multilingual-e5-small@614241f622f53c4eeff9890bdc4f31cfecc418b3:room-v1 |
| NEO4J_URI, NEO4J_DATABASE, NEO4J_USERNAME, NEO4J_PASSWORD, EMBEDDING_WORKER_URL | Cấu hình hiện hữu của AI. Dùng Neo4j QA riêng để thử đồng bộ |

URL workload dùng HTTPS hoặc HTTP loopback. EMBEDDING_WORKER_URL cũng hỗ trợ HTTP trên mạng nội bộ tin cậy. Chỉ dùng URL gốc của dịch vụ cho ba biến base URL. Issuer phải khớp chính xác giá trị Auth dùng để cấp token. Scheduler mặc định OFF. Chỉ bật trên môi trường đã kiểm tra luồng snapshot, dữ liệu nguồn và cấu hình riêng.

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

Cross-Encoder thuộc Phase 4. Endpoint rerank hiện trả 501 sau xác thực.


## Khởi động toàn luồng QA

1. Chọn MySQL và Neo4j QA riêng rồi nạp phòng giả lập vào Property. Dùng cùng issuer cho Auth, Property và AI. Bật hai workload client và cấp hai hash BCrypt cost 12 riêng cho Auth. Cấp secret bản rõ của mỗi client cho đúng service gọi.
2. Chạy registry, Auth, Property và Embedding Worker. Cho Worker dùng model E5 đã cache với HF_HUB_OFFLINE=1 và TRANSFORMERS_OFFLINE=1. Trỏ AI và Property tới Auth nội bộ và Worker hoặc AI tương ứng. Giữ mặc định Gemini theo môi trường QA, không cần key cho Room Search.
3. Bật WORKLOAD_PROPERTY_INTERNAL_ENABLED và xác minh snapshot bằng token ai-property-room-sync. Xác minh request ẩn danh và request qua Gateway bị chặn. Chỉ bật AI_ROOM_SYNC_ENABLED sau khi kiểm tra snapshot trên môi trường cô lập. Chờ log đồng bộ.
4. Chạy Gateway và FE hiện có. Thử tìm bằng mã, tiếng Việt có dấu và không dấu, áp dụng bộ lọc, sắp xếp và chuyển trang. Tắt AI để so sánh chế độ KEYWORD. Thử đổi trạng thái một phòng QA và xác nhận kết quả tìm kiếm loại phòng ở lần đọc sau.
5. Chạy benchmark nhỏ bằng E5 offline và hai cấu hình Weighted RRF. Mẫu độc lập gồm 8 phòng giả lập và 13 truy vấn. Đo trên máy cục bộ, không dùng kết quả này để suy ra chất lượng production. Test Java có thể bỏ qua khi không có file semantic fixture.

~~~powershell
$env:HF_HOME = 'D:\AI\Models'
$env:ROOM_SEARCH_QA_SEMANTIC_FILE = Join-Path $env:TEMP 'room-search-e5-qa.json'
.\embedding-worker\.venv\Scripts\python.exe scripts/qa/room_search_semantic_fixture.py $env:ROOM_SEARCH_QA_SEMANTIC_FILE
mvn.cmd -B -ntp -f property-service/pom.xml '-Dtest=RoomSearchBenchmarkTest' test
Remove-Item Env:ROOM_SEARCH_QA_SEMANTIC_FILE
~~~
