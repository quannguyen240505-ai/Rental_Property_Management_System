# Property / Billing pricing contract (FR-06)

## Read
`GET /api/properties/{propertyId}/pricing?from=2026-12-01&to=2027-01-01`
Forward the original Bearer JWT; OWNER or assigned STAFF only. Dates are ISO LocalDate, half-open `[from,to)`; return every overlapping policy with original validity dates, sorted by effectiveFrom then version. Empty range coverage is represented by `policies: []` or a partial history (never synthesize a zero price). `effectiveTo: null` means open ended.

```json
{"propertyId":"af74b2eb-5f10-433c-a7b0-5473ff892c3c","currency":"VND","policies":[{"policyId":"7202d12e-9477-4bce-80fa-30e74f7c2081","version":1,"effectiveFrom":"2026-12-01","effectiveTo":null,"items":[{"chargeCode":"ELECTRICITY","lineType":"ELECTRICITY","description":"Electricity","unit":"KWH","unitPrice":3500}]}]}
```

## Write (MVP proposal)
`PUT /api/properties/{propertyId}/pricing`, OWNER only, full replacement set for a new effective month, not a partial patch. Returns HTTP 200 and the created policy DTO (without the outer response wrapper). Example:

```json
{"effectiveFrom":"2026-12-01","items":[{"chargeCode":"ELECTRICITY","lineType":"ELECTRICITY","description":"Electricity","unit":"KWH","unitPrice":3500},{"chargeCode":"WATER","lineType":"WATER","description":"Water","unit":"M3","unitPrice":15000},{"chargeCode":"INTERNET","lineType":"SERVICE_FEE","description":"Internet","unit":"ROOM_MONTH","unitPrice":100000}]}
```

Versions are append-only; a new version must start after the latest one, on the first day of a month. First setup may start in the past; later changes may not be backdated. The prior open-ended version is closed atomically at the new start. Repeating the identical latest PUT returns that same version. No edits to historical prices or deletion. A scheduled version cannot be replaced by this MVP API. A property row lock serializes concurrent writers. No migration seeds prices. Items omitted from a version are absent, not free. Zero is an explicitly configured price. Charges have unique uppercase codes per version; ELECTRICITY/KWH, WATER/M3, SERVICE_FEE or OTHER/ROOM_MONTH; RENT comes from Rental Contract, not this API. Long integer nonnegative VND, description max 255, 1-100 items. These write restrictions are proposed operational rules to confirm during review.

## Errors
400 invalid dates, missing fields, negative/fractional/out-of-range price, duplicate chargeCode, unsupported unit/type; 401 unauthenticated, 403 insufficient role/scope, 404 nonexistent property for authorized OWNER, 409 overlap or forbidden backdating. Scope is checked before revealing existence to STAFF.

## Billing responsibilities
Use contract rent, meter reading quantity, explicit applicable fee codes; persist snapshots (policyId/version/chargeCode/description/unit/unitPrice/quantity/amount) when creating invoice and never recalculate issued invoices from live rates. ROOM_MONTH describes a unit only. Billing determines applicable fee codes based on the rental contract or business configuration, retrieves prices from Pricing Policy, and persists invoice snapshots. Do not silently include every configured fee, use missing prices as zero, or select an arbitrary version if a billing period spans multiple policies. Billing must verify coverage and the applicable period, reject unresolved cases. User JWT forwarding only; automated service identity is out of scope.

## Verification
`mvn -pl property-service test` and `mvn -pl property-service -Pmysql-it verify` using the existing dedicated rental_property_test_db profile. Migration V7 adds two tables, no changes to existing migrations. Sample rates are test values only.
