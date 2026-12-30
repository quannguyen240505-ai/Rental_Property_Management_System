-- Chạy trên bản khôi phục riêng. Chọn schema Rental bằng tùy chọn --database của mysql.
SELECT DATABASE() AS rental_schema, @@port AS mysql_port;
SELECT VERSION AS migration_version, success
FROM flyway_schema_history
WHERE version IN ('15', '16')
ORDER BY installed_rank;

-- Trước V16, kết quả này quyết định có được chạy migration. Sau V16, cả hai giá trị phải là 0.
SELECT COUNT(*) AS duplicate_user_groups, COALESCE(SUM(profile_count - 1), 0) AS extra_profiles
FROM (
    SELECT COUNT(*) AS profile_count
    FROM tenant_profiles
    WHERE user_id IS NOT NULL
    GROUP BY user_id
    HAVING COUNT(*) > 1
) AS duplicates;

SELECT COUNT(*) AS missing_tenant_profiles
FROM rental_contracts AS c
LEFT JOIN tenant_profiles AS t ON t.id = c.tenant_profile_id
WHERE t.id IS NULL;

SELECT COUNT(*) AS legacy_profiles
FROM tenant_profiles
WHERE user_id IS NULL;

-- Xác minh cấu hình FK và engine trên schema được khôi phục.
SELECT table_schema, table_name, column_name, referenced_table_name
FROM information_schema.key_column_usage
WHERE referenced_table_schema = DATABASE()
  AND referenced_table_name IN ('tenant_profiles', 'rental_contracts')
ORDER BY table_schema, table_name, column_name;

SELECT engine
FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_name = 'tenant_profiles';

-- Sau V16, kỳ vọng đúng một dòng, non_unique = 0 và column_name = user_id.
SELECT index_name, non_unique, seq_in_index, column_name
FROM information_schema.statistics
WHERE table_schema = DATABASE() AND table_name = 'tenant_profiles'
  AND index_name = 'uq_tenant_profiles_user_id';

-- Đối chiếu tổng thể trước và sau khi triển khai. Lưu kết quả trong hồ sơ vận hành nội bộ.
SELECT COUNT(*) AS contract_count FROM rental_contracts;

SELECT COUNT(*) AS deposit_line_count, COALESCE(SUM(applied_amount), 0) AS applied_amount
FROM contract_deposits;

SELECT COUNT(*) AS balance_count,
       COALESCE(SUM(consumed_amount), 0) AS consumed_amount,
       COALESCE(SUM(refunded_amount), 0) AS refunded_amount
FROM rental_deposit_balances;

-- Đặt @audit_contract_uuid trong phiên kiểm tra nếu cần đối chiếu một hợp đồng cụ thể.
SELECT c.status, c.deposit_required, d.deposit_lines, d.applied_amount,
       b.balance_version, b.consumed_amount, b.refunded_amount
FROM rental_contracts AS c
LEFT JOIN (
    SELECT contract_id, COUNT(*) AS deposit_lines, COALESCE(SUM(applied_amount), 0) AS applied_amount
    FROM contract_deposits
    WHERE contract_id = UUID_TO_BIN(@audit_contract_uuid)
    GROUP BY contract_id
) AS d ON d.contract_id = c.id
LEFT JOIN rental_deposit_balances AS b ON b.contract_id = c.id
WHERE c.id = UUID_TO_BIN(@audit_contract_uuid);

-- So sánh kết quả khi không có tiến trình ghi.
CHECKSUM TABLE rental_contracts, contract_deposits, rental_deposit_balances, rental_deposit_holds,
    rental_deposit_hold_receipts, rental_finance_operations, rental_finance_completions, checkout_settlements,
    billing_period_snapshots, contract_occupancy_intervals, rental_property_activation_intents,
    rental_property_release_intents EXTENDED;
