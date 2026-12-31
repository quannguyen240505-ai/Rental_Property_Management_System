# Occupancy List API (`GET /api/contracts/{contractId}/occupancy`)

Added on `fix/sang/rental-finalization` (Rental Finalization Phase 3) to support FE Occupancy management reload consistency.

- **Method & Path:** `GET /api/contracts/{contractId}/occupancy`
- **Auth:** `ROLE_OWNER` or `ROLE_STAFF` + Property ownership/access check via `RentalContractAccessService.requireContractAccess(contract)`.
  - Missing/invalid token → `401 Unauthorized`
  - Unauthorized role or cross-owner → `403 Forbidden`
  - Contract not found → `404 Not Found`
- **Response (`200 OK`):** JSON array of `OccupancyResponse` ordered ascending by `occupiedFrom`:

```json
[
  {
    "occupantId": "11111111-1111-1111-1111-111111111111",
    "primary": true,
    "occupiedFrom": "2026-12-01",
    "occupiedToExclusive": null,
    "intervalId": "22222222-2222-2222-2222-222222222222"
  }
]
```

## Existing Endpoints Wired in FE (`contract-detail`)

- `POST /api/contracts/{contractId}/applicable-fees/preview`
- `POST /api/contracts/{contractId}/applicable-fees/confirm`
- `GET /api/contracts/{contractId}/occupancy`
- `POST /api/contracts/{contractId}/occupancy`
- `PATCH /api/contracts/{contractId}/occupancy/{intervalId}/close`
- `GET /api/contracts/{contractId}/billing-periods`
- `POST /api/contracts/{contractId}/billing-context/{periodNumber}/certify`
