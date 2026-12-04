# Billing financial integrity

## Meter readings

`POST /api/meter-readings` remains OWNER-only. Billing forwards the caller's bearer authorization to the existing Property `GET /api/rooms/{id}` and `GET /api/properties/{id}` endpoints. Property applies its existing scope checks. Billing confirms both identities and the room–property relationship before acquiring the MySQL meter lock.

Property rejection preserves HTTP 401, 403 or 404. A mismatched room and property returns 409 `ROOM_PROPERTY_MISMATCH`. An unavailable dependency or unusable upstream response returns 503 `PROPERTY_CONTEXT_UNAVAILABLE`. A rejected request writes neither the reading nor the meter lock. Duplicate and continuity rules remain in force after validation.

## Payment history

`GET /api/invoices/{id}/payment-history` reads the existing Billing ledger. It never records a payment. An existing invoice with no payments returns `200 []`. A missing invoice returns 404. OWNER follows the existing global owner scope. TENANT can see only their own non-DRAFT invoice. Other roles receive 403 and unauthenticated callers receive 401.

Each row contains `id`, integer VND `amount`, nullable `paymentMethod`, nullable `reference`, and `appliedAt` as a local Billing timestamp. `reference` is returned only for OWNER. Historical rows can lack a method. Rows are ordered by `appliedAt` descending, then by `id` descending to resolve timestamp ties. The response excludes retry keys, provider transaction IDs and recorder identities. No schema migration is required.

## Pending financial policy decisions

Rental exposes `rentAmount`. The demo guide describes prefilling that value and transferring meter consumption. The current contracts do not define how Billing must handle proration, negotiated adjustments, multiple rent lines, or utility allocations. Backend invoice amount and eligibility validation therefore keep the existing behavior until these policies are approved.

- Rent. Proposed default is one RENT line at the contractual monthly amount for a full period. For a partial period, use the number of calendar days inside the active contract and billing month divided by the number of calendar days in that month, then round the resulting VND total half up. Keep service fees and approved rent adjustments on separate lines with a reason and audit identity.
- Utilities. Proposed default is one metered line per type matched to property, room, period and type. A missing reading blocks that metered line. Zero usage is allowed when the stored delta is zero. An approved waiver can set the unit rate to zero while preserving the measured quantity. Keep approved adjustments or allocations separate from measured usage.
- Rollout. Confirm how to validate existing drafts before enforcing these rules at issue time. Preserve issued invoice snapshots and provide an explicit reconciliation path for existing drafts.
