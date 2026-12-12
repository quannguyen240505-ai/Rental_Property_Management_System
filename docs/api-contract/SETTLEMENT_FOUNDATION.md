# SOA-14A settlement foundation

Billing can read the committed outstanding balance of published invoices by contract for an authenticated OWNER. The internal preparation result carries the individual invoice IDs and balances. It remains `NOT_READY`, including when the recorded outstanding amount is zero. There is no public settlement route.

Given confirmed final outstanding, confirmed deductions and an eligible deposit obtained from their authoritative sources, the calculator derives the projected refund or additional collection in VND. The projection has no transfer or actual refund amount. The existing Billing ledger remains the source of applied invoice payments.

Deferred dependencies:

- Rental checkout records handover date and whether the room was used that day. It preserves ACTIVE and leaves finance columns null. Billing uses Rental’s certified cutoff. Settlement still needs an authoritative contract-level balance of eligible applied deposits with evidence. Payment proves receipt and verification. Rental owns application to the contract.
- Internal rental-period drafts use certified occupancy, contract rent and the Property policy in effect at period start. Explicit applicable fee codes use certified person-days or billable room-days as a fraction of the full rental period. The snapshot records the policy and exact calculation basis. Drafts remain internal and non-issuable pending measured utility readings tied to both rental-period boundaries. The recorded outstanding balance can exclude final charges.
- Settlement execution needs agreed ownership for OWNER deduction evidence, the once-only deposit application, refund confirmation and immutable history. An actual refund requires separate proof of disbursement. No deposit, invoice ledger, contract or room is changed by this foundation.
