# Pricing Policy Change Notification

Status: Proposed integration contract.

## Event

- schemaVersion: 1
- eventType: PRICING_POLICY_CHANGED
- category: PROPERTY
- eventId: stable UUID per pricing policy and recipient
- recipientUserId: tenant Auth user UUID
- entityId: new pricing policy UUID
- occurredAt: original pricing change timestamp in UTC
- payload.title: required, maximum 160 characters
- payload.message: required, maximum 1000 characters

## RabbitMQ

- Exchange: rental.events.v1
- Routing key: notification.created.v1
- Queue: rental.notifications.v1
- DLQ: rental.notifications.dead.v1

## Delivery requirements

- Publish only after the pricing transaction commits.
- Resolve recipients using authorized Rental Service data.
- Persist stable recipient event IDs before publication.
- Retries must reuse the original event ID and payload.
- Do not notify tenants outside the affected property.
- Do not publish duplicate events for idempotent requests.
- Existing issued invoices must remain unchanged.

## Verification

Notification consumer unit tests: 33/33 PASS.
Publisher, recipient resolution and RabbitMQ E2E remain pending.
