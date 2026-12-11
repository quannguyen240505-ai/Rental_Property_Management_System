# SOA-14A settlement foundation

Billing can read the committed outstanding balance of published invoices by contract for an authenticated OWNER. The internal preparation result carries the individual invoice IDs and balances. It remains `NOT_READY`, including when the recorded outstanding amount is zero. There is no public settlement route.

Given confirmed final outstanding, confirmed deductions and an eligible deposit obtained from their authoritative sources, the calculator derives the projected refund or additional collection in VND. The projection has no transfer or actual refund amount. The existing Billing ledger remains the source of applied invoice payments.

Deferred dependencies:

- Rental checkout currently writes its own settlement and ends the contract in the same transaction. A pre-checkout context must identify the contract and the authoritative cutoff, and expose eligible applied deposits with their evidence. A Payment receipt can prove receipt and verification. Rental owns its application to the contract.
- Final rent needs Rental's certified cutoff before using the existing RentCalculator. Final utility charges need Pricing and measured closing readings. The recorded Billing balance can exclude these charges.
- Settlement execution needs agreed ownership for OWNER deduction evidence, the once-only deposit application, refund confirmation and immutable history. An actual refund requires separate proof of disbursement. No deposit, invoice ledger, contract or room is changed by this foundation.
