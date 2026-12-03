# Admin UI

Browser console for operating the Governance service without curl or Swagger. It is a static React
application (`admin-ui/`) served by nginx; every call goes to the existing Governance REST API, which remains
the only enforcement point. There is no UI-specific backend state.

## What it covers
| Area | Page | API used |
|---|---|---|
| Overview | `/` | active configuration/bundle/approval rule, `policy-bundles/diagnostics`, exceptions expiring soon, open dead letters, last audit entries |
| Teams | `/teams`, `/teams/{teamId}` | `GET/PUT/DELETE /api/v1/admin/teams/{teamId}`, `/history`, `/usage`, `GET/PATCH /api/v1/admin/team-governance/{teamId}` and its `/prefixes`, `/quota-overrides`: authorised prefixes, allowed roles, source badge; usage per environment against the effective limit, with the time of the plan the figures come from; governance section (status, prefixes, quota overrides), every change sent with `If-Match` and a 412 answered by a reload |
| Approvals | `/approvals`, `/approvals/{approvalId}` | `GET /api/v1/approvals`, `/{id}`, `POST /{id}/decisions` (with an `Idempotency-Key`): pending cases by default, requirements with their votes, approve or reject per requirement |
| Requests | `/requests`, `/requests/{requestId}` | `GET /api/v2/requests/{id}`, its plan attempts and findings, `POST /{id}/cancel`, `GET /api/v2/requests`: open requests newest first, filters on status, team, environment and repository, older pages on demand; a request can also be opened by id |
| Shadow findings | `/shadow-findings` | `GET /api/v1/admin/shadow-findings` filtered by policy, team, environment; per-policy summary |
| Scoped exceptions | `/exceptions`, `/exceptions/{id}` | `GET/POST/DELETE /api/v1/admin/exceptions`, `GET /api/v1/admin/policies` (catalogue), `GET /api/v1/admin/audit?targetType=policy_exception`; scope fields (constraint, resource type, repositories, stages, operations, valid from) and stored status |
| Resource exemptions | `/resource-exemptions`, `/resource-exemptions/{id}` | `GET /api/v1/admin/resource-exemptions`, `POST /{id}/revoke` with `If-Match` and a reason |
| Policy configuration (governance rules) | `/policy-configurations`, `/new`, `/{id}` | `GET/POST /api/v1/admin/policy-configurations`, `/{id}/activate`, `/rollback`; the editor has an `enforcement` tab to put a policy in shadow mode |
| Policy bundles (Rego) | `/policy-bundles` | `GET/POST /api/v1/admin/policy-bundles`, `/{id}/activate`, `/rollback`, `/diagnostics` |
| Policy releases | `/releases` | `GET /api/v1/admin/policy-releases`, `/active`: the release this installation is expected to run, the revisions OPA has loaded, and whether they match |
| Approval rules | `/approval-rules` | `GET/POST /api/v1/admin/approval-configurations`, `/{id}/activate` |
| Audit and dead letters | `/audit` | `GET /api/v1/admin/audit`, `GET /api/v1/admin/dead-letters`, `POST /dead-letters/{id}/resolve` |

Deliberately absent: editing Rego in the browser (bundles are built and tested by `policies/build.sh` and
uploaded as artifacts), manifest submission, and editing the global
quota definitions or the policy parameters of a team (API only).

## Roles
Identity comes from the OIDC access token (claims `sub`, `roles`, `teams`, `environments`; claim names
configurable). The UI reads the roles only to shape the screens:

| Role | In the UI |
|---|---|
| `governance-auditor` | read everything; write controls hidden |
| `governance-admin` | read and write (admins are auditors too) |
| `governance-approver` | approvals and requests pages only |
| none of them | redirected to a "no governance role" page |

Voting is not a console role: Governance accepts a vote on a requirement only from a caller who holds one of that
requirement's eligible groups, so the admin role alone cannot approve. The Approve and Reject buttons appear only
in that case; otherwise the page says why.

A hidden button is not a security boundary: Governance checks the same roles on every request and the UI
surfaces its `403 FORBIDDEN` answer as-is.

## Policy catalogue
`GET /api/v1/admin/policies` relays the merged catalogue `data.governance.core.policy_catalog`: every bundle under
`policies/bundles/` declares the policies it can emit, and `core` concatenates them with a `bundle` field. The
exception form uses it to offer only **bypassable** policies: an exception on a `HARD_DENY` policy (such as
`RBAC_ADMIN_ROLE_FORBIDDEN`) or on an approval requirement would be accepted by the API but never apply.
`policies/tests/catalog_test.rego` fails when a rule emits an id missing from the catalogue.

## Sign-in
Authorization Code + PKCE (`oidc-client-ts`). Two subtleties worth knowing:

1. **Same-origin proxying.** nginx (or the Vite dev server) proxies `/api/**` to Governance and `/oidc/**` to the
   identity provider. The browser never talks cross-origin, so Governance needs no CORS configuration and
   `/internal/opa/**` is never exposed.
2. **Issuer host.** Governance validates `iss = http://mock-oidc:8080/default` in local compose, a host the
   browser cannot resolve. The proxy forces `Host: mock-oidc:8080` towards the mock provider (it derives the
   issuer from the Host header) and the UI addresses the endpoints through `/oidc/default/...` while keeping
   `issuer` set to the value Governance expects (`OIDC_ENDPOINT_BASE`). With a real identity provider leave
   `OIDC_ENDPOINT_BASE` empty: endpoints then come from discovery.

`DEV_TOKEN_LOGIN=true` adds a "paste a token" form (`deploy/scripts/token.sh admin-1`). Keep it off anywhere
that is not a local sandbox.

## Configuration
Runtime values are injected as `/env.js` by the container entrypoint (`admin-ui/nginx/40-env-js.sh`), so one
image serves every environment.

| Variable | Default (compose) | Meaning |
|---|---|---|
| `GOVERNANCE_URL` | `http://governance:8080` | upstream for `/api/` |
| `OIDC_UPSTREAM_URL` / `OIDC_UPSTREAM_HOST` | `http://mock-oidc:8080` / `mock-oidc:8080` | upstream and forced Host for `/oidc/` |
| `OIDC_ISSUER` | `http://mock-oidc:8080/default` | must equal Governance's `OAUTH2_ISSUER_URI` |
| `OIDC_CLIENT_ID`, `OIDC_SCOPE` | `admin-1`, `openid governance` | public client |
| `OIDC_ENDPOINT_BASE` | `/oidc/default` | empty = use discovery |
| `ROLES_CLAIM`, `ADMIN_ROLE`, `AUDITOR_ROLE`, `APPROVER_ROLE` | `roles`, `governance-admin`, `governance-auditor`, `governance-approver` | mirror `governance.security.*` |
| `DEV_TOKEN_LOGIN` | `true` locally, `false` in the image | paste-a-token login |
| `LOCAL_POLICY_ADMIN` | `true` locally, `false` in the Helm chart | bundle upload, activation and rollback controls; `false` when Governance runs in release mode (the page shows the pinned release read-only) |
| `ENV_JS_PATH` | `/usr/share/nginx/html/env.js` | where the entrypoint writes `env.js`; the Helm chart points it at an `emptyDir` so the root filesystem stays read-only |

## Development
```bash
cd admin-ui
pnpm install
pnpm dev            # http://localhost:3000, proxies /api -> :8080 and /oidc -> :18089 (compose)
pnpm test           # Vitest + Testing Library + MSW
pnpm lint && pnpm build
scripts/gen-api.sh  # regenerate src/api/schema.d.ts from a running Governance to spot drift in src/api/types.ts
```
The API types in `src/api/types.ts` are maintained by hand against the Java records (small surface, no build-time
dependency on a running service); `gen-api.sh` produces the generated counterpart for comparison.

## Troubleshooting
| Symptom | Likely cause | Check |
|---|---|---|
| Sign-in loops or "Sign-in failed" | `OIDC_ISSUER` does not match the `iss` the provider mints, or `/oidc/` proxy misses the Host header | `curl -H 'Host: mock-oidc:8080' http://localhost:3000/oidc/default/.well-known/openid-configuration` → `issuer` must equal `OIDC_ISSUER` |
| Signed in but every call is 401 | Governance validates a different issuer than the token's `iss` | compare `OAUTH2_ISSUER_URI` and the token payload shown in the account menu |
| "No governance role" page | token has no `governance-admin`/`governance-auditor`/`governance-approver` in the roles claim | `deploy/oidc/config.json` mappings; `ROLES_CLAIM` |
| Exception form shows a free-text policy field | catalogue endpoint returned 503 (OPA unreachable or no active bundle) | `/policy-bundles` diagnostics banner |
| Bundle activation reports "mismatch" then "rolled back" | OPA did not load the revision within 90 s | OPA logs; the bundle is marked FAILED with the reason |
