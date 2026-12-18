# DPoP Phase 0 findings

Org: Developer Edition, My Domain, API v68.0, ES256 on P-256. Updated as experiments finish. "Open" means not yet tested.

## Client credentials (confirmed, 2026-12-01)

| Question | Result |
|---|---|
| Nonce challenge on token endpoint | Proof without nonce gets `400 {"error":"use_dpop_nonce"}` plus a `DPoP-Nonce` header (43 chars). Retry with the nonce gets 200. |
| Token response | `token_type: DPoP`. Fields: `access_token, signature, scope, instance_url, id, token_type, issued_at`. No `refresh_token`, no `ui_sid`, no `expires_in`. |
| ES256 on P-256 accepted | Yes. |
| `login.salesforce.com` | `400 invalid_grant: request not supported on this domain`. Client credentials needs My Domain. |

## Resource endpoints (confirmed)

| Question | Result |
|---|---|
| Does a token-endpoint nonce work on REST? | Yes. |
| Missing nonce on REST | `401 INVALID_AUTH_HEADER`, `WWW-Authenticate: Token`, no `DPoP-Nonce` header. |
| Bogus nonce on REST | Same as missing: `401 INVALID_AUTH_HEADER`, no `DPoP-Nonce`. |
| Do REST responses (200 or 401) ever carry `DPoP-Nonce`? | No, in every response seen. A client cannot learn a new nonce from a REST response. |
| Single use? | No. Same nonce: 3 sequential and 10 parallel requests all 200. |
| Fresh nonce from the token endpoint | Probe (client credentials request with a no-nonce proof) returns 400 plus a nonce without issuing a token. The nonce was identical to one obtained about 16 s earlier, so it looks shared or time-windowed, not per-request. Both the fresh and the older value worked on REST. |
| Endpoints working with DPoP + `ath` + nonce | `/limits`, `/query`, `/sobjects`, `sobjects/Account/describe`, `/recent`, `/search`, `chatter/users/me`, `connect/communities`, `tooling/query`, `apexrest/<path>`. |
| Inconclusive | `composite/sobjects` (my request was malformed: 400 `REQUIRED_FIELD_MISSING`, so auth passed but the call was not exercised) and `limits/recentlyViewed` (404, bad path). |

## Negative cases and userinfo (confirmed, 2026-12-01)

Each case used an otherwise valid proof (valid nonce, `ath`), which was shown to return 200 in the same run.

| Case | Result |
|---|---|
| `Bearer` scheme with a DPoP-bound token | `401 INVALID_SESSION_ID` ("Session expired or invalid"). Looks exactly like an expired session. |
| `DPoP` scheme, no `DPoP` header | `401 INVALID_AUTH_HEADER`, message `INVALID_JWT_FORMAT` (a different message from the cases below). |
| Proof signed by a different key | `401 INVALID_AUTH_HEADER` |
| Missing `ath` / wrong `ath` | `401 INVALID_AUTH_HEADER` |
| Wrong `htm` / wrong `htu` | `401 INVALID_AUTH_HEADER` |
| `iat` 10 min in the past / 10 min ahead | `401 INVALID_AUTH_HEADER` (tolerance is somewhere under 10 min; see `skew`) |
| Same proof (same `jti`) sent twice | First 200, second `401 INVALID_AUTH_HEADER`. **`jti` replay is enforced on resource endpoints.** |
| Userinfo | `GET` and `POST /services/oauth2/userinfo` both 200 with a DPoP token. (Login host and instance host were the same My Domain host here.) |

Consequences: every proof defect, and a missing or bad nonce, returns the identical `INVALID_AUTH_HEADER`, so a client cannot tell which was wrong from the response. Any retry, including after a transport failure, needs a **new proof with a new `jti`**. A Bearer call with a bound token looks like an expired session, so code that refreshes on `INVALID_SESSION_ID` (as the quickstart does) would loop on a refresh instead of fixing the real cause.

## Clock skew and nonce age (confirmed, 2026-12-01)

| `iat` offset from now | Result on REST |
|---|---|
| 0, ±30 s, ±60 s, ±120 s | 200 |
| +300 s (future) | 200 |
| -300 s (past) | `401 INVALID_AUTH_HEADER` |
| ±600 s | `401 INVALID_AUTH_HEADER` |

The window is asymmetric: a proof up to 2 minutes old is accepted, 5 minutes old is not (limit somewhere between), and a proof 5 minutes in the future is accepted but 10 minutes is not. Practical rule: build every proof at send time with `iat = now`, and keep the host clock within about a minute of real time.

A token-endpoint nonce was still accepted on REST after 10 minutes (replayed at 0, 10, 30, 60, 120, 300 and 600 s), which is consistent with the documented 24 hours. The expiry itself has not been observed.

## Authorization code (confirmed, 2026-12-01)

| Case | Result |
|---|---|
| Authorize request without `dpop_jkt` (app requires DPoP, PKCE on) | Rejected at the authorize step with redirect `error=invalid_request`, description "missing required dpop_jkt for code binding". The key must exist before the redirect. |
| `dpop_jkt` + PKCE, then code exchange with **no** `DPoP` header | `400 invalid_request`, "app requires proof of possession". No nonce challenge and no `DPoP-Nonce` header; a distinct error from the nonce flow. |
| `dpop_jkt` + PKCE + client secret, code exchange with proof | First try `400 use_dpop_nonce` plus `DPoP-Nonce`; retry with the nonce gets `200`, `token_type: DPoP`, **`refresh_token` present**, scope `refresh_token api`. Fields: `access_token, refresh_token, signature, scope, instance_url, id, token_type, issued_at`. No `ui_sid`, no `expires_in`. |
| User token (authorization code) on REST | Identical to the client-credentials token: the nonce from the code exchange works on REST; missing or bogus nonce gives `401 INVALID_AUTH_HEADER`; reuse and 10 parallel requests all 200; same ten endpoints work (apexrest, tooling, connect, chatter, query, search, sobjects, describe, recent, limits). `userinfo` GET and POST both 200. |

So the full flow is: create key, compute thumbprint, authorize with `dpop_jkt` and PKCE, then token request with a proof, handle the nonce challenge, retry. PKCE and DPoP work together.

## Refresh (confirmed, 2026-12-01; RTR enabled and PKCE required on the app)

| Case | Result |
|---|---|
| Refresh signed with a **different key** | First try `400 use_dpop_nonce` (see note below), retry with that key's nonce: `400 invalid_dpop_proof`, "dpop thumbprint invalid for token". A clear, distinct error. It did **not** revoke the real token: the correct refresh still worked afterwards. |
| Refresh with **no proof** | `400 invalid_request`, "app requires proof of possession" (no nonce header). |
| Refresh with a **bogus nonce** | `400 use_dpop_nonce` plus a new `DPoP-Nonce`. |
| Correct refresh | `200`, `token_type: DPoP`, **new refresh token (rotated: true)**, new access token. No `ui_sid`, no `expires_in`. The first refresh and a second refresh straight after behaved the same. |
| Replay of the **old** refresh token about 0.2 s after rotation | **`200`, a new token was issued.** Rotation did not reject it immediately. Likely a short grace window; its length and what happens after it are unknown (see `rtr`). |

**Nonces are per key (confirmed with `noncekey`).** Two different keys asking the same token endpoint get different nonces; the same key asking twice gets the same nonce. This also explains why the wrong-key refresh, sent with the real key's nonce, got `use_dpop_nonce`. The nonce store must be keyed by (host, key thumbprint), not host alone.

**Refresh token rotation, grace window (`rtr`):** after rotating rt0 to rt1, the old token rt0 was accepted again at about 0.2 s, 3 s and 10 s (each time a new token was issued), and refused at about 30 s with `400 invalid_grant`, "expired access/refresh token". So there is a grace window of roughly 10 to 30 s. After the refused replay, refreshing with rt1 (the token we thought was current) also failed with the same `invalid_grant`. **Reuse detection (confirmed with `rtr2`):** with no replays inside the grace window, rotating rt0 to rt1, waiting 45 s and replaying rt0 once gave `400 invalid_grant`, and rt1 then also failed with `invalid_grant`. So **replaying a rotated-out refresh token after the grace window revokes the whole token family, including the current token, and the user must re-authorize.** The error text, "expired access/refresh token", is the same for expired and revoked, so a client cannot tell reuse detection from expiry. (One run; repeat before relying on the exact grace length of roughly 10 to 30 s.)

## Revocation (partly confirmed, 2026-12-01)

`POST /services/oauth2/revoke` with the refresh token and a DPoP proof (the saved token nonce included): `200`, empty body. **Revoke without a proof** (what `SalesforceOAuth2Client.revokeToken` sends today, with no client id, secret or `DPoP` header): `400`, form-encoded body `error=invalid_token&error_description=this token is invalid, unknown, or malformed`. The token was **not** revoked: the old access token still returned 200 on REST straight afterwards. The error text blames the token, not the missing proof, so it is misleading. Consequence: with a DPoP-bound token, the existing `revokeToken` (and the quickstart's logout, which logs and ignores the failure) leaves the session alive. Revocation needs the proof, and likely the nonce.

**Access token after a successful revoke (confirmed):** revoking the refresh token with a proof (`200`) kills the access token too. A REST call with it afterwards returns `401 INVALID_AUTH_HEADER` (not `INVALID_SESSION_ID`), so a revoked token is indistinguishable from any bad DPoP request. Not tested: whether revoke needs the nonce (our proof carried one).

## Design consequences (spike complete for client credentials, authorization code, refresh, revoke)

1. **Key per authorized client, created before the redirect.** The authorization request needs its thumbprint (`dpop_jkt`); the same key signs every later proof and must be kept for the life of the refresh token. A wrong key is rejected cleanly (`invalid_dpop_proof` at the token endpoint) without revoking the token.
2. **Nonce store keyed by (host, key thumbprint).** Nonces are per key, reusable, and valid about 24 hours. They come only from the token endpoint (a 400 `use_dpop_nonce` response, including from a deliberate no-nonce probe); REST responses never carry one.
3. **Retry rules.** Token, refresh and revoke: on `use_dpop_nonce`, read `DPoP-Nonce` and retry once. REST: a bad nonce looks like any other proof defect (`401 INVALID_AUTH_HEADER`), so on that error probe the token endpoint for the current nonce and retry once with a new proof, then fail. Every attempt, including transport retries, needs a new `jti` (replay is rejected) and `iat = now` (accepted window about -2 min to +5 min).
4. **Fail closed.** Never send Bearer when DPoP is configured. A Bearer call with a bound token returns `INVALID_SESSION_ID`, which looks like an expired session and would send a refresh-on-401 loop the wrong way.
5. **Errors are mostly opaque on REST,** but distinct at the token endpoint: `use_dpop_nonce`, `invalid_dpop_proof` (wrong key), `invalid_request` "app requires proof of possession" (no proof), `invalid_grant` (expired, revoked or reused refresh token).
6. **Refresh token rotation.** Persist the new refresh token before using it and serialize refreshes per (registration, principal). An old token still works for roughly 10 to 30 s, then replaying it revokes the whole family: the user must re-authorize. Treat any `invalid_grant` on refresh as re-authorization.
7. **Revocation needs a proof.** The current `revokeToken` (no proof) fails with a misleading `invalid_token` and leaves the session alive. A successful revoke also kills the access token.
8. **My Domain required.** `login.salesforce.com` and `test.salesforce.com` are documented as unsupported for DPoP; client credentials failed there. The default gateways in `SalesforceServiceProvider` cannot be used for DPoP.
9. **No `expires_in`.** Token expiry has to be learned from a 401 or from `issued_at` plus org settings.
10. **Canvas stays Bearer-only** (agreed scope). Username-password, user-agent and hybrid user-agent flows are unsupported by Salesforce.
11. **Persistence stays with the implementer** (agreed): the library surfaces keys, nonce state, rotated refresh tokens and bindings through SPI interfaces and callbacks.

## From the Salesforce documentation (read from PDFs of the Help pages, 2026-12-01)

Sources: "OAuth 2.0 DPoP Guide", "OAuth 2.0 DPoP Supported Flows and Endpoints", and the release note "Protect Your Data with the OAuth 2.0 Demonstrating Proof-of-Possession (DPoP) Extension". Statements below are the docs' claims, not yet verified by the spike unless marked.

- **Availability:** rolling from 5 Oct 2026. External client apps (Professional and up, Developer) and connected apps (Group, Essentials and up). Setting: "Require DPoP (Demonstrating Proof of Possession)".
- **Supported flows:** client credentials, device, headless (login, registration, passwordless, guest), hybrid web-server, hybrid refresh token, JWT bearer, refresh token, SAML bearer, token exchange, web-server. **Not supported:** username-password, user-agent, hybrid user-agent.
- **Supported endpoints:** Apex REST and SOAP, Bulk API 2.0 and Bulk, Composite, Connect REST, Metadata, REST, SOAP, SCIM, Tooling. Docs say DPoP is supported for **My Domain and Experience Cloud sites**, so the default `login.salesforce.com` / `test.salesforce.com` gateways in `SalesforceServiceProvider` are likely unusable for DPoP (client credentials already failed there; authorization code on a gateway URL is untested).
- **Authorization code:** the authorization request **must** include `dpop_jkt`, the RFC 7638 thumbprint (EC members `crv, kty, x, y`), so the code is bound to the key. The code exchange needs a proof plus nonce. PKCE is not mentioned.
- **Nonce:** "random value", valid **24 hours**. Token and refresh requests with an expired nonce get `use_dpop_nonce` and a new nonce. Resource requests "must include a valid nonce", but the docs describe no stale-nonce response and no `DPoP-Nonce` on REST (matches what we saw: bare `401 INVALID_AUTH_HEADER`).
- **Proof:** header `alg, jwk, typ=dpop+jwt` (example ES256, P-256); payload `jti, htm, htu, iat`, plus `nonce`, plus `ath` on resource requests. Every proof must be unique (new `jti`).
- **Refresh:** refresh tokens are DPoP-bound; each refresh needs a fresh proof with a valid nonce. Rotation not described.
- **Userinfo:** the guide's resource example is `POST /services/oauth2/userinfo`.
- **Token response example:** no `expires_in`, consistent with our result.
- **Not covered by the docs:** `iat` tolerance, `jti` replay handling, refresh rotation, `ui_sid`, revocation, Canvas, wrong-key behavior. The spike must answer these.

## Why this matters: Salesforce security change (knowledge article 005466577, published 14 Nov 2026)

- From **30 Mar 2027** Salesforce blocks *new installs in other orgs* of any connected app or external client app that does not have all three controls **enabled and locked**: Refresh Token Rotation (RTR), PKCE, and at least one proof-of-possession control (refresh token IP allowlist **or** DPoP). Existing connections keep working. No extensions. Salesforce turns none of them on for you. Once locked a control cannot be disabled.
- DPoP is the recommended PoP control for server-to-server apps, apps without a stable egress IP, and apps that do not use the refresh token flow. Client credentials has no refresh token, so DPoP is its only PoP option.
- **PKCE and DPoP are expected to be on together**, so the realistic authorization-code configuration is PKCE + `dpop_jkt` + RTR. Test that combination, not DPoP alone.
- **RTR affects this library independently of DPoP:** every refresh returns a new refresh token that must be saved. The native `refreshAccess` returns it in `AccessGrant`, but callers must store it. The quickstart's native flow keeps the *old* refresh token after a refresh (`SpringSalesforceController.call`), which breaks under RTR. Spring Security's refresh provider does store a rotated token.
- Test-org note: do **not** lock controls on the spike's External Client App unless you intend to keep them on permanently.

## M5 probes with made-up tokens (2026-12-17, no session)

`java docs/dpop/spike/Spike.java m5probe` sent a made-up `refresh_token` and a made-up `code` (a random string, not shaped like a real token) to the My Domain and `login.salesforce.com` token endpoints, with and without a client secret, with no proof, with a proof without a nonce and with a proof carrying a valid nonce.

| Case | Result |
|---|---|
| Every combination above (8 on the two hosts, 4 baselines) | `400 {"error":"unknown_error","error_description":"retry your request"}`, no `DPoP-Nonce` header |
| Control, same run: `client_credentials` with a proof without a nonce | `400 use_dpop_nonce`, as before |

What it tells us:

- A random string is not accepted as a stand-in credential: Salesforce does not get as far as the proof, the nonce, the client authentication or the grant. The answer is the same for every variable, so the run says nothing about public clients, the gateway hosts, or whether a nonce can be learned this way.
- The nonce probe therefore stays a `client_credentials` request. That needs the app to allow the grant; the fallback (the nonce in the `use_dpop_nonce` answer to the first signed token request) is unchanged.
- Still open, and worth one run with a **well-formed but invalid** token (a real refresh token with its last characters altered, so the request reaches the grant check): whether the probe can use it, whether a public client is accepted, and what the gateway hosts answer. That needs a real refresh token, so it goes with the session experiments.

## M5 probes with a live session (2026-12-18)

`java docs/dpop/spike/Spike.java auth jkt`, then `m5live altered concurrent`, `m5live gateway`, `m5live revoke`.

| Experiment | Result |
|---|---|
| Real refresh token with its last character changed, My Domain and `login.salesforce.com`, with and without a secret, proof with and without a valid nonce (8 requests) | Always `400 unknown_error`, no `DPoP-Nonce`. Salesforce looks the token up before it looks at anything else, so an altered token cannot stand in for a credential. The nonce probe stays `client_credentials`, and public-client behaviour cannot be tested this way. |
| Four parallel refreshes of one refresh token, each with its own proof and the same valid nonce | One `200` with a new refresh token (it works), three `400 {"error":"concurrent_request"}`. Salesforce serializes them; the loser is not `invalid_grant`. In-process the coordinator and the Spring refresh client already serialize per token. Across processes the loser sees an `HttpClientErrorException` or `OAuth2AuthorizationException` for `concurrent_request`, which means retry later, not log in again. |
| REAL refresh on `login.salesforce.com` (gateway) with a proof | Works: `400 use_dpop_nonce`, then `200`, `token_type` DPoP. Only `client_credentials` needs My Domain. No gateway guard is needed for refresh; the code exchange on the gateway host was not run separately. |
| Revoke with a proof carrying a wrong or no nonce | `400` with a form-encoded body: `error=use_dpop_nonce&error_description=...`. The token is not revoked (REST still `200`). Revoke needs the nonce; the library's interceptor matches the text `use_dpop_nonce`, so the form-encoded body works. |

## Experiment 6: a Bearer grant after "Require DPoP" is switched on (2026-12-18)

A throwaway app (never the spike or quickstart app). Bearer login with no proof (`auth noproof`): `token_type` Bearer, refresh token issued. Then "Require DPoP" switched on, and `m5migrate`:

| Request | Result |
|---|---|
| REST with the old Bearer access token | `401 INVALID_SESSION_ID` (immediately; looks like an expired session) |
| Refresh with the old Bearer refresh token, no proof | `400 invalid_request`, "app requires proof of possession" |
| Refresh with the same token and a DPoP proof from a new key | `400 invalid_request`, "cannot bind an already unbound refresh token" |

So existing Bearer grants stop working at once and cannot be converted: the only way forward is a new login with `dpop_jkt` and a key. Migration is a forced re-login. The library recognises the second answer and reports it as `DPoPReauthorizationRequiredException` ("the stored grant predates DPoP") in the native coordinator, and forgets the key in the Spring refresh client.

## Dot segments in a request path (2026-12-18)

`m5dots`, with a DPoP client credentials token. The Java HTTP client sends the path as written (checked against a local server), so any resolving is Salesforce's.

| Path sent (GET, signed with the raw or the resolved path as `htu`) | Result |
|---|---|
| `/services/data/v68.0/limits` (control) | `200` |
| `/services/data/v68.0/sobjects/../limits` | `200`, the limits body: Salesforce resolves `..` |
| `/services/data/v68.0/./limits` | `200` |
| `/services/data/v68.0/sobjects/%2e%2e/limits` | `200`: it resolves the encoded form too |

Either `htu` form was accepted. What `QueryTemplate.nextPage` emits for a caller's value: `..` and `.` unchanged (so Salesforce resolves them); `%2e%2e` double-encoded to `%252e%252e`; `//evil.example/x` and `/@evil.example/x` become paths on the configured host. So a caller-supplied `nextPage` value can reach any GET path on the same instance with the caller's own token, but never another host.

## Open

Not blocking M1; worth settling during M1 to M4:

- The 24-hour nonce lifetime and what an expired nonce returns on REST (replay a saved nonce with a fresh token about a day later).
- Whether a nonce probe at the token endpoint can use a bogus `refresh_token` or `code`, so the probe never touches a real credential (client credentials probing works; the code and refresh variants are untested).
- Authorization code on a `login.salesforce.com` / `test.salesforce.com` gateway URL (expected to fail).
- Code exchange and refresh as a public client (no client secret); the app allows it.
- Repeat the refresh-token grace window measurement (roughly 10 to 30 s, one run) and test two truly concurrent refreshes with the same token.
- Whether revoke requires the nonce.
- Composite endpoint with a valid request body; Bulk API 2.0 and SCIM are documented as supported but unused by the library.
- Behavior of DPoP-bound tokens in Experience Cloud sites.
