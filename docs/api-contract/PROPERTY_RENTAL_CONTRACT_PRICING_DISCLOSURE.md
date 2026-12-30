# Contract pricing disclosure before confirmation — coordination proposal

Status: BLOCKED pending Rental BE/FE integration (Sáng). Existing OWNER/assigned STAFF pricing-management DTO and API remain valid. This proposal reuses Rental's draft and confirmation/activation flow.

## Current gap

The Property read endpoint `GET /api/properties/{propertyId}/pricing?from=...&to=...` requires OWNER/assigned STAFF. Rental #44 draft/activation DTO has start date and contract rent, with no pricing disclosure or confirmation version check. Public Room DTO only has monthly rent. FE #25/30 contract screens do not present the policy to the tenant before confirmation. A tenant cannot use the management pricing route directly.

## Minimal API contract for coordination
Property now offers `GET /internal/properties/{propertyId}/pricing?from=YYYY-MM-DD&to=YYYY-MM-DD` to the `rental-property-pricing` workload (audience `property-service`, scope `property.pricing.read`). Rental selects the policy covering contract `startDate` for preview and owns `applicableFees`; the management route remains OWNER/assigned STAFF only. Auth Registry runtime and cross-service E2E are BLOCKED pending checkpoints.


Extend the existing scoped Rental contract detail/draft response with a read-only, applicable pricing preview (or use an existing preview endpoint if Sáng has one). Rental determines `propertyId`, tenant and `startDate` from the authorized contract. Do not accept an arbitrary property or arbitrary tenant identity from the browser. Rental reads exactly `from=startDate`, `to=startDate.plusDays(1)` via an authorized Property call. Existing OWNER/assigned STAFF access can be reused for their workflows; for tenant access, agree the minimum trusted Rental-to-Property read scope with Quân and Thiện. Do not expand management GET authorization to all tenants.

Reuse the existing policy DTO: `policyId`, `version`, `effectiveFrom`, `effectiveTo`, `currency` (from root response), and `items` containing `chargeCode`, `lineType`, `description`, `unit`, `unitPrice`. Include `propertyId` and `startDate` in the contract context. Exactly one policy must cover `effectiveFrom <= startDate < effectiveTo` (open end allowed). Show applicable fee codes only where contract fee applicability is defined by Rental/Billing. Do not calculate invoice amounts here. `PERSON_MONTH` is per person per rental period, `INTERNET_WASTE` is combined and uses that unit, `PARKING` has price zero if configured; missing charges are not zero-priced. Contract rent remains separate.

At the existing confirmation point, send the policy identifier/version actually shown and the contract identity. Rental must resolve authoritative coverage again for the persisted start date immediately before accepting confirmation, compare the displayed identifier/version, and reject stale or changed context with 409 (`PRICING_PREVIEW_CHANGED` proposed). Refresh the existing preview and require the user to confirm again. Missing/ambiguous coverage or unavailable upstream must block confirmation with a clear error. The authoritative check and activation intent must be coordinated under Rental's existing contract concurrency controls; the cross-service race boundary must be clarified before claiming atomic end-to-end acceptance. Do not modify historical invoice snapshots.

## Acceptance cases (pending cross-service QA)

1. Tenant has access to own draft/contract only. Attempts to read other tenants' pricing context are forbidden.
2. Start date before/on/after a future version's effective date selects the single correct policy and displays version, effective date, units and unit prices before confirm.
3. OWNER adds a version after preview but before confirm, covering the persisted start date. Confirmation rejects the old preview and requires the new version; if the new version starts later than the contract start date, existing applicable policy remains valid.
4. No coverage, ambiguous coverage, malformed response and unavailable Property fail closed. A tenant does not confirm with synthesized rates.
5. PERSON_MONTH/INTERNET_WASTE/PARKING and explicit zero are rendered consistently with the Property policy DTO. No new fee or rent calculation is introduced.
6. No edit to an issued invoice or its policy snapshot. Billing independently selects its period-start snapshot under the existing agreed rule.

Ownership: Sáng supplies authorized contract API, confirmation concurrency/check and Rental UI integration. Thiện supplies existing Property policy DTO and pricing semantics, validates candidate UI/API. Quốc confirms charge applicability and period-start Billing behavior. No new public pricing endpoint is implemented until this contract is agreed.
