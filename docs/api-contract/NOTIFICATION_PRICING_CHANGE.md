# Pricing Policy Change Notification

Status: Property and Notification implementation candidate. Publication-time Rental extension and final acceptance are pending.

## Event

- schemaVersion: 1
- eventType: PRICING_POLICY_CHANGED
- category: PROPERTY
- eventId: stable UUID per pricing policy and recipient
- recipientUserId: tenant Auth user UUID
- entityId: new pricing policy UUID
- occurredAt: original first publication or pricing change timestamp in UTC
- payload.title: required, maximum 160 characters
- payload.message: required, maximum 1000 characters; states the effective date, with optional reason for initial publication

## RabbitMQ

- Exchange: rental.events.v1
- Routing key: notification.created.v1
- Queue: rental.notifications.v1
- DLQ: rental.notifications.dead.v1

## Delivery requirements

- Publish only after the pricing transaction commits.
- Resolve distinct primary tenant Auth user IDs using the original publication instant and the affected property, via the authorized Rental lookup. Exclude future, ended, cancelled and handed-over contracts. See `PROPERTY_PRICING_RECIPIENT_LOOKUP.md`.
- Persist stable recipient event IDs before publication.
- Retries must reuse the original event ID and payload.
- Do not notify tenants outside the affected property.
- A first publication can produce notifications for current tenants; an empty successful lookup produces zero deliveries. Exact retries and description-only changes do not enqueue. Do not create duplicate events on replay.
- Existing issued invoices must remain unchanged.

## Verification

The existing unit/HTTP and MySQL tests exercise schema, validation, publication timestamp, snapshot/retry, and deduplication. Final live Auth/Rental lookup, RabbitMQ consumer persistence, and frontend acceptance require the combined checkpoint and isolated runtime QA.
