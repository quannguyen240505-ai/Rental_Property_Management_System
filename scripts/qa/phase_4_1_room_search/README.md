# Phase 4.1 — Offline Hybrid Room Search

Benchmark dành cho backend baseline 56d933f. Chỉ dùng dữ liệu phòng giả lập và model đã cache. Không khởi động service, DB hoặc endpoint. Python runner nằm trong thư mục này. Test Java nằm cùng package service để gọi trực tiếp hai lớp ranking package-private của Property.

## Dataset và Ground Truth

- fixtures/rooms.json có 36 phòng thuộc 6 khu giả lập. Có các phòng mô tả gần giống nhau và các phòng chưa công khai, RESERVED hoặc OCCUPIED. Mỗi tiện nghi thuộc đúng một trạng thái present, absent hoặc unknown. Unknown không thỏa phủ định.
- fixtures/queries.json có 100 truy vấn tiếng Việt, gồm cả không dấu, lỗi chính tả nhẹ, dạng giá khác nhau và điều kiện dài. Điều kiện bắt buộc và sở thích được gắn thủ công. Phòng công khai AVAILABLE đáp ứng đủ điều kiện là relevant. Grade 3 đáp ứng đủ sở thích hoặc truy vấn không có sở thích, grade 2 đáp ứng một phần, grade 1 đáp ứng điều kiện bắt buộc nhưng chưa đạt sở thích, grade 0 được lược khỏi map grades. Out-of-domain có tập nhãn rỗng.
- fixtures/split.json cố định 60 calibration và 40 held-out, phân tầng theo 8 category và giữ các paraphrase được đánh dấu cùng nhóm. Seed 41041 áp dụng cho phần chạy ngẫu nhiên. Không xáo lại split. Runner ghi SHA-256 của ba fixture trước khi inference. Script calibration từ chối đọc output nếu hash thay đổi.

## Phương pháp

| Mã | Pipeline |
| --- | --- |
| A | Keyword-only. Dùng trọng số field, stopwords, ưu tiên exact code và UUID tie-break của Phase 3 |
| B | E5 riêng, exact cosine trên tập eligible, score API (1 + cosine) / 2, threshold 0.905, top 30, bỏ nhánh nếu vượt 1.000 ứng viên |
| C | Phase 3 Weighted RRF 0.7/0.3, k=60, exact code ưu tiên trước điểm fusion và UUID |
| D | Rerank tối đa 10 ứng viên đầu của C bằng raw logit. Exact code giữ ưu tiên, tie giữ thứ tự RRF, phần đuôi giữ nguyên |
| E | Thử nghiệm giữ các ứng viên top 10 đã chấm và qua threshold hoặc exact code. Phần chưa chấm không đi qua filter. Chỉ dùng offline |

Giá, diện tích và vị trí cấu trúc ở chế độ **raw** không được suy ra từ câu chữ. **oracle** đưa vào đúng những bộ lọc đã gắn nhãn và API hỗ trợ, gồm maxRent, minArea và propertyId. Tiện nghi, phủ định và mã phòng vẫn do retrieval xử lý. Cả hai view luôn lọc Published và AVAILABLE. Dataset tĩnh nên bước post-validation dùng cùng bản catalog; không mô phỏng race DB. Các phòng giả lập chỉ dùng văn bản công khai không chứa mẫu PII, hợp đồng hay URL. E5 dùng lại Embedder production và template passage. Cross-Encoder chỉ thấy các trường công khai gồm mã, tiêu đề, mô tả, khu, địa chỉ, giá và diện tích. Ground Truth, rubric và trạng thái tiện nghi có cấu trúc nằm ngoài input model.

Python mô phỏng Keyword, RRF, hard filters trên fixture và exact cosine của AI. RoomSearchOfflineParityTest đối chiếu các case viết tay và cả 200 tổ hợp query/view với KeywordRanking và RoomRankFusion production. Phần hard filter đối chiếu điều kiện trên catalog giả lập trong Java. Test không khởi động JPA hay xác minh SQL. Python unit test kiểm tra riêng semantic limit, threshold, tie-break và Cross-Encoder candidate pool.

## Metrics và calibration

Các chỉ số ranking lấy trung bình theo positive query. Hit@k kiểm tra có ít nhất một nhãn dương. Recall@k chia cho số nhãn dương của query. Precision@k chia cho k kể cả khi danh sách ngắn. MRR dùng hạng nhãn dương đầu tiên trên toàn ranking. nDCG@5 dùng gain 2^grade - 1 và IDCG từ Ground Truth. Candidate Recall@10 dùng top 10 của A/B/C và cùng prefix C trước rerank ở D/E.

False Positive Rate chia cho tất cả query kỳ vọng rỗng. No-match và Out-of-domain Rejection Rate tính riêng theo category tương ứng. False Empty Rate chia cho tất cả positive query. Mandatory Constraint Violation Rate đếm các item top 5 vi phạm ít nhất một điều kiện bắt buộc trên các truy vấn in-domain có điều kiện. Hard Filter Violation Count đếm item ngoài tập được lọc trên toàn ranking. Denominator rỗng trả null.

Sweep trên logits Identity của top 10 D của RAW calibration. Pair confusion tính trên ứng viên đã chấm. Exact code trong tập hợp lệ được giữ qua filter. Candidate threshold phải có false-empty calibration không quá 10% và cải thiện rejection trên negative, sau đó ưu tiên pair F1, recall, rejection và ngưỡng thấp hơn khi đồng điểm. Nếu không có điểm đạt điều kiện, ngưỡng max F1 chỉ dùng chẩn đoán. Threshold được ghi ra trước khi đánh giá held-out và giữ đồng nhất ở raw lẫn oracle.

## Chạy lại bằng PowerShell

Chạy từ gốc backend. Dùng Python của môi trường embedding-worker và cache sẵn. Code ghim snapshot revision và ép local_files_only, trust_remote_code=False, HF_HUB_OFFLINE=1, TRANSFORMERS_OFFLINE=1 trước import model. Nếu thiếu snapshot hoặc file trọng số, lệnh báo lỗi.

~~~powershell
$env:HF_HOME = 'D:\AI\Models'
$env:HF_HUB_CACHE = 'D:\AI\Models\hub'
$env:HF_HUB_OFFLINE = '1'
$env:TRANSFORMERS_OFFLINE = '1'
$env:PYTHONDONTWRITEBYTECODE = '1'
$env:PYTHONUTF8 = '1'
$out = Join-Path $env:USERPROFILE 'Documents\Rental_AI_Review\Phase_4_1_Benchmark'
$py = (Resolve-Path .\embedding-worker\.venv\Scripts\python.exe).Path
$qa = '.\scripts\qa\phase_4_1_room_search'

& $py "$qa\run_benchmark.py" --output $out --threads 10
if ($LASTEXITCODE -ne 0) { throw 'Inference failed' }
& $py "$qa\calibrate.py" --output $out
if ($LASTEXITCODE -ne 0) { throw 'Calibration or evaluation failed' }

foreach ($threads in 2, 4, 10) {
    & $py "$qa\latency.py" --output $out --threads $threads --samples 30
    if ($LASTEXITCODE -ne 0) { throw "Latency failed for $threads threads" }
}

Push-Location $qa
try {
    & $py -m unittest discover -s tests -v
    if ($LASTEXITCODE -ne 0) { throw 'Python benchmark tests failed' }
} finally { Pop-Location }

$env:ROOM_SEARCH_PHASE41_RAW = Join-Path $out 'raw_rankings.json'
mvn.cmd -B -ntp -f property-service/pom.xml '-Dtest=RoomSearchOfflineParityTest' test
if ($LASTEXITCODE -ne 0) { throw 'Java parity failed' }
Remove-Item Env:ROOM_SEARCH_PHASE41_RAW
~~~

Chạy ba cấu hình CPU tuần tự. Mỗi cấu hình gồm ba batch 1, 5, 10, warm-up ba lượt, rồi 30 mẫu trở lên. CE exact batch đo đúng số cặp thực tế. Total Offline Pipeline chạy query E5, keyword, exact cosine, RRF và CE rerank trong process, sử dụng vector phòng đã index sẵn. Model loading ghi một lần ở mỗi process mới, tách khỏi latency steady state. Peak Working Set là đỉnh toàn process theo Windows nếu lấy được. Log process chỉ ghi tên, PID và CPU time để thấy khả năng nhiễu nền.

## Outputs

- raw_rankings.json chứa version, environment, split, SHA-256 và danh sách xếp hạng từng query/view, gồm cosine score, Weighted RRF và raw CE logits.
- calibration.json chứa toàn bộ sweep, rule và threshold đã chọn.
- comparison.json chứa đủ metric theo split, raw/oracle, phương pháp và category. failed_queries.json có các query lỗi, phòng kỳ vọng, kết quả và constraint bị vi phạm.
- latency_2_threads.json, latency_4_threads.json và latency_10_threads.json chứa dữ liệu mẫu, summary từng stage, cold load, peak process memory và danh sách tiến trình nền. Báo cáo bàn giao Markdown và logs kiểm thử lưu cùng thư mục output ngoài repo.
