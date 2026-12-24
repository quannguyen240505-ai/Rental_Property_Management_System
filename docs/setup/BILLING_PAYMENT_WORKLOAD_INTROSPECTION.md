# Billing and Payment introspection rollout

Both services default to `LEGACY`, which sends only `X-Service-Key` from `AUTH_INTERNAL_SERVICE_KEY`.
Set `BILLING_AUTH_INTROSPECTION_MODE=TRANSITION` or `PAYMENT_AUTH_INTROSPECTION_MODE=TRANSITION`
after Auth QA or the target Auth deployment accepts workload introspection in its own `TRANSITION` mode.

| Service | Auth client | Client secret setting | Token endpoint |
| --- | --- | --- | --- |
| Billing | `billing-introspection` | `WORKLOAD_BILLING_INTROSPECTION_CLIENT_SECRET` | `/oauth2/token` at `AUTH_BASE_URL` |
| Payment | `payment-introspection` | `WORKLOAD_PAYMENT_INTROSPECTION_CLIENT_SECRET` | `WORKLOAD_PAYMENT_TOKEN_URL` |

Both request audience `auth-service` and scope `auth.tokens.introspect`. In caller `TRANSITION`, the
workload token goes in `Authorization` and the user's token remains in the JSON body of
`POST /internal/auth/introspect`. Only the selected credential is sent. The legacy key is optional
in this mode. Auth `401` invalidates the rejected cached workload token for the next request.
Other failures deny the current request without a legacy retry. Workload endpoints require HTTPS
except for loopback HTTP used in QA. See [Auth workload contract](../api-contract/WORKLOAD_AUTHENTICATION.md).
