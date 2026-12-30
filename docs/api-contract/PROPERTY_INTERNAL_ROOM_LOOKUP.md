# Property internal room lookup

`GET /internal/properties/{propertyId}/room-ids` directly on Property (not via Gateway).

* Client: `rental-property-lookup`; audience: exactly `property-service`; scope: `property.rooms.read`.
* Auth: OAuth2 client credentials, RS256 `at+jwt`, trusted issuer and JWKS, 30-second clock skew; maximum TTL 3600 seconds (default issuance 300 seconds). No User JWT, service-key or role-header fallback.
* `200` with JSON UUID array of all rooms for an existing property, regardless of state/publication. Existing property without rooms: `200 []`. Missing property: `404`. Malformed UUID: `400`.
* Missing/invalid bearer or disabled gate: `401`; valid workload JWT with wrong client or insufficient scope: `403`; JWKS retrieval unavailable: `503` when verification keys cannot be loaded. Other internal methods/paths denied.
* Enable only in isolated QA until rollout is approved. `WORKLOAD_PROPERTY_INTERNAL_ENABLED=false` by default. When enabled, configure `WORKLOAD_PROPERTY_ISSUER` and `WORKLOAD_PROPERTY_JWKS_URL` (HTTPS; HTTP only on loopback). Audience and caller identity are fixed by the contract.
* Decoder follows the Billing workload implementation on dev 317cc438, including bounded JWKS retrieval and cache. Existing MVC User JWT introspection is unchanged. No migration, scheduler, owner mapping or broker configuration is introduced.
* Rental's tenant response is a separate contract: `GET /internal/properties/{propertyId}/tenant-user-ids?asOf=YYYY-MM-DD` -> `{propertyId, asOf, tenantUserIds}`. Property outbound client is not included in this change.
* This path supersedes the proposed room-by-ID path in the workload handover section for the tenant recipient lookup use case. Do not change the existing user-facing contract-eligibility endpoint.

QA: `mvn -pl property-service -Dtest=PropertyRoomLookupSecurityTest,PropertyRoomLookupDisabledSecurityTest,PropertyRoomLookupServiceTest test` then full Property regression and MySQL IT. Security tests use real RSA signatures and loopback JWKS with a mocked room lookup; real Auth/Rental/Property E2E remains required.
