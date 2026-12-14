# Viewing notification v1

Property is the sole producer of VIEWING_REQUESTED, VIEWING_CONFIRMED,
VIEWING_CANCELLED, VIEWING_COMPLETED and VIEWING_NO_SHOW. Category PROPERTY;
entityId is the viewing UUID. All existing event schemas, topology, and
consumer deduplication remain unchanged.

| Transition | Recipients |
| --- | --- |
| REQUESTED | Assigned STAFF and active OWNER |
| CONFIRMED | Viewing customer |
| CANCELLED | Currently assigned STAFF and active OWNER |
| COMPLETED / NO_SHOW | Viewing customer |

No customer contact information or result notes are included. Times are
formatted dd/MM/yyyy HH:mm in Vietnam local time. Customer cancellation uses
existing authorization and transaction; it does not notify the actor twice.

Each accepted transition writes outbox intent atomically. The existing worker
resolves OWNER outside that transaction, freezes the body, and publishes with
confirmation, lease fencing and bounded retry. Event ID is stable per viewing,
type and recipient. Notification retains eventType and entityId as nullable
metadata for owner-scoped GET/PATCH responses. Legacy rows remain readable;
there is no historical backfill or text-based link inference. Frontend must
check role and use existing authorized viewing APIs.

V11 is unchanged. Notification local schema update adds only nullable
metadata fields (event_type and entity_id); production deployments need a
reviewed versioned migration. Existing opt-in settings are unchanged.
No merge until combined V11/V12 and cross-service integration are verified.
