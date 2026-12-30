# Billing financial integrity

## Meter readings

`POST /api/meter-readings` allows OWNER and assigned STAFF. Billing forwards the caller's bearer authorization to the existing Property `GET /api/rooms/{id}` and `GET /api/properties/{id}` endpoints. Property applies its existing scope checks. Billing confirms both identities and the room–property relationship before acquiring the MySQL meter lock.

For STAFF, `GET /api/meter-readings?roomId=…&period=…` resolves the room through Property and constrains the Billing query to that room and its property. OWNER retains the global read scope.

Property rejection preserves HTTP 401, 403 or 404. A mismatched room and property returns 409 `ROOM_PROPERTY_MISMATCH`. An unavailable dependency or unusable upstream response returns 503 `PROPERTY_CONTEXT_UNAVAILABLE`. A rejected request writes neither the reading nor the meter lock. Duplicate and continuity rules remain in force after validation.

## Payment history

`GET /api/invoices/{id}/payment-history` reads the existing Billing ledger. It never records a payment. An existing invoice with no payments returns `200 []`. A missing invoice returns 404. OWNER follows the existing global owner scope. STAFF can read invoices and history within their current Property assignments. TENANT can see only their own non-DRAFT invoice. Other roles receive 403 and unauthenticated callers receive 401.

Each row contains `id`, integer VND `amount`, nullable `paymentMethod`, nullable `reference`, and `appliedAt` as a local Billing timestamp. `reference` is returned only for OWNER. Historical rows can lack a method. Rows are ordered by `appliedAt` descending, then by `id` descending to resolve timestamp ties. The response excludes retry keys, provider transaction IDs and recorder identities. No schema migration is required.

## STAFF invoice and debt access

- `GET /api/invoices?contractId=…&period=…` uses current Property assignments in the STAFF query. `GET /api/invoices?roomId=…&period=…` is an additive lookup for OWNER and STAFF. It verifies the room and constrains the query to the room, property and billing period. Supply exactly one lookup key.
- Invoice detail and payment history verify the invoice's stored room and property through Property before returning lines or ledger entries to STAFF. `GET /api/debts` applies the current Property assignment set in SQL before calculating totals. Property can return 403 for STAFF with no assignments.
- Invoice creation and issue still require OWNER. Rental's tenant profile lookup is OWNER-only. STAFF create and issue require a Rental contract that can confirm the tenant account for a verified, authorized room before Billing persists or issues an invoice.

## STAFF-reported invoice collections

Final manual recording and retry reconciliation remain OWNER-only. SOA-09 covers deposit receipt handovers. To support FR-19 for invoices, agree on a separate collection report linked to the verified invoice and property, with a STAFF actor, method, amount and idempotency key. Keep reported amounts out of the ledger. An authorized OWNER can confirm a report against the current unpaid amount. Billing can then apply the payment and mark the report confirmed in one transaction with a unique report reference. Cash handover, bank evidence, partial confirmation and rejection need business approval before implementation.

## Pending financial policy decisions

Rental exposes `rentAmount`. The demo guide describes prefilling that value and transferring meter consumption. The current contracts do not define how Billing must handle proration, negotiated adjustments, multiple rent lines, or utility allocations. Backend invoice amount and eligibility validation therefore keep the existing behavior until these policies are approved.

- Rent. Proposed default is one RENT line at the contractual monthly amount for a full period. For a partial period, use the number of calendar days inside the active contract and billing month divided by the number of calendar days in that month, then round the resulting VND total half up. Keep service fees and approved rent adjustments on separate lines with a reason and audit identity.
- Utilities. Proposed default is one metered line per type matched to property, room, period and type. A missing reading blocks that metered line. Zero usage is allowed when the stored delta is zero. An approved waiver can set the unit rate to zero while preserving the measured quantity. Keep approved adjustments or allocations separate from measured usage.
- Rollout. Confirm how to validate existing drafts before enforcing these rules at issue time. Preserve issued invoice snapshots and provide an explicit reconciliation path for existing drafts.
