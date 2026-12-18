# DPoP M5 plan: hardening, observability, migration, docs

Status: approved (observer interface, detection plus recipe, throwaway app for experiment 6, notes to `docs/dpop/`, release 3.2.0); in progress. Builds on M1 to M4 (done and verified live on 2026-12-17) and `spike/FINDINGS.md`.

## Scope

In:
1. Close the open items from the spike that affect real users, with live experiments.
2. Hardening: fail early with a clear message for the cases we know fail, a sweep that proves no secret reaches a log, message or `toString()`, and concurrency tests.
3. Observability: a small event hook for nonce retries, refreshes, binding misses and DPoP failures. No metrics library in the library.
4. Migration of existing Bearer tokens: what is possible (little), what we can detect, and what to tell users.
5. Docs: a DPoP guide (setup checklist, key storage and rotation, troubleshooting by error), package docs, and moving the working notes out of the repo root.
6. Release preparation (version, quickstart bump). The release itself stays with you.

Out: device, JWT bearer, SAML bearer and token exchange flows; Bulk API 2.0 and SCIM; Experience Cloud sites (stay in the open list, documented as untested).

## 1. Open items from the spike, as live experiments

Each one is a short script in `spike/` against your org (nothing is run without you), and its result goes into `FINDINGS.md`.

| Question | Why it matters | Needs from you |
|---|---|---|
| Two truly concurrent refreshes with the same token | Decides whether the per-token lock is a nicety or essential, and what the loser sees | A DPoP session (login) |
| The rotation grace window, repeated | One run said 10 to 30 s; the coordinator's guidance rests on it | A DPoP session |
| Can the nonce probe use a bogus `refresh_token` or `code`? | User flows now probe with `client_credentials`, which fails if the app does not allow that grant | Nothing beyond the app |
| Code exchange and refresh as a public client (no secret) | Decides whether `client_secret` is optional in the docs | Nothing |
| Does revoke need the nonce? | Confirms the current retry is needed, not just harmless | A DPoP session |
| What an existing Bearer refresh token does after "Require DPoP" is switched on | The only honest migration answer | A **second, throwaway** app you can toggle |
| Authorization code on a `login.salesforce.com` gateway | Lets us add an early, clear error | Nothing |

If the bogus-token probe works, the REST nonce refresh no longer needs `client_credentials`, and `SalesforceDPoP` and the native client switch to it.

## 2. Hardening

- **Gateway guard.** A DPoP call whose token endpoint host is `login.salesforce.com` or `test.salesforce.com` throws a `DPoPException` that says to use the My Domain URL, instead of Salesforce's `request not supported on this domain`. Only if experiment 7 confirms the failure for the authorization code flow too.
- **No-secrets sweep.** One test builds every DPoP type, drives each flow with distinctive token, key and proof values (success and every failure path), captures log output and exception messages, and asserts none of the values appear. This is the check that backs the "tokens never reach logs" promise in CLAUDE.md.
- **Concurrency tests.** Parallel REST calls with an expired nonce (one refresh shared, every call retried once with a fresh proof) and parallel refreshes of one token (serialized).
- **Clock skew.** Documented rule only: proofs use `iat = now` at send time, keep the host clock within about a minute (the window is asymmetric; see the spike).
- **Debug logging.** SLF4J at debug for nonce challenges and the class of each failure, never values.

## 3. Observability

A `DPoPObserver` interface in `dpop` (no dependencies), all methods default no-ops:

`nonceChallenge(origin)`, `restNonceRefreshed(origin)`, `tokenRefreshed(registration)`, `bindingMissing()`, `reauthorizationRequired()`, `failure(DPoPFailure kind)`.

- Arguments never carry a token, key, proof or nonce: an origin, a registration id, or an enum.
- Set on the native client, the coordinator, `SalesforceDPoP` and the Spring token clients through one setter or constructor argument each. A `CompositeDPoPObserver` is a few lines.
- The quickstart shows a Micrometer bridge as a Java snippet in the README, not as library code.

## 4. Migration of existing Bearer tokens

A Bearer refresh token cannot become bound: the key must exist before the authorization request. So migration is a forced re-login, and the library's job is to make that detectable and clean:

- A refresh that yields a `Bearer` token where DPoP was asked for already fails closed (`DPoPException`); it gets a dedicated message that says the stored grant predates DPoP and the user must log in again.
- A documented migration recipe: flip "Require DPoP" for new logins, keep the old Bearer path working until the user's next login, then drop it. Needs a parallel Bearer and DPoP path in the application, which the quickstart already has (two cards).
- Experiment 6 decides whether Salesforce refuses old Bearer refresh tokens the moment DPoP is required, or keeps honouring them. The recipe is written from that result, not from a guess.

No conversion helper is planned because none is possible.

## 5. Docs

- README: a "DPoP guide" section (setup checklist: app settings, My Domain, scopes, PKCE, rotation; which class for which flow), a troubleshooting table from the spike (`INVALID_SESSION_ID` with a bound token, `INVALID_AUTH_HEADER` for every proof defect, `use_dpop_nonce`, `invalid_grant` meaning expired, revoked or reused), and key storage and rotation (encrypt keys at rest; a new key means a new token; losing a key forces a new login).
- `package-info` for `dpop`, `security` and the DPoP parts of `connect`.
- Move `DPOP_HANDOFF.md`, `DPOP_M*_PLAN.md` and `spike/` into `docs/dpop/`, with a short index. Update links in CLAUDE.md and the README.
- Quickstart: nothing new beyond the README bump below.

## 6. Release preparation

- Library: the version is `3.2.0` (the pom is `3.2.0-SNAPSHOT` on the branch; the release drops the suffix) and the release notes carry a "Version 3.2.0" entry. Done.
- Quickstart: `spring.salesforce.version` to the released version and the README line "needs Spring Salesforce 3.1.1 or later" to match, after the library is on Repsy.
- Pull requests `dpop` into `develop` into `master` for both repos, as in your normal flow. I do not merge or release.

## Tests

1. Observer: each event fires once at the right point (nonce challenge, REST refresh, token refresh, binding miss, re-authorization), with no secret in any argument.
2. No-secrets sweep over all flows and failure paths.
3. Concurrent REST calls with a stale nonce: one probe, every call succeeds once.
4. Gateway guard, if experiment 7 confirms.
5. Legacy Bearer refresh message.
6. A probe with a bogus token, if experiment 3 works.

## Order of work (one commit each, each green)

1. (done, inconclusive) Experiments 3, 4 and 7 with made-up tokens: Salesforce answers `unknown_error: retry your request` to any random string, whatever the proof, nonce, secret or host, so they are repeated in step 5 with a well-formed but altered real refresh token. Recorded in `spike/FINDINGS.md`. The nonce probe stays `client_credentials`; the bogus-token probe (step 4) and the gateway guard wait for the step 5 result.
2. (done) `DPoPObserver` (with `all` and `guarded`, and `DPoPFailure`), wired into the token and REST interceptors, the native client (`setDPoPObserver`), the coordinator, the three Spring token clients, `SalesforceDPoP` and `SalesforceTemplate`; tests 1 and 3 (the parallel stale-nonce test also checks that no proof is sent twice).
3. No-secrets sweep and debug logging, test 2. Done: `DPoPNoSecretsTest` drives every flow with planted values. It also found that logging was a no-op in this build (httpclient5 pulls slf4j-api 1.7, which Logback 1.5 cannot bind to); the pom now manages slf4j-api to 2.0.17. Consumers resolve their own slf4j-api.
4. (dropped) Gateway guard and bogus-token probe. Experiments with a live session showed that an altered token gets `unknown_error` before anything else (no probe possible), and that refresh works through `login.salesforce.com` (nothing to guard). See `spike/FINDINGS.md`.
5. Experiments with a live session done (concurrent refresh, gateway, revoke nonce, altered token; the grace window was measured earlier and not repeated). Experiment 6 done on a throwaway app: Bearer grants die at once and cannot be bound; the legacy message (test 5) is in the coordinator and the Spring refresh client.
6. (done) Docs and moving the working notes: README "DPoP guide" (checklist, troubleshooting table, keys and rotation, migration, observer with a Micrometer snippet), `package-info` for `dpop`, `security` and `connect`, and the notes and spike moved to `docs/dpop/` with an index.
7. Release preparation and the quickstart bump.

## Decisions for you

1. **Observability as an observer interface (recommended)**, or an optional Micrometer dependency, or logging only. An interface keeps the library dependency-free and lets you bridge to anything.
2. **Migration as detection and a documented recipe (recommended).** Conversion is impossible.
3. **Throwaway app for experiment 6.** Can you create a second app (Bearer, with a refresh token) that you can switch to "Require DPoP"? If not, we skip it and document migration as untested.
4. **Move the working notes to `docs/dpop/` (recommended)**, or leave them in the repo root.
5. **Release as 3.2.0 (recommended).**

## Risks

- Experiments 1 and 2 spend a real refresh token and may revoke the session (that is the point of measuring them); start from a fresh login.
- Experiment 6 touches an app's security settings. A locked control cannot be unlocked, so use only a throwaway app, never the spike or quickstart app.
- The no-secrets sweep can only prove the values it plants; it is a guard, not a proof.
