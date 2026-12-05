# Billing → Notification: extension events (proposed contract)

Status: consumer-side implementation for review; producers not yet integrated.
Confirm exact names, recipient resolution and outcome semantics with Billing owner before publishing.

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
    "title": "Yêu cầu gia hạn hóa đơn",
    "message": "Bạn có một yêu cầu gia hạn hóa đơn cần xử lý."
  }
}
```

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
