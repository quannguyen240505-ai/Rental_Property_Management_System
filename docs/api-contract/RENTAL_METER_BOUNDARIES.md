
# Meter readings for rental-period invoices

Billing manages one active electricity meter (kWh) and one active water meter (m³) per room. Each meter has a stable ID, serial number and installation time. Quantities and indexes allow three decimal places. OWNER registers the initial meters. OWNER and assigned STAFF can record measurements and replacements after Billing verifies the room/property relationship and access through Property.

## Measurements and verification

- `GET /api/meter-readings/boundaries?roomId=…&propertyId=…` returns the meter chain and all reading revisions for the room. Optional `boundaryDate` selects the readings at the start of that local date.
- `POST /api/meter-readings/meters` registers the first meter with `roomId`, `propertyId`, `utilityType`, `serialNumber` and `installedAt`.
- `POST /api/meter-readings/boundaries` takes multipart JSON `reading` and JPEG/PNG `image`. JSON fields are `roomId`, `propertyId`, `meterId`, `measuredAt` and `value`. Billing records the authenticated actor and server-side `recordedAt`. Instants use ISO 8601 and are stored in UTC. The business timezone is `Asia/Ho_Chi_Minh`.
- A replacement records the final value on the old meter and adds `replacementSerialNumber`, `replacementInitialValue` and `reason`. The timestamp is the common switch point. Billing creates the new meter and stores both indexes and their shared evidence atomically. A reset is recorded as a new meter lifecycle with its own identifier.
- Repeating the same request and photo as the same authenticated actor returns the existing revision. A conflicting submission for the same meter and measurement time returns 409. OWNER can submit a new revision with `supersedesId` and `reason`. The meter and instant stay fixed. A replacement correction can revise both indexes. A submitted correction becomes current and pending, so the previous verification cannot authorize issuance while the correction is unresolved.
- OWNER verifies or disputes the current revision through `POST /api/meter-readings/boundaries/{id}/decision?roomId=…&propertyId=…` with action `VERIFY` or `DISPUTE`. A dispute requires a reason and a new verified correction to resolve. Managed images use the existing scoped evidence endpoint.

## Billing period and issuance

- `GET /api/invoices/rental-periods?contractId=…&roomId=…&propertyId=…&periodNumber=…` returns Rental's certified context and the invoice history for that rental period. `POST /api/invoices/rental-periods` creates a draft using the same four fields, optional applicable fee codes in `applicableFees` and optional `replacesInvoiceId`.
- Billing uses `[periodStart, billableUntilExclusive)` from Rental, including Rental's early-checkout rule. Opening and closing measurements must represent 00:00 local time at the corresponding cutoffs. A replacement exactly at a cutoff supplies the old final index for the period ending there and the new initial index for the period starting there.
- Each segment must have verified evidence at both ends and a nonnegative delta. Billing sums the individual meter deltas per utility, applies the rate covering `periodStart` and rounds each utility charge once to whole VND using HALF_UP. Both utilities require configured price items and verified indexes. Equal verified indexes support zero usage.
- A draft snapshots Rental's fingerprint, dates and terms, the pricing policy and version, each meter and reading revision, evidence references, indexes, units, quantities, rates and amounts. Billing serializes room/meter writes with draft and issuance validation using the existing meter locks. Issuance rechecks Rental and Property through their current read APIs and compares the selected readings under lock. These reads certify the upstream state at fetch time. A changed source, incomplete cycle, missing price/evidence or disputed reading blocks issuance. Cancel a stale draft and create an explicit replacement.
- V16 adds the meter tables. Existing monthly readings and historical invoices retain their identity and data. Pre-V16 rental drafts require cancellation and replacement to establish a verified snapshot.
