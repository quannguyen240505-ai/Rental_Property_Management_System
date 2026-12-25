# Property Occupancy History V14 — Runtime Acceptance Runbook
**Bản đề xuất review | 2026-12-25 | Owner: Thiện (Property), Sáng (Rental)**

**Trạng thái: PREPARATION ONLY — chưa chạy provisioning hoặc live E2E, chưa cấp VERIFIED, chưa duyệt production.** Đây là runbook độc lập để team review, không phải patch repository. Không chứa SQL seed hoặc thao tác trên DB chính. Chỉ dùng môi trường QA cô lập trên ổ F sau khi có approval.

## 1. Checkpoint và bằng chứng

| Thành phần | Checkpoint / bằng chứng | Trạng thái |
|---|---|---|
| Property BE #57 | reviewed HEAD `e5d2f74888286a6c7dfd3f1e059cf0af24309f6c`; merge `cfb44e74f5d490c67a925cc68ff492652f70b1ad` | Merged, source review |
| Rental BE #44 | `0541ed71c883501597394e83ad382e8c1b751f7f`; merge `c0eafe77253b3639910751ded76afebc2a01535f` | Merged, source compatibility do Sáng báo cáo |
| Backend CI #121 | 5/5 SUCCESS; Property 267 unit + 68 IT (17 history, 1 snapshot); Rental 463 unit + 137 IT (3 evidence, 4 checkout) | PASS trên checkpoint cũ; không cộng trùng test |
| Auth BE #58 | reviewed HEAD `44c3e17cc9c407ece920b555cd3f49437d40a735`; integrated dev `49035f1932ab2abe69e747f88f15623bfa754fd2`; [CI #127](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/actions/runs/51751272453) 5/5 SUCCESS sau rerun | Merged, source/CI acceptance; runtime scope token NOT RUN, client mặc định disabled |
| QA tooling BE #60 (draft) | `59b9ec7e4e2bb11b9411d117f9252a1c61a98858`; 64/64 synthetic Python tests (45 manifest + 19 freeze/drain) | Source review pending; offline consistency only; Windows/MySQL export và operational freeze/drain NOT RUN |
| FE #30 | merge `4c4e58b1d919f1c487b8ff559ea5fec4a5a1b23e`; CI #76 611/611, 77/77 | Merged, không thay đổi FE |
| First provisioning, reconciliation live, concurrent cross-service, live E2E | Chưa có evidence | NOT RUN |

Sources: [BE #57](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/pull/57); [CI #121](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/actions/runs/51630996468); [BE #44](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/pull/44); [V14 contract](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/blob/cfb44e74f5d490c67a925cc68ff492652f70b1ad/docs/api-contract/PROPERTY_OCCUPANCY_HISTORY.md). Khi chạy QA phải ghi exact **candidate mới**, không coi checkpoint cũ là candidate runtime hiện tại; checkout future-date fix đang được Sáng phụ trách; Auth source đã tích hợp, vẫn cần exact runtime deployment/claims evidence và approval riêng.

## 2. Contract bất biến

- GET /internal/properties/{propertyId}/occupancy-history?occurredAt={UTC_ISO_INSTANT}; canonical UUID và UTC Z. Không public/Gateway route. Client `rental-property-lookup`, audience `property-service`, exact scope `property.occupancy-history.read`. Gate mặc định OFF.
- Property trả propertyId, occurredAt echo, coverageFrom inclusive, candidateOccupancies (occupancyId, contractId, propertyId, roomId, tenantUserId, occupiedAt, releasedAt nullable). Property interval [occupiedAt, releasedAt); timestamp từ durable ACK. Không dùng RELEASE appliedAt làm nghiệp vụ handedOverAt.
- Rental xác minh contract/identity/activation ACK/checkout evidence, rồi áp dụng [occupiedAt, handedOverAt); xác định recipients cuối cùng. Retry cùng occurredAt; không current occupancy fallback, không partial recipients. RELEASE sau event có thể enrich releasedAt nhưng không thay đổi membership tại instant cũ. Không fallback checkoutDate cho legacy thiếu handedOverAt.
- Property error contract: 400 invalid UUID/occurredAt (gồm future instant), 401 thiếu/invalid token, 403 wrong client/scope/method, 404 property không tồn tại, 409 thiếu/inconsistent/revoked coverage, 503 storage unavailable. Verified empty có thể 200; unverified empty không phải 200. Rental transport mapping kiểm tra riêng theo code, không giả định truyền nguyên mọi status.
- V14: coverage table mặc định rỗng, primary key property_id, attestation_id unique, state VERIFIED/REVOKED, coverageFrom <= cutoverAt <= reconciledAt <= clock UTC. Không sửa V1–V13, Rental V1–V15 hoặc migration khác.

## 3. Finding: race first provisioning

`RoomLifecycleService.lock(Command)` khóa room bằng findForUpdateById trước, kiểm tra property identity, rồi khóa coverage row FOR UPDATE, transaction READ_COMMITTED. `PropertyOccupancyHistoryService.read` lấy coverage FOR SHARE là DB read đầu tiên trong REPEATABLE_READ. `PropertyOccupancySnapshotMySqlIT.coverageLockMakesReadWaitForInFlightLedgerWriteAndSeeCommittedSnapshot` tạo coverage row trước rồi kiểm tra concurrent writer/read. Nó chưa chứng minh race khi row không có.

Threat: writer T1 không thấy coverage row, đi qua bước khóa; operator T2 đọc manifest và provision VERIFIED; T1 commit sau khi evidence đã chốt. Không dùng kết quả SELECT rỗng, sleep, một nút disable UI, một node dừng, hoặc chỉ khóa row khi insert làm chứng minh freeze. Cơ chế khóa online tái sử dụng parent row ổn định chỉ là phương án tương lai cần review toàn bộ đường ghi; không implement ở PR này.

## 4. Operational runbook — QA maintenance window, fail closed

Mỗi bước phải có người thực hiện, UTC time, evidence path, result. Chỉ qua bước kế khi bước trước PASS. Nếu QA không có cách chứng minh điều kiện, STOP và ghi BLOCKED, không provision.

| Bước | Thực hiện | Bằng chứng bắt buộc / exit criterion |
|---|---|---|
| 0. Preflight | Chốt exact SHA Property/Rental/Auth, MySQL QA port, schema names, process IDs, broker/vhost, test identities và scope property. Xác định tất cả đường ghi (API nội bộ, ingress/public, lifecycle OCCUPY/RELEASE, activation/checkout, room create/move/delete/archive nếu tồn tại, consumer/retry/outbox/scheduler, imports/admin/manual sessions). Owner từng service xác nhận danh mục. | QA riêng ổ F; KHÔNG port 3306, KHÔNG DB production; không dùng dữ liệu người thật. Gate/scheduler OFF; no real email. Nếu thiếu inventory thì BLOCKED. |
| 1. Fence | Chặn tiếp nhận write mới ở mọi entry point của cả hai service; dừng hoặc cô lập tất cả writer instance/consumer/retry/admin writer, kể cả đường bypass gateway. Chỉ reader/export và operator được duyệt còn truy cập theo quyền tối thiểu. Duy trì fence suốt các bước 2–7; không bật scheduler để drain. | PID/instance/route inventory trước–sau; test request từ từng đường ghi bị từ chối hoặc không tới DB; không chỉ chứng minh UI disabled. Không cho phép một writer có thể khởi động lại tự động. |
| 2. Drain | Cho transaction đã được nhận kết thúc/rollback có kiểm soát trước khi chốt cutover; kiểm tra session/transaction ở DB riêng của mỗi service bằng operator được phép. Đối soát durable intents/ACK/queue in-flight; xử lý có chứng cứ hoặc fail closed khi pending không giải thích được. | Không transaction ghi đang chạy, không writer session có thể ghi, không retry mới. Lặp kiểm tra sau fence; lưu evidence. Không rely trên số giây chờ. cutoverAt là UTC sau drain đã chứng minh. |
| 3. Export | Property xuất manifest độc lập từ DB Property; Rental xuất độc lập từ DB Rental. Dùng read-only snapshot, cùng phạm vi property/time. Không truy vấn chéo DB hay sao chép credentials. Giữ fence. | Manifest metadata, SHA256, row counts, snapshot UTC, candidate SHA, range, owner. Hash chứng minh nguyên vẹn, không tự chứng minh completeness. |
| 4. Reconcile | Đối soát hai chiều từng identity (mục 5), gồm lịch sử room membership và open/ended/legacy. Chọn coverageFrom có bằng chứng đầy đủ, không đơn giản lấy oldest ACK hoặc ngày migrate. Mọi gap, orphan, duplicate, overlap, timestamp sai => BLOCKED. | Báo cáo join, missing/extra/mismatch counts = 0 trong phạm vi certified; exception report có disposition rõ, không tự loại legacy chưa chứng minh. Verified empty phải có positive evidence không occupancy. |
| 5. Approval | Thiện/ Sáng ký xác nhận manifest và completeness; Quân review approval cho fixture QA. Chốt attestation ID duy nhất, coverageFrom, cutoverAt, reconciledAt theo UTC, evidence hash và run ID ở hồ sơ ngoài DB. | Approval có thể truy vết. Recheck fence + drain + fingerprint ngay trước mutation. Không approval => STOP. |
| 6. Provision | Chỉ operator Property được duyệt thực hiện atomic provisioning trong DB Property QA bằng cơ chế đã review; không cung cấp seed SQL trong runbook. Không overwrite attestation đang có; case duplicate/revoke/reverify cần workflow riêng. Nếu rollback/timeout/outcome ambiguous, giữ fence và kiểm tra trạng thái trước retry. | Một row đúng property/attestation, state VERIFIED, timestamp hợp lệ, manifest vẫn không đổi. Verified read/negative checks chỉ trong QA với token hợp lệ được duyệt; chưa có token thì chưa nghiệm thu. |
| 7. Verify & resume | Xác minh coverage committed, final manifests không drift; kiểm tra snapshot concurrent trên row đã có. Chỉ resume đường lifecycle/membership đã chứng minh bảo toàn ledger; đường ghi không được cover phải tiếp tục chặn hoặc có quy trình revoke trước khi mở. | Fence release approval, post-resume invariant checks. Không tự động mở tất cả đường ghi sau khi tạo row. |
| 8. Abort/revoke | Nếu phát hiện gap, scope drift, writer lọt qua, hoặc ambiguity: fail closed, giữ/chặn writer, báo team; nếu row đã VERIFIED thì dùng quy trình revoke được duyệt trước khi mở lại writer. Không xóa ledger/handover/history hoặc sửa migration để làm sạch evidence. | Incident record, trạng thái coverage cuối, không gửi partial notification. Không tự revert hoặc retry mutation không rõ kết quả. |

Ghi chú: Nếu cần nghiệm thu source gate ON trong QA, phải có approval riêng của Quân, cô lập transport và fixture; staging control/scheduler vẫn OFF theo mặc định. Dùng explicit targeted invocation đã review thay vì bật scheduler hàng loạt. Sau test khôi phục QA gates về OFF. Runbook không phải lệnh chạy thực tế.

## 5. Manifest contract đề xuất (QA exporter/checker draft ở BE #60)

Metadata chung: schemaVersion, qaRunId, service, candidateSHA, propertyId, coverageFrom, cutoverAt, extractedAt UTC, evidence artifact SHA256, row count, source schema, owner. Dùng canonical UUID và Instant UTC Z (so sánh theo instant và microsecond precision thực tế, không so sánh chuỗi lexicographic). Sort ổn định, format chuẩn, tránh PII/secret.

Property manifest:
- Historical room membership theo property tại interval cần chứng minh, gồm phòng cũ/chuyển/xóa nếu có evidence. Current room list không đủ.
- Occupancy history: occupancyId, contractId, propertyId, roomId, tenantUserId, occupiedAt, releasedAt nullable.
- Durable operations: operation ID/type, occupancyId, contractId, propertyId, roomId, tenantUserId (RELEASE ACK nullable theo contract), room status, appliedAt.
- Ledger completeness evidence: tất cả relevant writers, open occupancies/cutover state, orphan operations, overlaps, legacy gaps. Không tự dựng ACK missing.

Rental manifest:
- Contract identity/property/room/tenant Auth UUID, trạng thái contract và relevant activation/release intent/ACK metadata. Occupancy ID từ request/evidence có thẩm quyền.
- Persisted OCCUPY ACK appliedAt, RELEASE ACK appliedAt nếu tồn tại; trạng thái pending/acknowledged có chứng cứ, phân biệt retry hợp lệ và gap.
- Checkout/handedOverAt UTC microsecond, legacy null giữ nguyên. Business handover và release khác nhau; không suy diễn từ finance.
- Completeness evidence của các contract có khả năng giao với certified interval, không chỉ contract hiện ACTIVE.

Đối soát hai chiều: Property occupancy -> Rental contract/activation evidence, Rental eligible historical contract/intent -> corresponding Property occupancy/ACK, bao gồm closed history trong certified interval và open trước coverageFrom nhưng giao interval. So sánh đủ key, ACK cardinality/time, identity consistency, membership và interval/non-overlap theo room. Một row lệch hoặc thiếu có thể làm toàn property/interval không certify; không trả danh sách partial. Phân biệt valid empty bằng evidence về universe lịch sử và không có gaps. Không chia sẻ raw tenant identifiers ngoài team QA có quyền; không đưa manifest thật lên public PR.

## 6. Test matrix — tất cả NOT RUN trừ baseline đã ghi mục 1

| ID | Scenario | Expected evidence |
|---|---|---|
| P01 | Missing coverage row, writer request lọt trước provision (controlled latch; không dùng sleep để chứng minh) | Reproduce/observe race hoặc chứng minh fence ngăn; không tạo VERIFIED khi writer chưa drain |
| P02 | Fence tất cả instances / retry / direct entry / room membership writer; thử request mới lúc đang reconcile | Mọi write bị chặn, manifest fingerprint không đổi, no bypass |
| P03 | In-flight transaction commit hoặc rollback trong drain | Không chốt cutover trước transaction kết thúc; evidence phản ánh final state |
| P04 | Hai operator provision đồng thời / duplicate attestation / retry ambiguous | Một attestation hợp lệ; operator thứ 2 bị reject/không ghi đè; không retry mù |
| P05 | Membership move/delete/archive, legacy thiếu ACK / orphan / wrong UUID / overlap / duplicate ACK | Không certify hoặc 409 theo contract, không partial |
| P06 | Revoked/missing coverage; future occurrence; storage unavailable | Property 409 / 400 / 503 tương ứng; Rental fail closed |
| P07 | CoverageFrom -1 microsecond, đúng coverageFrom, +1 microsecond; occupiedAt và releasedAt boundary | Trước coverageFrom 409; inclusive boundary; [occupiedAt,releasedAt) candidate semantics |
| P08 | Sau attestation, concurrent OCCUPY/RELEASE vs history read; kiểm tra row đã có, rollback | Snapshot coherent, reader không thấy partial, duplicate operation idempotent |
| R01 | Cùng ngày 2 tenant; event trước/đúng/sau handedOverAt; RELEASE chạy sau handover | Rental recipient đúng theo [occupiedAt,handedOverAt), không nhầm late RELEASE |
| R02 | Retry event cũ sau RELEASE / high precision UTC original occurredAt | Echo/time không đổi; historical recipient không đổi, không fallback current |
| R03 | Legacy checkout null, missing/contradictory evidence | Rental fail closed, no partial notification |
| R04 | Sáng checkout future-date fix (Vietnam local day) và contract/finance boundaries | Targeted QA của Sáng; không mở rộng scheduling; UTC handover thực tế |
| A01 | Actual scope token đúng client/audience/exact scope | GET allowed trong QA sau approval; evidence claims không lưu token secret |
| A02 | Wrong client/scope/audience, invalid token, wrong method | Unauthorized request rejected (kiểm tra status thực tế; Property contract 401/403) |
| E01 | Pricing publication event với verified history, recipient lookup, outbox/delivery | Correlation eventId/occurredAt/recipient set/user inbox đúng; không gửi người thật |
| E02 | Missing coverage/revoked/legacy/storage fail; retry policy | No partial recipients, không tạo delivery sai; failure + retry evidence |
| E03 | Delivery replay duplicate event, correlation và session inbox | Idempotent theo contract; một logical notification, không gửi trùng |
| E04 | Concurrent lifecycle và pricing event, retry sau handover/release | Source UTC timestamp và historical recipient đúng; không stale current occupancy |

Fixture tối thiểu: hai tenant Auth UUID giả, một phòng với 2 occupancy liền nhau hoặc gap được chứng minh, một phòng khác đồng thời, một checkout giữa OCCUPY và RELEASE, property verified empty, property unverified/legacy, revoked coverage. Time values synthetic trong quá khứ; use exact candidate microsecond resolution. Không seed VERIFIED trên dữ liệu chưa reconcile, kể cả fixture. Existing test suite tạo test fixture là evidence test, không phải approved data provisioning.

## 7. Evidence layout / acceptance gates

Lưu trên máy Thiện vào `F:\Rental_Workspace\Evidence\Property_V14_Runtime_Acceptance_<runId>\` sau khi team chốt run. Không tạo checkout mới.

- 00_checkpoint.txt: SHAs, baseline, DB port/schema, process/broker inventory (không password/token).
- 01_freeze_drain.txt: fence evidence, all writer inventory, transaction/intent drain, UTC times.
- 02_property_manifest.json + 03_rental_manifest.json (restricted access), SHA256.
- 04_reconciliation.json: counts, per-key mismatch summary redacted, coverageFrom/cutover/reconciled, sign-off references.
- 05_attestation_evidence.txt: ID, state before/after, approved operator, mutation outcome, fingerprint (không credentials).
- 06_targeted_test_matrix.json: per case result PASS/FAIL/BLOCKED/NOT RUN, expected/actual, raw references.
- 07_e2e_evidence.json: correlation IDs, redacted recipient evidence, transport/delivery, negative cases.
- 08_release_decision.md: gates OFF verification, final DB scope, rollback/revoke state, review decision.

**GO cho QA provisioning:** inventory reviewed + fence/drain proven + manifests complete + no mismatches + approvals. **GO cho QA live E2E:** additionally Auth candidate/CI and approved scoped token, Sáng candidate and checkout fix verified, QA gates/transport allowed for targeted run. **GO cho production:** KHÔNG thuộc runbook này; cần Quân/team approval riêng, proven long-term writer/membership invariants, operational revocation+monitoring, all matrix results and cross-service acceptance. Không tự merge, không chỉnh migration, không mở rộng Finance V5, không bật scheduler/feature gates chưa nghiệm thu.

## 8. Ownership / next review

- Thiện: Property writer inventory, first-provisioning fence proof, Property manifest/checker design, P01–P08.
- Sáng: Rental writer inventory and manifest, checkout fix, R01–R04, phối hợp E01–E04.
- Quân: Auth scope/CI, A01–A02, sign-off QA environment và procedure.
- Quốc: CONSUMED Hold / Finance Completion acceptance riêng, bảo toàn Finance.
- Cả team: go/no-go + rollback/revoke, evidence review. Mọi trạng thái live hiện tại NOT RUN. Không có SQL mutation hoặc code change thực hiện khi soạn runbook.


## 9. Property writer inventory — source review appendix (2026-12-25)

**Source baseline:** `cfb44e74f5d490c67a925cc68ff492652f70b1ad`. Reviewed 13 controller, 14 service, 6 repository, 16 notification Java files, entity lifecycle annotations, relevant DDL and workload/scheduler configuration. This is a source inventory, **not** proof of deployed writer inventory or fence success. At QA preflight re-diff against actual candidate SHA and verify all running instances/DB sessions/consumers. All fence observations below are TARGETED NOT RUN.

Source paths below are relative to `property-service/src/main/java/com/rental/property/`. Line references are for the pinned SHA only.

### 9.1 HTTP writer inventory — 19 mutation routes

| ID | Endpoint(s) | Entry → service (source lines) | Impact | Freeze |
|---|---|---|---|---|
| W01 | POST /internal/rooms/{roomId}/occupy | InternalRoomLifecycleController:15–17 → RoomLifecycleService:114–162 | DIRECT: occupancy history insert, durable operation ACK insert, room OCCUPIED, approved Hold consumed if applicable. Atomic transaction. | Mandatory |
| W02 | POST /internal/rooms/{roomId}/release | InternalRoomLifecycleController:19–21 → RoomLifecycleService:165–188 | DIRECT: released_at update, durable ACK insert, room AVAILABLE. Atomic transaction. | Mandatory |
| W03 | POST /api/rooms | RoomController:27 → RoomService:39–101 | MEMBERSHIP: new room/property mapping, AVAILABLE, initially unpublished; optional gallery. | Mandatory |
| W04 | PUT /api/rooms/{id} | RoomController:49 → RoomService:143–203 | RELATED: room mutex, metadata/price/photos; explicitly does not modify status/published/property (line 199). | Mandatory for QA freeze |
| W05 | PATCH /api/rooms/{id}/publication | RoomPublicationController:26 → RoomService:206–234 | RELATED: published flag, availability guard under room mutex; not room membership or occupancy interval. | Mandatory for QA freeze |
| W06 | POST /api/room-holds | RoomHoldController:43 → RoomHoldService:108–147 | RELATED: hold derived from COMPLETED viewing, sets room RESERVED_PENDING. | Mandatory |
| W07 | POST /api/room-holds/{id}/approve | RoomHoldController:56 → RoomHoldService:150–171 | RELATED: hold APPROVED, room RESERVED, expiry guard. | Mandatory |
| W08 | POST /api/room-holds/{id}/cancel | RoomHoldController:65 → RoomHoldService:174–204 | RELATED: closes pending/approved hold, room AVAILABLE; rejects finalized hold. | Mandatory |
| W09 | POST /api/room-holds/{id}/expire | RoomHoldController:73 → RoomHoldService:174–209 | RELATED: close as expired only when eligible; room AVAILABLE. | Mandatory |
| W10 | POST /api/properties | PropertyController:26 → PropertyService:27–34 | MEMBERSHIP UNIVERSE: new property identity, metadata/gallery. | Mandatory for QA freeze |
| W11 | PUT /api/properties/{id} | PropertyController:34 → PropertyService:36–70 | RELATED: property row lock, metadata/gallery; no room reassignment in this method. | Mandatory for QA freeze |
| W12 | POST /api/viewings | ViewingController:48 → ViewingService:72–94 | SIDE: viewing + outbox evidence, upstream of Hold. | Mandatory for QA freeze |
| W13 | POST /api/viewings/{id}/claim | ViewingController:94 → ViewingService:128–163 | SIDE: staff assignment/claim state + outbox. | Mandatory for QA freeze |
| W14 | PATCH /api/viewings/{id}/result | ViewingController:103 → ViewingService:165–202 | SIDE: COMPLETED/NO_SHOW + outbox; COMPLETED can enable Hold. | Mandatory for QA freeze |
| W15 | POST /api/viewings/{id}/manager-cancel | ViewingController:114 → ViewingService:208–232 | SIDE: cancellation + outbox, no room status changes. | Mandatory for QA freeze |
| W16 | POST /api/viewings/{id}/cancel | ViewingController:122 → ViewingService:234–248 | SIDE: customer cancellation + outbox. | Mandatory for QA freeze |
| W17 | PUT /api/properties/{propertyId}/staff/{staffId} | StaffPropertyAssignmentController:26 → StaffPropertyAssignmentService:30–40 | SIDE: staff assignment affects access/management. | Mandatory for QA freeze |
| W18 | DELETE /api/properties/{propertyId}/staff/{staffId} | StaffPropertyAssignmentController:34 → StaffPropertyAssignmentService:41–48 | SIDE: assignment removal, not property/room deletion. | Mandatory for QA freeze |
| W19 | PUT /api/properties/{propertyId}/pricing | PricingPolicyController:31 → PricingPolicyService:40–72; PricingChangeOutbox:20–23 | SIDE: publish version, enqueue pricing intent with occurredAt. No occupancy write; must freeze to avoid new notification event during reconciliation. | Mandatory for QA freeze |

Conservative maintenance window covers **all 19 mutation routes** and every direct caller, not only two ledger writers. This is intentionally broader than the completeness-critical set during the short QA window. It is not a proposal to expand permanent authorization or introduce a new feature. Verify API aliases, direct service ports and Gateway access; no bypass through an existing valid workload token. Read-only candidates (history, room IDs, internal pricing, contract/deposit eligibility, property/room/viewing lists) require separate auth and are allowed only for approved read/export tasks after verifying no state mutation; no assumption that every GET in the entire system is safe.

### 9.2 Non-HTTP writers and deployment exclusions

| ID | Source / path | Impact and required evidence |
|---|---|---|
| B01 | PricingOutboxScheduler:24,29; PricingOutboxSchedulingConfiguration:11–28 | Scheduled resolve/dispatch; PricingRecipientSnapshot.claim/complete/retry mutate pricing_change_outbox and pricing_notification_delivery, PricingDeliveryOutbox.claim/published/retry mutate delivery state. Verify property.notification.scheduler.enabled OFF and no active jobs or lease in-flight during fence. |
| B02 | PricingRecipientWorkerConfiguration:9–12; PropertyRecipientLookupConfiguration; PricingPublishingConfiguration | Worker/transport beans may exist separately from scheduler: property.notification.recipients.enabled, recipients.worker-enabled, publisher.enabled. Explicit targeted invocation/direct caller also fenced; not just timer disabled. |
| B03 | ViewingNotificationScheduler:10,24; ViewingNotificationOutbox | Viewing scheduler (property.notification.viewing.enabled) claim/bind/publish/retry changes outbox. Drain lease and block sends. |
| B04 | PropertyGalleryService:19–32; ViewingActorLockService:21–32; PricingChangeOutbox:20–23 | Transactional helper DML, invoked from parent writer routes; no separate public endpoint identified. Ensure parent transactions finish. |
| B05 | Flyway on startup; property application.yml (ddl-auto validate, Flyway enabled) | Deployment/migration/import/restore/seed can change state outside HTTP. No restarts, auto-restart or migration runs within fence; preserve migration checksums. |
| B06 | DB admin/operator sessions, scheduled SQL/ETL/import/backup restore, other service DB users, scripts, CI/QA fixtures | Outside Property Java inventory: must be enumerated from actual QA deployment, credentials/roles and process/connection evidence. Do not assume absent. Block unauthorized writes, retain only approved read-only exporter and narrowly scoped attestation operator. No cross-service database access. |
| B07 | Rental activation/checkout/release intents and retry/outbox workers; Finance completion prerequisite | External causal writers can call internal lifecycle; Sáng owns full Rental inventory and calls/queue/drain proof; Quốc handles Finance coordination. Property-only freeze cannot certify cross-service completeness. |

Workload security source (`auth/PropertyWorkloadSecurityConfig.java:49–50,85–104`): WORKLOAD_PROPERTY_INTERNAL_ENABLED and WORKLOAD_PROPERTY_LIFECYCLE_ENABLED default false; lifecycle workload client rental-property-lifecycle with property.rooms.write, history rental-property-lookup with exact property.occupancy-history.read. Gate is not itself a transaction drain or proof all DB/admin writers stopped; changing flags at runtime is not authorized by this document. Do not log secrets. QA must verify actual resolved configuration on each instance without printing secret values.

### 9.3 Historical membership findings — what source does and does not establish

- RoomService.createRoom sets property, status AVAILABLE, published false (lines 86–97). RoomService.updateRoom:199 explicitly preserves status, published and property; setRoomPublished modifies only the flag. No Property/Room delete, move or archive endpoint was found among the 13 controllers at this SHA. Staff DELETE revokes assignment, not property/room.
- Room entity has setProperty (Room.java:71); current source calls it during create. No entity lifecycle callback or cascade writer was identified in reviewed entity annotations. This is not proof that old releases, manual SQL, import, restore or another future version never changed membership. Current RoomRepository lookup is not historical membership proof.
- V1__create_property_room_tables.sql:49–52: rooms.property_id FK to properties with ON DELETE RESTRICT. V12 ledger property_id and room_id are canonical text, not FK to current properties/rooms; historical occupancy can logically outlive current room membership. V14 coverage FK to property with ON DELETE RESTRICT. A current snapshot cannot certify missing historical rooms/legacy occupancy. Do not infer missing rows from current membership, publication or status.
- V12 ledger unique active room, contract and hold constraints; lifecycle operation FK protects occupancy identity and restricts deletion, but does not attest historical completeness. No Java production path to insert VERIFIED coverage identified in reviewed source; test fixtures are not operational provisioning.
- Current lifecycle lock order is **room mutex FIRST, then coverage FOR UPDATE** (RoomLifecycleService:61–69). On first provisioning, absent row means an earlier writer may already hold room lock and pass coverage query; row-only locking is not a global property fence. Existing snapshot test precreates row. No new lock algorithm proposed here; do not add a competing parent/coverage lock order without deadlock and full writer-path review.
- CONSUMED evidence: OCCUPY calls consume on matching approved hold and transitions room OCCUPIED in same transaction (RoomLifecycleService:128–157); RoomHoldService.close only accepts pending/approved (182–185) and room contract eligibility is read-only using AVAILABLE/RESERVED and APPROVED hold guards. Frontend Finance CONSUMED handling remains Quốc coordination; no changes in this PR.

### 9.4 Fence/drain targeted evidence extension (maps to existing P01–P05, not additional executed tests)

| Step | Required QA evidence |
|---|---|
| Inventory before fence | Pin actual candidate hashes, all instance/process IDs, ingress routes/direct ports, DB QA schema/users + authorized writer sessions, consumers/retries and lease status. Per-owner mapping W01–W19/B01–B07; unknown owner or path = BLOCKED. |
| Exercise fence | Valid synthetic write attempts through every route group (including direct internal lifecycle with authorized QA token when available, alternate instance and permitted external callers) must be rejected/not reach a transaction. Invalid auth alone is not proof. Do not execute real mutations as a fence probe. Verify worker cannot claim; ensure restart/deploy paused; DB-side permissions/connection evidence for non-HTTP writers. |
| Drain | Drain already accepted writes and durable intents, not merely HTTP requests; track transaction IDs and disposition commit/rollback, leases and pending ACKs. Preserve evidence of last committed occupancy op, counts and checksum; recheck independently per service. STOP if any unresolved transaction or unexplained intent. |
| Provision window | Keep fence from drain through both manifest snapshots, approval, atomic commit and recheck. Controlled single operator only; probe rejected concurrent write/duplicate operator with synthetic fixture, never deliberately race real data. No SQL seed in this runbook. |
| Resume / revoke | Verify final fingerprints against certified manifest, reopen only proven writer groups; monitor temporal/ledger consistency, block unverified membership changes or revoke via approved procedure before they reopen. If ambiguity, maintain fence and fail closed. |

**Findings awaiting review:** W/B inventory runtime mapping by Thiện/Sáng/Quân, actual membership provenance for legacy, explicit QA fence mechanism + operator provisioning/revocation approval, actual Auth runtime scope evidence (source merged, CI green), and all concurrent/live evidence. Source inventory review COMPLETE for listed Property Java packages at pinned SHA; operational inventory and all targeted tests remain BLOCKED/PENDING or NOT RUN. No change to runtime configuration, code or migration.

## 10. Integrated Auth checkpoint and offline QA handoff — 2026-12-25

**Source/CI checkpoint only.** [BE #58](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/pull/58) merged to dev at `49035f1932ab2abe69e747f88f15623bfa754fd2`. [Backend CI #127](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/actions/runs/51751272453) completed SUCCESS, all five jobs green (Build and Unit, Property/Rental/Payment/Billing MySQL). Initial attempt hit Maven Central HTTP 429 in Property job; rerun completed successfully. Diff from BE #57 merge covers five Auth/contract files, no SQL migration or Property/Rental implementation changes. This is not a deployed runtime checkpoint.

- In integrated Auth application.yml, `rental-property-lookup` allows `property.rooms.read` and `property.occupancy-history.read` with audience `property-service`. `WORKLOAD_AUTH_RENTAL_PROPERTY_LOOKUP_ENABLED` defaults false. Registry/OAuth tests cover scope/client separation. Auth registry can allow both scopes, but the history caller MUST request just the exact history scope expected by Property's history authorization; do not infer that a combined-scope token is accepted for history. No token minted or client enabled for this handoff.
- A01/A02 remain NOT RUN. Once Quân separately approves isolated QA, record actual deployed SHAs, resolved nonsecret flags, redacted client/audience/scope claims and actual endpoint outcomes. No token contents, secret hashes, passwords or production credentials in evidence. Reject wrong client/audience, missing and combined scope at the history boundary as specified by Property contract; do not equate Auth issuance with endpoint authorization.
- [BE #60](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/pull/60) is the proposed tool implementation, not a replacement for this runbook: `scripts/qa/property_history/manifest.py`, `freeze_drain.py`, tests and README. The checkpoint above passed 64 synthetic Python tests on Linux; real export, independently assessed Rental inventory/projection, deployed writer capture and live QA remain pending. The draft may need syncing and re-review against current dev before acceptance.

### Checklist for handoff before a runtime go/no-go (read-only preparation)

| Gate | Owner | Current evidence / outstanding |
|---|---|---|
| Auth source integrated and CI | Quân | PASS #127 at integrated SHA; actual runtime claims still NOT RUN |
| Property writer source inventory / tooling | Thiện | W01–W19/B01–B07 inventoried at original SHA; 64 synthetic tests; review pending; re-diff against final candidate |
| Rental inventory and projection | Sáng | Independent writer IDs, actual activation/release ACK and checkout evidence, historical membership completeness; findings pending |
| Freeze/drain operational evidence | Thiện + Sáng | NOT RUN: actual deployment instance/credentials-scope inventory, continuous no-writer fence, transaction/session/queue/lease/intent observation, controlled restart exclusion |
| Reconciliation | Thiện + Sáng | NOT RUN: independent initial and repeat read-only manifests, same fixture/run/cutover, both cross-service comparisons and unchanged projection fingerprints |
| Atomic provisioning/revocation design and execution | Quân + service owners | Separate review and explicit approval required; no mutation authorized |
| Targeted E2E / runtime decision | Team | NOT RUN; approved isolated fixture, Auth/checkout/Finance prerequisites and controlled transport only |

The offline descriptor checker validates provided evidence references/digests, observed chronology, inventory coverage, reported zero drain counters and repeated reconciliation/fingerprints. It cannot establish artifact authenticity, transaction visibility, no transient writes, historical membership completeness or continuous fence. Even `CONSISTENT_OBSERVATIONS` leaves `runtimeFence=NOT_VERIFIED` and `attestation=NOT_AUTHORIZED`. Do not use an offline success result as mutation approval. No live probes, coverage seeding, DB changes, gate/scheduler changes or production deployment have been performed or authorized by this appendix.
