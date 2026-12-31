# Safe DRAFT Contract Management API

Phase 2 — `fix/sang/rental-finalization` (Rental Service)

## Feature Gate (Default OFF)

Both endpoints are guarded by `rental.draft-management.enabled` (env: `RENTAL_DRAFT_MANAGEMENT_ENABLED`, default **`false`**) until cross-service concurrency protection between Payment TOPUP collection and Rental DRAFT mutation is finalized with Finance.

- When disabled, `PATCH /api/contracts/{id}` and `POST /api/contracts/{id}/cancel` fail closed at the backend with `503 Service Unavailable` (`{"message": "DRAFT_MANAGEMENT_DISABLED"}`) without acquiring locks or mutating data.
- On Frontend, `DRAFT_MANAGEMENT_ENABLED` (`src/app/features/rental/draft-management.config.ts`) also defaults to `false`.

## Endpoints

### 1. Edit eligible DRAFT contract

- **Method & Path:** `PATCH /api/contracts/{id}`
- **Auth:** `ROLE_OWNER` only + Property ownership check for `contract.roomId`.
  - Missing/invalid token → `401 Unauthorized`
  - `ROLE_STAFF` or non-owner → `403 Forbidden`
- **Request Body (`UpdateDraftContractRequest`):**

```json
{
  "expectedVersion": 0,
  "startDate": "2026-11-15",
  "endDate": "2027-05-15",
  "rentAmount": 3500000,
  "depositRequired": 4000000
}
```

| Field | Type | Validation | Notes |
| --- | --- | --- | --- |
| `expectedVersion` | `Long` | `@NotNull` | Optimistic lock token from `RentalContractResponse.version`. |
| `startDate` | `LocalDate` (`yyyy-MM-dd`) | `@NotNull` | ISO date. FE displays/parses `dd/MM/yyyy`. |
| `endDate` | `LocalDate` (`yyyy-MM-dd`) | `@NotNull`, must be after `startDate` | Otherwise `400 BAD_REQUEST`. |
| `rentAmount` | `Long` | `@NotNull`, `@PositiveOrZero` | Whole VND amount. |
| `depositRequired` | `Long` | `@NotNull`, `@PositiveOrZero` | Whole VND amount. |

`roomId`, `tenantProfileId`, `holdId`, `creationRequestId`, and `status` are immutable on edit.
If the submitted terms already match the persisted values and `expectedVersion` matches, the endpoint returns `200 OK` without bumping `version`.

- **Response (`200 OK`):** `RentalContractResponse` (includes updated `version` and preserved `creationRequestId`).

### 2. Cancel eligible DRAFT contract

- **Method & Path:** `POST /api/contracts/{id}/cancel`
- **Auth:** `ROLE_OWNER` only + Property ownership check for `contract.roomId`.
  - Missing/invalid token → `401 Unauthorized`
  - `ROLE_STAFF` or non-owner → `403 Forbidden`
- **Request Body (`CancelDraftContractRequest`):**

```json
{
  "expectedVersion": 0
}
```

| Field | Type | Validation | Notes |
| --- | --- | --- | --- |
| `expectedVersion` | `Long` | `@NotNull` | Optimistic lock token from `RentalContractResponse.version`. |

- **Behavior:**
  - Never deletes the database row.
  - Sets `status = CANCELLED` and increments `version`.
  - Preserves `creationRequestId`, terms, and any applicable-fees audit fields.
  - Never refunds, confiscates deposits, or releases a Property Hold.
  - Replaying the cancelled contract's `creationRequestId` on `POST /api/contracts` returns the original `CANCELLED` contract (or `409 CREATION_REQUEST_MISMATCH` if terms differ).
  - Creating a brand-new DRAFT with a **new** `creationRequestId` is allowed after cancellation.
- **Response (`200 OK`):** `RentalContractResponse` with `status: "CANCELLED"` and updated `version`.

## `RentalContractResponse` change

Added field:

- `version` (`Long`, nullable only in legacy overloaded Java constructors) — current JPA `@Version` value used as `expectedVersion` on subsequent `PATCH` / `POST .../cancel` calls.

All existing fields remain unchanged.

## Locking & Transaction Guarantees

Both endpoints execute inside `@Transactional(isolation = Isolation.READ_COMMITTED)` with lock ordering matching activation, deposit apply, and release:

1. `rental_contracts` row (`SELECT ... FOR UPDATE`)
2. Ownership check via `RentalContractAccessService.requireContractAccess(contract)`
3. `room_activation_locks` row (`RoomActivationLockManager.lockRoom(roomId)`)

This prevents deadlocks and serializes concurrent edit, cancel, activation, and deposit-apply requests.

## Error Codes (`409 Conflict` body: `{"message": "<CODE>"}`)

| Code | When returned |
| --- | --- |
| `CONTRACT_ALREADY_CANCELLED` | Contract is already `CANCELLED`. |
| `DRAFT_ONLY_EDIT_ALLOWED` | Edit attempted on non-`DRAFT` contract (`ACTIVE`, `ENDED`, etc.). |
| `DRAFT_ONLY_CANCEL_ALLOWED` | Cancel attempted on non-`DRAFT` contract (`ACTIVE`, `ENDED`, etc.). |
| `CONTRACT_VERSION_CONFLICT` | `expectedVersion` does not match persisted `version`. |
| `DRAFT_HAS_LINKED_HOLD` | `hold_id` is non-null. Coordinate Hold handling with Property/Payment first. |
| `DRAFT_HAS_APPLIED_DEPOSIT` | Any row exists in `contract_deposits`, `rental_deposit_holds`, or `rental_deposit_balances`. |
| `DRAFT_HAS_PAYMENT_TOPUP_RECEIPT` | Payment Service already has at least one top-up receipt for this contract (`GET /api/payments/contracts/{id}/deposit-topups`), even if not yet applied to Rental's Deposit Ledger. If Payment Service is unavailable, fails closed with `503 Service Unavailable`. |
| `DRAFT_HAS_FINANCIAL_RECORDS` | Any row exists in `rental_finance_operations` or `rental_finance_completions`. |
| `DRAFT_HAS_PENDING_ACTIVATION` | Any row exists in `rental_property_activation_intents`. |
| `DRAFT_HAS_HISTORICAL_RECORDS` | Any row exists in `billing_period_snapshots`, `contract_occupancy_intervals`, `checkout_settlements`, or `rental_property_release_intents`. |
| `DRAFT_HAS_CONFIRMED_APPLICABLE_FEES` | Edit attempted to change terms on a DRAFT that already has an applicable-fees snapshot (`applicable_fees_status != UNSPECIFIED`, version > 0, or metadata present). |

Other status codes:

- `400 Bad Request` — validation error or `endDate <= startDate`.
- `401 Unauthorized` — missing or invalid Bearer token.
- `403 Forbidden` — non-OWNER role or caller does not own the room's property.
- `404 Not Found` — contract ID does not exist.

## Frontend Behavior (`contract-detail`)

- Edit/Cancel controls render only when `status === "DRAFT"`.
- Controls are disabled with clear Vietnamese explanations when `holdId` is present, applied deposits exist, deposit ledger is still loading/unverified, `version` is missing, or (for edit) `applicableFeesStatus !== "UNSPECIFIED"`.
- Edit inputs use `dd/MM/yyyy` and send ISO `yyyy-MM-dd` with `expectedVersion`.
- Confirmation dialog (`window.confirm`) is required before editing or cancelling.
- In-flight busy signals prevent duplicate submissions and lock activation/Hold apply buttons during mutation.
- On `409 Conflict` or ambiguous network/timeout/5xx failure, FE does **not** automatically retry; it shows a clear Vietnamese message and reloads the contract from Rental.
