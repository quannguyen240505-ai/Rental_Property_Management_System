# Property Occupancy History V14

Status: integration candidate. Not approved for production rollout.

## Endpoint

GET /internal/properties/{propertyId}/occupancy-history?occurredAt={UTC_ISO_INSTANT}

Workload:
- Client: rental-property-lookup
- Audience: property-service
- Exact scope: property.occupancy-history.read
- Method: GET only
- Existing internal workload gate remains unchanged.

Auth registers the historical scope for rental-property-lookup only. The workload client remains disabled by default; runtime acceptance and verified coverage are required before enabling historical lookup.
Real token issuance requires coordinated approval and QA.

## Response

- propertyId: canonical UUID
- occurredAt: requested UTC instant
- coverageFrom: inclusive verified coverage boundary
- candidateOccupancies: array of occupancy evidence

Each candidate contains:
- occupancyId
- contractId
- propertyId
- roomId
- tenantUserId
- occupiedAt
- releasedAt (nullable)

All identities are UUIDs. All timestamps represent UTC instants.

## Time semantics

Property evidence uses [occupiedAt, releasedAt).
An OCCUPY ACK supplies occupiedAt.
A RELEASE ACK supplies releasedAt.

RELEASE appliedAt is not the business handover timestamp.
Rental must apply its persisted handedOverAt and contract evidence
before resolving the final tenant recipients.

Retries must preserve the original occurredAt.
A subsequent release may enrich releasedAt without changing
the historical interval membership at the original instant.

## Coverage and reconciliation

V14 creates an empty coverage table.
Existing ledger rows do not automatically establish completeness.

Coverage requires a separately verified reconciliation of:
- historical room membership;
- occupancy history and durable OCCUPY/RELEASE ACK identities;
- open occupancy and legacy contracts;
- completeness from coverageFrom through cutover;
- absence of inconsistent or overlapping occupancy intervals.

Coverage timestamps must satisfy:
coverageFrom <= cutoverAt <= reconciledAt.

Only an explicitly verified coverage attestation permits lookup.
Missing, revoked or inconsistent evidence fails closed.

Do not infer history from current room membership.
Do not invent historical ACKs or backfill business handover timestamps.
The operational approval and attestation provisioning procedure
must be agreed before production rollout.

## Error contract

400: invalid property UUID or occurredAt.
401: missing or invalid workload authentication.
403: wrong client, scope or HTTP method.
404: property does not exist.
409: incomplete or inconsistent historical coverage.
503: verification or history storage unavailable.

A verified empty candidate array is valid.
An unverified empty history is not a successful lookup.

## Consistency

Coverage lock and REPEATABLE_READ protect the history snapshot
against concurrent lifecycle writes.

Property does not return final recipient decisions.
Rental must not substitute current occupancy or partial recipients
when historical evidence cannot be verified.

## Release restrictions

V14 is additive. Preserve previous migration checksums.
No production coverage seeding.
No cross-service database access.
No scheduler or unaccepted feature gate activation.
Live Auth/Rental/Pricing Notification E2E remains pending.
