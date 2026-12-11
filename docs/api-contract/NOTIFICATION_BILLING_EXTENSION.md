# Billing → Notification: extension events (proposed contract)

Status: proposed structured consumer contract for review, mapped to Billing commit
`9686544`. Producer integration and OWNER recipient lookup still require confirmation.
Payload field names and legacy rejection rule aligned with Billing feedback on 2026-12-09. Deploy the structured producer and consumer together: old text-only extension events
are now rejected. Other event types retain their original title/message contract.

Reuse schemaVersion 1, exchange `rental.events.v1`, routing key
`notification.created.v1`, content type `application/json` (UTF-8).
One eventId describes one notification for one Auth user UUID. Keep the same ID
on retries and use a distinct ID for a different recipient or transition.

| eventType | Trigger (committed transaction) | Recipient | entityId |
|---|---|---|---|
| INVOICE_EXTENSION_REQUESTED | Request successfully becomes PENDING | OWNER responsible for the invoice, resolved by Billing | Invoice UUID |
| INVOICE_EXTENSION_RESOLVED | OWNER approves or rejects the PENDING request | TENANT Auth user UUID linked to the invoice | Invoice UUID |

Both types are categorized BILLING. The second event's Vietnamese title/message
must distinguish APPROVED from REJECTED. CLOSED_PAID is not REJECTED; no separate
notification for CLOSED_PAID until agreed. Never use a tenant profile UUID as the
recipient. Do not broadcast all owners or accept recipient IDs from untrusted
client input. Keep personal and financial details to the minimum needed.

## Transport

Topic exchange `rental.events.v1` and main queue `rental.notifications.v1` are durable.
The queue binds `notification.created.v1`. Dead-letter exchange
`rental.notifications.dlx.v1` binds queue `rental.notifications.dead.v1` with
`notification.dead.v1`. Content type `application/json`, UTF-8, maximum 16 KiB.
Use persistent messages. Consumer configuration: AUTO acknowledgment, prefetch 10,
default-requeue-rejected false, retry enabled, max-retries 2, initial interval 1s,
multiplier 2, max interval 5s. Runtime behavior still requires broker integration tests.

## Structured payload

Envelope: schemaVersion integer 1, eventId UUID, eventType string, occurredAt ISO-8601
Instant, recipientUserId Auth UUID, entityId invoice UUID, payload object; all required.

| Field | JSON type | Source and rule |
|---|---|---|
| extensionRequestId | UUID string | Extension.id, required |
| status | string | PENDING for REQUESTED; APPROVED or REJECTED for RESOLVED |
| originalDueDate | ISO date string or null | Required for REQUESTED and APPROVED; nullable only for REJECTED legacy invoices |
| dueDateBeforeRequest | ISO date string | Extension.dueDateBeforeRequest, required |
| requestedDueDate | ISO date string | Extension.requestedDueDate, required |
| effectiveDueDate | ISO date string | Invoice.getDueDate captured at transition, required |
| requestedAt | ISO-8601 Instant string | Extension.createdAt, required |
| resolvedAt | ISO-8601 Instant string or null | null for REQUESTED; Extension.reviewedAt for RESOLVED |

Dates must satisfy dueDateBeforeRequest < requestedDueDate and, when present, originalDueDate <= dueDateBeforeRequest. Only REJECTED legacy invoices may omit originalDueDate.
REQUESTED requires effectiveDueDate = dueDateBeforeRequest. APPROVED requires
requestedDueDate = effectiveDueDate. REJECTED uses Billing's actual effective due date;
rejecting does not itself extend the deadline. requestedAt <= occurredAt; resolvedAt,
when required, must lie between requestedAt and occurredAt inclusive. No CLOSED_PAID
resolution event. Consumer generates Vietnamese title/message from status and date;
optional legacy title/message strings for these two types are ignored. Do not send
free-text reason, reviewReason, credentials or personal details. For other event
types, title and message remain required, max 160 and 1000 trimmed characters.

The producer resolves the OWNER account for REQUESTED; this cannot be inferred from
reviewedBy (which is absent on PENDING). RESOLVED uses Extension.tenantUserId.
Capture all fields in the business transaction; do not query mutable invoice data
again during retries. Set occurredAt to the persisted transition time (createdAt or
reviewedAt), and do not publish a new event for an idempotent review replay.

Example for one request (example UUIDs only):

```json
{
  "schemaVersion": 1,
  "eventId": "751dd4e7-0384-4abe-8a46-222ba9d9464a",
  "eventType": "INVOICE_EXTENSION_REQUESTED",
  "occurredAt": "2026-12-05T09:00:00Z",
  "recipientUserId": "53eac8f2-41ef-4548-9862-019354f3a749",
  "entityId": "10994e36-5b5c-4da2-9c88-9a05a5ba9726",
  "payload": {
    "extensionRequestId": "49002f2b-0920-428d-9812-c383615c427e",
    "status": "PENDING",
    "originalDueDate": "2026-12-10",
    "dueDateBeforeRequest": "2026-12-10",
    "requestedDueDate": "2026-12-15",
    "effectiveDueDate": "2026-12-10",
    "requestedAt": "2026-12-05T09:00:00Z",
    "resolvedAt": null
  }
}
```

For APPROVED or REJECTED, reuse the invoice and extension IDs but use a new eventId,
recipientUserId = tenant Auth UUID, eventType = INVOICE_EXTENSION_RESOLVED and the
actual resolvedAt/occurredAt. Capture the effective due date at the review transaction.

Producer reliability: write a durable outbox record in the same transaction as
business state; relay after commit with publisher confirms and unroutable-message
handling, bounded retry/backoff and stable event ID. A broker outage must not
cause an already committed business operation to be repeated. Notification's
unique source_event_id protects consumer redelivery. Invalid messages are
rejected to DLQ; transient persistence errors propagate for listener retry.

Existing GET /api/notifications/me and PATCH /api/notifications/{id}/read and the
existing BILLING category remain unchanged. No new REST endpoints or schema
migration in this patch. Unit tests cover schema, consumer delegation, failure
propagation, recipient-scoped repository access and duplicate handling. Actual
RabbitMQ + MySQL tests, cross-account HTTP tests and producer integration remain
required; unit tests alone do not prove these runtime guarantees.


## Contract alignment notes (2026-12-09)

- JSON uses requestedAt and resolvedAt, not createdAt and reviewedAt. Old timestamp names are not supported.
- dueDateBeforeRequest and effectiveDueDate remain required for all transitions, including legacy rejection.
- Billing may supply title/message; extension text is generated by Notification.
- OWNER recipient mapping and service JWT authentication remain pending group approval. No producer integration or runtime QA is implied by this change.
