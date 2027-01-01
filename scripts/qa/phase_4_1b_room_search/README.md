# Phase 4.1B — BM25, BM25F và Relevance Gate

Benchmark offline giữ nguyên catalog 36 phòng, 100 truy vấn, Ground Truth, split 60/40, Java parity test và baseline 4.1A. Confirmation gồm 26 query mới trên cùng catalog. Collision gồm 4 phòng giả lập riêng với 6 probe, gồm “cách làm hộ chiếu” có dấu, không dấu và truy vấn vị trí hợp lệ ở Hồ Chí Minh. Collision nằm ngoài lựa chọn cấu hình. Không chạy service, DB, Gemini hoặc Cross-Encoder.

| Phương pháp | Pipeline |
| --- | --- |
| A/B/C | Keyword / E5 / Weighted RRF Phase 3 |
| F | BM25 trên 5 trường ghép, có phrase bonus và exact code priority |
| G | E5 + BM25, Weighted RRF |
| H | E5 + BM25F, Weighted RRF |
| I | C + Keyword Coverage Gate |
| J | C + Strict Dense Gate sau fusion |
| OR và Combined_current | C + Strong Keyword OR Dense hoặc Combined Evidence |
| K_bm25 và K_bm25f | G hoặc H + Combined Evidence Gate |

BM25 dùng log1p((N − df + 0.5) / (df + 0.5)), k1=1.5, b=0.75. BM25F chuẩn hóa độ dài riêng từng trường, tổng hợp TF nhân trọng số rồi saturate tổng TF. Trọng số Code, Title, Property Name, Address, Description lần lượt 4.0, 2.5, 1.5, 1.0, 1.0. IDF tính trên catalog công khai AVAILABLE của mỗi corpus, giữ nguyên khi thay Oracle filters. Blend 0.65 NFC + 0.35 accent-folded. Bonus bị chặn trần cho bigram meaningful liền nhau sau khi bỏ stopwords trong cùng field. Tie-break bằng UUID. Có ablation NFC-only và folded-only. Bỏ token số rời, đơn vị và stopwords lexical; hard filter giá/diện tích vẫn lấy từ cấu trúc.

Coverage là tỷ lệ meaningful token phân biệt khớp. Gate yêu cầu từ hai token, query có dấu cần ít nhất một khớp NFC, khớp chỉ ở Address/Property cần ngữ cảnh tìm phòng cùng dấu hiệu vị trí. Strong Keyword dùng coverage đã cấu hình, moderate dùng max(0.25, coverage − 0.25). Combined giữ ứng viên nếu dense đạt cùng moderate, hoặc strong và dense nằm trong khoảng nới 0.015. Nếu phòng thiếu dense, Strict Dense loại, OR dùng strong và Combined yêu cầu coverage ít nhất 0.75. Khi toàn bộ AI unavailable, các gate chuyển sang strong lexical. Điểm dưới ngưỡng là một quan sát riêng. Exact Code Exception chạy cả bật và tắt, với hard eligibility kiểm tra trước bypass. Gate chỉ lọc membership. Giữ nguyên thứ tự fusion và không diễn giải RRF như probability.

## Freeze và đánh giá

- SHA-256 của protocol, fixture gốc và fixture mở rộng được ghi trước E5 inference. Dense cache xác minh revision, exact room/query text, eligibility và toàn bộ raw cosine. Artifacts 4.1A chứa riêng điểm đã qua 0.905. 4.1B tính mới E5-only và kiểm tra các rank cũ tại 0.905. Keyword và RRF C được đối chiếu ở 200 tổ hợp query/view. Tất cả phương pháp fusion mặc định giữ semantic cut 0.905 và RRF 0.7/0.3, k=60.
- B/C/G/H sweep đủ 10 ngưỡng semantic trên toàn bộ dense candidates trước cutoff. Các gate sweep riêng trên calibration RAW; ngưỡng gate không thay đổi semantic retrieval cutoff. 348 cấu hình gồm coverage 0.25, 0.50, 0.75, 1.00 và exact exception bật/tắt. Gate đạt nếu rejection tăng ít nhất 15 điểm phần trăm ở cả no-match lẫn out-of-domain, Top-1 giảm tối đa 3.5 điểm phần trăm, nDCG@5 giảm tối đa 0.03, False Empty tối đa 5%, giữ các exact hits đã đúng và hard violations bằng 0. Nhóm không có cấu hình đạt vẫn có điểm chẩn đoán để so sánh.
- Chọn G/H theo nDCG@5, Top-1 và rejection cân bằng trên calibration. Ghi configuration_lock.json trước inference Confirmation và Collision. Phase 4.1A held-out đã được quan sát; 4.1B chỉ dùng lại để so sánh. Confirmation mới về query, cùng catalog và Ground Truth khóa trước inference.
- RAW giữ Published/AVAILABLE và điều kiện API thực sự nhận. Oracle đưa propertyId, maxRent và minArea từ nhãn. Không oracle hóa tiện nghi hoặc phủ định. Ranking chỉ tính positive queries; rejection đo theo category. False Empty chia số positive. Mandatory Constraint Violation đo theo item top 5. Hard Filter Violations đếm ID ngoài eligibility. Mô phỏng partial_index và ai_unavailable được ghi tách riêng.

## Chạy bằng PowerShell

Từ gốc backend. Dùng cache sẵn và venv embedding-worker. Chọn output ngoài Git, riêng thư mục 4.1A. Lượt chạy tiếp theo chỉ tái dùng cache khi nội dung trùng lock.

~~~powershell
$env:HF_HOME = 'D:\AI\Models'
$env:HF_HUB_CACHE = 'D:\AI\Models\hub'
$env:HF_HUB_OFFLINE = '1'
$env:TRANSFORMERS_OFFLINE = '1'
$env:PYTHONUTF8 = '1'
$env:PYTHONDONTWRITEBYTECODE = '1'
$review = Join-Path $env:USERPROFILE 'Documents\Rental_AI_Review'
$prior = Join-Path $review 'Phase_4_1_Benchmark\raw_rankings.json'
$out = Join-Path $review 'Phase_4_1B_Benchmark'
$qa = '.\scripts\qa\phase_4_1b_room_search'
$py = (Resolve-Path '.\embedding-worker\.venv\Scripts\python.exe').Path

& $py "$qa\collect_dense.py" --cohort main --prior $prior --output $out --threads 4
if ($LASTEXITCODE -ne 0) { throw 'Main dense collection failed' }
& $py "$qa\calibrate_benchmark.py" --output $out
if ($LASTEXITCODE -ne 0) { throw 'Calibration failed' }
& $py "$qa\collect_dense.py" --cohort confirmation --output $out --threads 4
if ($LASTEXITCODE -ne 0) { throw 'Confirmation dense collection failed' }
& $py "$qa\evaluate_benchmark.py" --prior $prior --output $out
if ($LASTEXITCODE -ne 0) { throw 'Evaluation failed' }

Push-Location $qa
try {
    & $py -m unittest discover -s tests -v
    if ($LASTEXITCODE -ne 0) { throw 'Python tests failed' }
} finally { Pop-Location }
$env:ROOM_SEARCH_PHASE41_RAW = $prior
mvn.cmd -B -ntp -f property-service/pom.xml '-Dtest=RoomSearchOfflineParityTest' test
if ($LASTEXITCODE -ne 0) { throw 'Java parity failed' }
Remove-Item Env:ROOM_SEARCH_PHASE41_RAW
~~~

Latency P50/P95 tính riêng RAW và Oracle trên 40 query comparative. Ghép thời gian warmed lexical/rank/gate với E5 và exact cosine đo trên cùng query. A/F không có inference. Số đo không bao gồm index build, HTTP, JVM hoặc database.

Outputs gồm protocol_lock.json, configuration_lock.json, dense_main.json, dense_confirmation.json, gate_calibration_sweep.json, results.json, threshold_comparison.json, failed_queries.json, passport_collision.json và latency.json. Báo cáo Markdown và các log được lưu cùng thư mục output.
