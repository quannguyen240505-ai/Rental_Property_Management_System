# Billing settlement and deposit refund notifications (v1)

Contract agreed with Billing on 2026-12-14. Consumer implementation only.

| Event | Committed trigger | Producer | Recipient | entityId | Category |
|---|---|---|---|---|---|
| SETTLEMENT_COMPLETED | Financial obligations completed and durable Finance Completion ACK received from Rental | Billing | Contract tenant Auth UUID | settlementId | BILLING |
| DEPOSIT_REFUNDED | Payment confirms actual verified disbursement with evidence and Billing records success | Billing | Contract tenant Auth UUID | settlementId | BILLING |

Neither event is a command. Do not emit for projected amounts, pending refunds,
checkout handover alone, or a failed or missing Finance Completion ACK. Billing
owns publication through its transactional outbox. Rental, Property and Payment
must not publish duplicate notifications for these transitions.

Reuse schemaVersion 1, exchange `rental.events.v1`, routing key
`notification.created.v1`, content type `application/json` (UTF-8), max 16 KiB.

```json
{
  "schemaVersion": 1,
  "eventId": "751dd4e7-0384-4abe-8a46-222ba9d9464a",
  "eventType": "SETTLEMENT_COMPLETED",
  "occurredAt": "2026-12-14T03:00:00Z",
  "recipientUserId": "53eac8f2-41ef-4548-9862-019354f3a749",
  "entityId": "10994e36-5b5c-4da2-9c88-9a05a5ba9726",
  "payload": {"title": "Settlement completed", "message": "Your settlement is complete."}
}
```

`DEPOSIT_REFUNDED` uses the same shape with the verified refund notification text
and a distinct eventId. All envelope fields are required, including settlement
UUID in entityId. title/message are nonblank and limited to 160/1000 characters
respectively after trimming. No extension-specific fields are required. No bank
account details, credentials, evidence files or unnecessary personal data.

Producer persists eventId, recipient, settlementId, occurredAt and payload with
the authoritative committed transition/outbox. One stable eventId per recipient
and logical notification; retries reuse identical ID and payload. Distinct events
for the same settlement have distinct IDs. Use trusted private broker access.

Consumer validates v1 and maps both events to BILLING. Existing unique
source_event_id and transactional delivery suppress replay; persistence failure
propagates for bounded listener retry; invalid messages are rejected to DLQ.
The consumer does not verify financial completion, disbursement or tenant role
itself: authoritative validation and recipient resolution belong to the producer.
No change to Notification REST APIs, database schema, topology or existing events.

Deploy the updated consumer before enabling new producer events. Actual Billing
outbox publication, RabbitMQ/MySQL integration and cross-service acceptance remain
pending. Unit tests with real JSON parsing and mocked repository are not broker or
MySQL runtime proof.
