# Property / Billing pricing contract (FR-06)

## Read
`GET /api/properties/{propertyId}/pricing?from=2026-12-01&to=2027-01-01`
Forward the original Bearer JWT; OWNER or assigned STAFF only. Dates are ISO LocalDate, half-open `[from,to)`; return every overlapping policy with original validity dates, sorted by effectiveFrom then version. Empty range coverage is represented by `policies: []` or a partial history (never synthesize a zero price). `effectiveTo: null` means open ended.

```json
{"propertyId":"af74b2eb-5f10-433c-a7b0-5473ff892c3c","currency":"VND","policies":[{"policyId":"7202d12e-9477-4bce-80fa-30e74f7c2081","version":1,"effectiveFrom":"2026-12-01","effectiveTo":null,"changeReason":null,"items":[{"chargeCode":"ELECTRICITY","lineType":"ELECTRICITY","description":"Electricity","unit":"KWH","unitPrice":3500}]}]}
```

### Billing lookup at period start (agreed with Billing)
Call the existing GET with `from=periodStart` and `to=periodStart.plusDays(1)`. Require exactly one returned policy covering that date (`effectiveFrom <= periodStart < effectiveTo`, null end means open-ended). Missing or ambiguous coverage is an error; do not synthesize zero prices. Keep that policy snapshot for the entire rental period even if a newer policy starts within it. Billing confirmed this cutover and snapshot rule on 2026-12-08.

## Write (MVP proposal)
`PUT /api/properties/{propertyId}/pricing`, OWNER only, full replacement set for a new effective date, not a partial patch. Returns HTTP 200 and the created policy DTO (without the outer response wrapper). Example:

```json
{"effectiveFrom":"2026-12-15","changeReason":"Updated fee configuration","items":[{"chargeCode":"ELECTRICITY","lineType":"ELECTRICITY","description":"Electricity","unit":"KWH","unitPrice":3500},{"chargeCode":"WATER","lineType":"WATER","description":"Water","unit":"M3","unitPrice":15000},{"chargeCode":"INTERNET_WASTE","lineType":"SERVICE_FEE","description":"Internet and waste","unit":"PERSON_MONTH","unitPrice":50000},{"chargeCode":"PARKING","lineType":"SERVICE_FEE","description":"Parking","unit":"ROOM_MONTH","unitPrice":0}]}
```

Versions are append-only; a new version must start after the latest one, on any valid calendar date. First setup may start in the past; subsequent versions must start strictly after today in Asia/Ho_Chi_Minh. `changeReason` (trimmed string, max 500 characters) is required for subsequent versions; optional for first setup and null for legacy data. The policy response includes `changeReason`. The prior open-ended version is closed atomically at the new start. Repeating the identical latest PUT (date, normalized items, normalized reason) returns that same version; legacy exact replays remain accepted. No edits to historical prices or deletion. A scheduled version cannot be replaced by this MVP API. A property row lock serializes concurrent writers. No migration seeds prices. Except for the first-setup default described below, items omitted from a version are absent, not free. Zero is an explicitly configured price. Charges have unique uppercase codes per version; ELECTRICITY/KWH, WATER/M3, SERVICE_FEE or OTHER with ROOM_MONTH or PERSON_MONTH; RENT comes from Rental Contract, not this API. Long integer nonnegative VND, description max 255, 1-100 items. New versions reject separate INTERNET and WASTE codes, require INTERNET_WASTE to use SERVICE_FEE/PERSON_MONTH, and require PARKING to have zero price when configured. Existing historical codes remain readable. INTERNET_WASTE defaults to 50,000 VND/person/rental period on the first successful publish if omitted. The server persists the charge as SERVICE_FEE/PERSON_MONTH in that version; an explicit OWNER rate (including zero) is preserved. A first-version retry with the same normalized values and reason can omit the same server-defaulted charge. Exact legacy replays are checked first. The 100-item limit includes the default. Subsequent publishes remain full replacements: send the intended INTERNET_WASTE rate explicitly to retain or update it. No historical policy is backfilled and no default is synthesized on reads. PARKING remains free; omission does not create a parking line. Confirm any legacy aliases and fee applicability before integration. Notification of changed prices is not implemented in this patch.

## Errors
400 invalid dates, missing fields, negative/fractional/out-of-range price, duplicate chargeCode, unsupported unit/type; 401 unauthenticated, 403 insufficient role/scope, 404 nonexistent property for authorized OWNER, 409 overlap or forbidden backdating. Scope is checked before revealing existence to STAFF.

## Billing responsibilities
Use contract rent, meter reading quantity, explicit applicable fee codes; persist snapshots (policyId/version/chargeCode/description/unit/unitPrice/quantity/amount) when creating invoice and never recalculate issued invoices from live rates. ROOM_MONTH and PERSON_MONTH describe units only. PERSON_MONTH quantity/proration comes from Rental occupant history and is calculated by Billing. Billing determines applicable fee codes based on the rental contract or business configuration, retrieves prices from Pricing Policy, and persists invoice snapshots. Do not silently include every configured fee, use missing prices as zero, or apply an arbitrary version. For the agreed period-start rule, Billing must verify coverage at periodStart and retain the selected version for the period; reject unresolved cases. User JWT forwarding only; automated service identity is out of scope.

## Verification
`mvn -pl property-service test` and `mvn -pl property-service -Pmysql-it verify` using the existing dedicated rental_property_test_db profile. Migration V7 adds two tables; V8 adds nullable change_reason and extends the unit constraint without rewriting legacy prices. No changes to existing migrations. The initial INTERNET_WASTE default is persisted by Property, not hard-coded by Billing.
