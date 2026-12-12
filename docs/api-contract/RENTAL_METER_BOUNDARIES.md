# Meter readings for rental-period invoices

Implementation is blocked pending agreement on the boundary readings contract.

## What the integrated services can prove

- Billing's `POST /api/meter-readings` stores one pair of indexes per room, utility type and `YYYY-MM`. `recordedAt` captures the write time. The request and schema carry neither measurement date, physical meter identity, nor the readings at a meter replacement. The existing continuity check compares monthly rows and cannot prove a reading at a rental-period boundary.
- Rental's `GET /api/contracts/{id}/billing-context?periodNumber=…` returns certified dates and a fingerprint. The billable interval is `[periodStart, billableUntilExclusive)`. For early checkout, Rental includes the checkout date only when the room was used that day, subject to the contract and period limits. Occupancy certification supplies no utility indexes.
- Property supplies the room/property relationship and the pricing policy covering `periodStart`, including utility units and rates when configured. It supplies no measured indexes. Billing already snapshots this policy but blocks issuance of rental-period drafts.

## Contract requiring agreement

| Decision | Proposed contract |
| --- | --- |
| Boundary and evidence | Define the property business timezone and the physical measurement point for each boundary. Use the opening index at the start of `periodStart` and the closing index at the start of `billableUntilExclusive`. A reading taken during handover qualifies only under an agreed rule that proves it represents that cutoff. Define who verifies readings and evidence. |
| API and authorization | Add append-only `POST /api/meter-readings/boundaries` and scoped `GET /api/meter-readings/boundaries?roomId=…&boundaryDate=…`. Write fields include property and room IDs, utility type, meter identity, actual measurement time, boundary date, index and evidence reference. Billing verifies room/property and OWNER or assigned STAFF access. Define the approval role, idempotency key and conflict behavior for competing readings at the same boundary. |
| Schema and meter lifecycle | Add a separate measurement table with stable IDs, actual measurement time, effective boundary, meter identity, value/unit, actor and evidence. Define how an approved correction supersedes a reading without mutating history. For a replacement/reset, require the old final and new initial indexes and their effective times. Define whether meters are room-level or shared, and any allocation rules. |
| Applicable utilities | Supply the required utility codes by room or rental terms and specify the measurement units and precision. Define how an explicit exemption is represented. A missing policy item or measurement cannot represent zero. |
| Invoice and issue | Match accepted evidence exactly to Rental's two boundaries and the confirmed meter chain. Sum nonnegative index deltas within each meter segment and apply the snapshotted period-start rate. Persist source measurement IDs, dates, indexes, units, quantity, rate and amount with the draft. At issue, validate the Rental fingerprint and accepted reading revisions against the draft snapshot with a defined concurrency rule. A stale draft needs explicit replacement. |

Preserve existing monthly rows and issued invoices. Legacy rows can remain available for their existing monthly flow. Any migration of legacy rows into the new model requires independent evidence of both measurement boundaries. A zero-usage line requires equal verified indexes or verified zero consumption over every segment. Missing or disputed evidence, incomplete replacement history and absent required prices block issue.