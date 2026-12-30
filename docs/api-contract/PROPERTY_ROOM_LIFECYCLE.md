# Property Occupancy Lifecycle v1 — implementation candidate

Rental owns activation intent, contract identity, tenant linkage and Finance Completion.
Property owns room state, hold state, occupancy history and durable operation ACK.

## Workload boundary

Only RS256 workload `rental-property-lifecycle`, audience `property-service`, scope
`property.rooms.write`, can POST the two routes below. Requires both
`WORKLOAD_PROPERTY_INTERNAL_ENABLED=true` and `WORKLOAD_PROPERTY_LIFECYCLE_ENABLED=true`.
The latter defaults to false. Existing read client/scope unchanged. Auth BE #48 registered the new workload client and merged into dev; the combined candidate must include that change. Verify real tokens and isolation in integration QA. This branch does not modify Auth or Gateway.

## Requests and responses

POST `/internal/rooms/{roomId}/occupy` with JSON UUID strings: `operationId`, `contractId`,
`propertyId`, `occupancyId`, `tenantUserId`, `holdId` (nullable). Rental obtains tenantUserId
from persisted TenantProfile.userId (Auth UUID), never the user request. Rental checks
contract/tenant/hold relation before creating the intent. Property compares the Auth UUID
with RoomHold.customerId and checks that the APPROVED hold belongs to the same room and
property and has `approvedAt < expiresAt` in Asia/Ho_Chi_Minh. Occupancy can start after
the approval deadline. AVAILABLE requires no active hold and null holdId. RESERVED requires
one APPROVED hold with matching identity. RESERVED_PENDING and OCCUPIED cannot be occupied.
A successful consume records CONSUMED, not CANCELLED, and does not fabricate a user actor
or financial resolution reference. Occupancy history links contract, hold, tenant and room.

POST `/internal/rooms/{roomId}/release` with UUID strings: `operationId`, `contractId`,
`propertyId`, `occupancyId`. Rental may issue this only after committed Finance Completion.
Property releases only the matching current OCCUPIED identity; no automatic release on timeout.

Both return HTTP 200 with `operationId`, `contractId`, `propertyId`, `roomId`, `occupancyId`,
`roomStatus` (OCCUPIED / AVAILABLE), `appliedAt` (UTC ISO instant). An identical operation
replay returns the original ACK, even after later state changes; it never reapplies the state.
Rental must not interpret an old ACK as the current state or use it to begin a new activation.
Changed payload or reused identity, stale release, inconsistent holds: 409; required UUID missing
or malformed: 400; room missing: 404; invalid token: 401; wrong client/scope: 403;
verification service unavailable: 503. Transient database/network failures are retried with
unchanged identities, not a new activation. No external calls in the Property transaction.

## Migration and release gates

V12 adds durable history and ACK ledger and expands the hold status constraint. V11 is reserved
for viewing notifications; integrate V11 before deploying V12 into any shared database.
Do not enable Flyway out-of-order or repair to bypass missing migrations. This branch's isolated
IT schema is never reused as the demo/main database. Existing OCCUPIED without identity fails
closed, never guesses contract linkage. Before rollout reconcile legacy active contracts/rooms
with the Rental team. Public catalog filters AVAILABLE; publication flag is intentionally retained.
Consumer UI must handle CONSUMED before full demo rollout. No automatic migration of historical
occupancy, no Auth registry, no live deployment in this candidate.
