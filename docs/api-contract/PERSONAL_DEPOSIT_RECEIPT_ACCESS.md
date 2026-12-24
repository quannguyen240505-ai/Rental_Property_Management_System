# Personal deposit receipts after tenant promotion

GET `/api/deposit-receipts/me` permits authenticated CUSTOMER and TENANT. Ownership is the canonical UUID in `Authentication.getName()`, resolved by Payment's existing bearer introspection. The repository filters `deposit_receipts.customer_id` using that UUID. Query/header/body identity supplied by a client is not an ownership source. Role promotion does not require updating receipt rows or migrating their customer UUID.

The existing response includes the receipt details and `customerConfirmed`. There is no separate personal receipt-by-ID endpoint. `/api/deposit-receipts/{id}/history` remains OWNER audit access; collector reads, rental eligibility and contract top-up APIs keep their existing permissions. This change adds no new detail endpoint or audit access.

The existing FE personal receipt route and reconciliation component are reused for TENANT. TENANT sees receipt data and confirmation state, but no confirmation/handover/owner action. CUSTOMER's existing confirmation controls remain unchanged. A fresh valid TENANT session is required after role promotion; this change does not alter Auth token invalidation or login behavior.

## Current confirmation state machine (unchanged)

POST `/api/deposit-receipts/{id}/customer-confirm` still requires CUSTOMER at both HTTP and service boundaries. The service checks the authenticated UUID against receipt ownership, returns 404 for a foreign receipt, and locks/reloads the receipt by hold.

| Condition for CUSTOMER's own receipt | Existing behavior |
|---|---|
| Already has `customer_confirmed_at` | Idempotent success before method/status checks; no new write, even if the receipt has since been cancelled |
| New acknowledgement, BANK_TRANSFER | 409, no write |
| New acknowledgement, CANCELLED | 409, no write |
| New acknowledgement, CASH + REPORTED | Set confirmation timestamp, move to CUSTOMER_CONFIRMED, append one audit |
| New acknowledgement, CASH + CUSTOMER_CONFIRMED / OWNER_VERIFIED / RECONCILED / TRANSFERRED | Set confirmation timestamp and append audit; preserve current status |
| TENANT, including own or previously confirmed receipt | 403 before receipt lookup; no mutation or confirmation replay permission |

Reading `/me` does not validate current hold eligibility or change receipt, confirmation, audit, hold locks or cash handover state. Historical receipts remain readable in every stored receipt status. Actual SQL read invariance and foreign-customer isolation are covered on a fresh isolated MySQL schema.

## Policy proposal for Quan (not implemented)

Keep TENANT read-only for these historical receipts and keep CUSTOMER-only confirmation until an explicit policy is agreed. Clarify whether a late customer acknowledgement after OWNER_VERIFIED, RECONCILED or TRANSFERRED remains valid. A stricter policy could allow new confirmation only for CASH + REPORTED while retaining exact, non-mutating replay of an existing acknowledgement. If late acknowledgements must remain possible, define them explicitly as customer audit acknowledgement with no amount, owner-verification, handover, settlement or balance change. Decide separately whether a promoted TENANT may ever make such an acknowledgement; this follow-up grants no such permission.

No migration, Auth logic, default flag, Finance V5 or payment-provider behavior changes are part of this follow-up. Component tests simulate the same authenticated UUID changing role; they do not claim a live Auth promotion or browser E2E acceptance.
