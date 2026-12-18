# Release notes

## Version 3.2.0

**New: DPoP (RFC 9449) sender-constrained tokens.** Salesforce can require that an access token is bound to a key you hold, and that every request carries a fresh signed proof. Support is opt-in: every existing Bearer method and constructor is unchanged. It needs a My Domain URL. Read the "DPoP" section of the README first; the design notes and what Salesforce actually does are in `docs/dpop`.

- **Native client.** `SalesforceOAuth2Client` has `DPoPBinding` overloads for client credentials, `buildAuthorizeUrl` (adds `dpop_jkt`, requires PKCE), `exchangeForAccess`, `refreshAccess` and `revokeToken`. `SalesforceTemplate` and `SalesforceServiceProvider.getApi(token, instanceUrl, binding)` build a `Salesforce` that signs every call.
- **Refresh with rotation.** `DPoPRefreshCoordinator` with a `DPoPRefreshStore` you supply saves the rotated refresh token before it returns the access token, and runs refreshes for one key one after the other (per process). A dead grant raises `DPoPReauthorizationRequiredException`; if saving fails, `RotatedTokenNotPersistedException` carries the new grant.
- **Spring Security (optional dependency, built and tested against 7.2, and also tested against 7.0).** Client credentials: `DPoPClientCredentialsTokenResponseClient` and `SalesforceDPoP.api(client)`. User login and refresh: `DPoPAuthorizationRequestCustomizer` (a key per login), `DPoPAuthorizationCodeTokenResponseClient`, `DPoPRefreshTokenTokenResponseClient`, `DPoPOAuth2AuthorizedClientService` and `SalesforceDPoP.userApi(client, tokenBindings)`. Use `oauth2Client`, not `oauth2Login`. Spring Security has no client-side DPoP of its own.
- **Fails closed.** A bound template never sends Bearer, and a non-DPoP token with a binding throws `DPoPException`. Keys, tokens, proofs and nonces never appear in logs, exception messages or `toString()`; a test plants such values and checks every flow.
- **Nonces** are kept per origin and key, taken from the token endpoint, and retried once with a new proof (`400 use_dpop_nonce` on token requests, `401 INVALID_AUTH_HEADER` on REST). Concurrent calls with a stale nonce share one refresh.
- **Observer.** `DPoPObserver` reports nonce challenges, refreshes, missing keys, re-authorization and failures, with no secret in any argument. Set it with `SalesforceOAuth2Client.setDPoPObserver` or the constructors of `SalesforceDPoP` and the Spring token clients. The README shows a Micrometer bridge.
- **Migration.** Existing Bearer grants stop working the moment "Require DPoP" is turned on and cannot be converted. A refresh that hits this is reported as "the stored grant predates DPoP". The user logs in again.
- **Storage is yours.** The library persists nothing. `InMemory*` classes are for tests and demos only; encrypt real storage.
- **Debug logging.** The DPoP classes log events and exception classes at debug, never values. Logging was silently a no-op in this project's own build (`httpclient5` pulls in `slf4j-api` 1.7, which Logback 1.5 cannot bind to); the pom now pins `slf4j-api` 2.0.17 for the build. Applications resolve their own `slf4j-api`.

**New: set the query batch size.** `QueryOperations` has new overloads that control how many records Salesforce returns per page, by sending the `Sforce-Query-Options: batchSize=<n>` header:

- `query(String query, int batchSize)`
- `query(String query, boolean includeDeletedItems, int batchSize)`
- `nextPage(String urlOrToken, int batchSize)`, to ask for a batch size on later pages (see below)

The batch size must be from 200 to 2000 (Salesforce's own minimum and maximum). A value outside that range throws `IllegalArgumentException` before any request is made. Child records count toward the batch size, and Salesforce may adjust it to maximize performance, so it is a request, not a guarantee.

- Existing calls are unchanged: `query(String)` and `query(String, boolean)` send no header, so Salesforce's default (2000) applies.
- `query(query, true, batchSize)` uses Salesforce's `queryAll` resource, which accepts the batch size too.
- **Later pages.** Salesforce does not carry the batch size over from the first request, so pass it again: `nextPage(nextRecordsUrl, batchSize)` asks for that size on the page (same 200 to 2000 range).
- `nextPage(String)` and the template's `queryAll(...)` methods (which page through every result) take no batch size and send none, so Salesforce's default applies to those pages.
- Code that implements `QueryOperations` itself must add the three new methods.
- **`nextPage` now checks a path.** A value containing `/` must look like `/services/data/vNN.N/query/<locator>` (or `queryAll`), which is what Salesforce returns as `nextRecordsUrl`. Anything else, such as a `..` segment, another endpoint, a query string or a different host, throws `IllegalArgumentException` before a request is sent. Before, the host was already fixed but the rest of the path was sent as given (Salesforce resolves `..`). A bare query locator is unchanged.

---

## Version 3.1.0

**New: Salesforce Canvas support.** Verify the signed request Salesforce posts to a Canvas app and read what it carries. Nothing changes for existing code.

- `SalesforceCanvasServiceProvider(signedRequest, consumerSecret)` verifies the signature and exposes `getCanvasRequest()` (the typed request), `getCanvasRequestJson()` (the envelope as JSON, tokens included) and `getApi()` (a `Salesforce` that uses the request's token and instance URL). `SalesforceCanvasConnectionFactory` is the one-line form for when only the API is needed.
- The signature is checked first, always as HMAC-SHA256, with a constant-time comparison. Malformed, tampered or wrongly signed input, and an envelope that names another algorithm, throw `SecurityException`; a null or blank secret throws `IllegalArgumentException`. Requests are not rejected for age.
- The request model is a set of records in `org.springframework.salesforce.canvas`: `CanvasRequest`, `CanvasClient`, `CanvasContext` with its user, organization, link, environment and application contexts, and `CanvasRecordContext`, which holds every field of the record the component is on in `fields()`. Unknown properties are ignored. Checked against requests from a live org, from both Lightning and Visualforce.
- `CanvasClient.toString()` masks the OAuth and refresh tokens, and exception messages never quote the request, so a logged request does not write credentials to the log.
- New constructor `SalesforceTemplate(String accessToken, String instanceUrl)`.
- Source files that were adapted from the Salesforce Canvas SDK keep its BSD 3-clause header; the Apache RAT check knows about it.
- Every license header now points at `https://github.com/jottley/spring-salesforce`.

---

## Version 3.0.0

## Upgrade notes: please read first

**1. The default Salesforce API version is now `v68.0`** (it was `v37.0`).
Any application that never calls `setVersion` now sends every request to `/services/data/v68.0/...`. To stay on an older version, call `apiOperations().setVersion("v40.0")` or similar.

**2. API versions below 31 are rejected.**
`setVersion(...)` and `getServices(version)` now throw `InvalidSalesforceApiVersionException` for anything older than `v31.0`:
`v30.0 is below the minimum supported Salesforce Api version (v31.0).`
The limit is exposed as `ApiOperations.MINIMUM_API_VERSION` (`31`). Version strings are also checked strictly now: `v` plus one to three digits, a dot, and one digit, with nothing else around them. `getServices(version)` used to accept any string, including null.

**3. Error exceptions now follow the HTTP status.**
Before, the exception depended on the response body being a JSON array, so gateway errors lost their status. Now:
- A **503 or 429 with any body** (empty, HTML, anything) is a `RateLimitExceededException`. Before, it was a raw `IOException` or an `UncategorizedApiException`.
- A **500 with a non-JSON body** is an `InternalServerErrorException`.
- A **404 with a JSON object body** (not an array) is a `ResourceNotFoundException`.
- **Messages are no longer null.** If Salesforce gave none, the message is the status, for example `404 Not Found`.
- A **non-standard status** (such as 599 from a proxy) is an `UncategorizedApiException`. It used to be a `NullPointerException`.
- A **403 with no `errorCode`** is an `InsufficientPermissionException`. It used to be a `NullPointerException`.
- **OAuth token errors:** a 400 with an empty, non-JSON or array body is an `OperationNotPermittedException`, with a message taken from the description, then the error code, then a generic note. An unrecognized OAuth error value is now an `OperationNotPermittedException` too, where it used to fall through to Spring's `HttpClientErrorException`.

**4. Invalid path values are rejected before any request.**
A null, blank, `.` or `..` sObject name, record id, field name, Chatter user id, community id or query locator now throws `IllegalArgumentException`.

**5. `SimpleCachingSalesforceFactory` re-logs-in when credentials change.**
It used to keep the first login for a username forever, even if you passed a new password or token. It now replaces the entry when the password or security token changes, and it never caches a failed login. Only a digest of the credentials is kept. New methods `evict(username)` and `clear()` force a fresh login.

**6. Removed:**
- `org.springframework.salesforce.api.impl.HeaderAddingInterceptor` was unused. The Chatter header it once supplied is set per call.
- `AbstractSalesForceOperations.BASE_URL`, a protected static that held a hard-coded `na7` URL, was removed.

**7. Models that were silently wrong are now correct.** If you read these flags, your results change:
- `SObjectSummary` and `SObjectDetail`: `isLayoutable()`, `isDeprecatedAndHidden()` and `isRetrieveable()` were **always false**, because of misspelled JSON names. They now return Salesforce's values. If you serialize those models, the JSON names are now `layoutable`, `deprecatedAndHidden` and `retrieveable`.
- `CommunityUser.isInThisCommunity()` was always false. It is now populated, and both `isInThisCommunity` and `inThisCommunity` are accepted.

**8. `QueryOperations.queryAll(String)` now includes deleted and archived records.**
Despite its name it used the `query` resource and excluded them. It now uses the `queryAll` resource, so a query can return records from the Recycle Bin. For the old result, call the new `queryAll(String, boolean)` with `false`, which pages through the `query` resource and excludes them. `query(String, true)` is unchanged. The method also no longer appends later pages to the first page's own list.

**9. The `-tests` jar is no longer published.**
The build used to attach a `tests` jar (the test classes and fixtures) to every deploy. Nothing in the library needs it, so it is gone. Anything that depended on the `tests` classifier must stop using it.

## Deprecated

- `ChatterOperations.getStatus(...)` and `updateStatus(...)`, and `SalesforceProfileMapper.updateStatus`. Salesforce retired the user status resource in API 25, below this library's minimum of 31, so these always fail with `ResourceNotFoundException`. There is no replacement; they will be removed in a future major version.
- `MissingAuthorizationException` and `InvalidIDException`. The library effectively never throws them: operations objects always have their `Salesforce` instance, and invalid record ids are rejected with `IllegalArgumentException`. Neither signals a missing token; catch `InvalidAuthorizationException` for that. They will be removed in a future major version.

## Bug fixes

- **Queries containing `+` or `&` were altered.** `Email = 'a+b@x.com'` reached Salesforce as `a b@x.com`, and `Name = 'AT&T'` was cut at the `&`. Both are now sent intact, for SOQL and SOSL. Ordinary queries produce the same URL as before.
- **`getRow` and `getCommunityUsers` built URLs from raw text,** so a value like `../../limits?x=1` could reach other endpoints. Values are now encoded.
- **A response header with `per-app-api-usage` caused every call to fail** with `NumberFormatException`, after the request had already succeeded server-side. The usage header is now parsed safely and a malformed one is ignored. Used and max are updated together.
- **`getBlob` threw a `NullPointerException`** on an empty or 204 response. It now returns an empty stream, never null.
- **`search` failed on API version 37 and later.** From v37.0 Salesforce returns SOSL results as `{"searchRecords": [...]}`; versions 31 to 36 return a bare array. The library only understood the array, so it threw an `IllegalArgumentException` on every newer version, including the old default of v37.0. Both shapes are now accepted, and a search with no hits (or an empty response) returns an empty list instead of null. Found and verified by running against a live org at every version from 31 to 68.
- **A query that selected a compound field failed.** `SELECT BillingAddress FROM Account` (or any address or geolocation field) threw a `NullPointerException` inside the response deserializer, surfacing as a `RestClientException`, because the nested object has no `attributes` entry. The compound field is now returned in the record's attributes as a `Map<String, Object>` with the keys Salesforce sends (`city`, `street`, and so on). Found by running against a live org.
- **`getSObjects`, `getCommunities` and `getCommunityUsers` returned `null`** when the response had no `sobjects`, `communities` or `users` entry, though they returned an empty list for an empty body. They now return an empty list in both cases. Code that checked these results for `null` should check `isEmpty()` instead.
- **`BaseSalesforceFactory.create` failed obscurely on a bad token response.** An empty body caused a `NullPointerException`, and a body with no `access_token` silently produced a binding with no token that failed on first use. Both now throw `InvalidAuthorizationException` ("The token response contained no access token."). The login also now honors the `getAuthorizeUrl()` fallback, so `setAuthorizeUrl(null)` restores the production token URL instead of failing.
- **`SalesforceOAuth2Client.buildAuthorizeUrl` produced broken URLs for values with a space, `&` or `#`.** A multi-scope value such as `api refresh_token` was put into the URL as is. Such characters are now percent-encoded. Values you encoded yourself are left alone (`%20` and `+` pass through unchanged), so existing code that pre-encodes keeps working. A literal `%` or `+` can't be sent through this method.
- **`SalesforceUserDetails.getPhoto()` and `getUsername()` were always `null`.** The userinfo endpoint sends the photo as `photos` (`picture` and `thumbnail`) and the username as `preferred_username`, neither of which was mapped. `getPhoto()` now returns the large (`picture`) and small (`thumbnail`) URLs, and `getUsername()` returns the preferred username, the same value as `getPreferredUsername()`.
- **`QueryTemplate.nextPage`** built a `null/services/...` URL when no instance URL was set. It now goes to the same host as the first page.

## New

- `LimitsResults.getAdditionalLimit(name)` returns a limit the library doesn't model as an `Optional<LimitResult>`, empty if it isn't shaped like a limit. Such limits were already kept in `getAdditionalProperties()`.
- `ApiOperations.MINIMUM_API_VERSION` and `InvalidSalesforceApiVersionException(String version, int minimum)`.
- `QueryOperations.queryAll(String query, boolean includeDeletedItems)`: pages through every result like `queryAll(String)`, and `false` excludes deleted and archived records. It is a new abstract method, so a class that implements `QueryOperations` itself must add it.
- **PKCE support (RFC 7636, `S256`)**, which External Client Apps can require (the default for new apps). New `Pkce.generateCodeVerifier()` and `Pkce.codeChallenge(String)`, `SalesforceOAuth2Client.buildAuthorizeUrl(redirectUri, scope, state, codeChallenge)` and `exchangeForAccess(code, redirectUri, codeVerifier)`. The existing three- and two-argument methods are unchanged. A blank challenge or verifier is treated as none. The library does not store the verifier: keep it between the redirect and the callback.
- **Token revocation.** `SalesforceOAuth2Client.revokeToken(String)` revokes an access or refresh token, and `getRevokeUrl()` returns the endpoint (the token URL with `/token` replaced by `/revoke`). A failure from Salesforce (a 400) is thrown as `HttpClientErrorException`, like the other token calls. For a token that was already revoked, Salesforce returned `error=unsupported_token_type` as a form-encoded body, not JSON.
- **Public clients.** A `null` or blank client secret is no longer sent with the authorization-code and refresh-token requests. Client credentials requests still send it, because that flow needs one.

## Build and internal

- JaCoCo now runs on `mvn test`, and the **build fails below 85% instruction coverage**. This also applies to `mvn package` and to a release, which builds first. The threshold is the `jacoco.minimum.instruction.coverage` property. CI uploads the coverage report and writes a summary.
- Every class and member, including private ones, now has Javadoc, and the build enforces it: `maven-javadoc-plugin` runs with `doclint=all` and `failOnWarnings`, so `mvn package` (and CI and a release) fails if new code is undocumented or has invalid Javadoc. A second, check-only pass includes private members; the published Javadoc still lists only public and protected members.
- **Dependency updates.** Jackson 2.17.2 to 2.18.11 and Logback 1.5.19 to 1.5.34. Both are compile-scope dependencies, so applications get the new versions through this library; these are minor and patch updates and need no code changes. Mockito moved from 2.11.0 to 5.24.0 (test scope only). The Java baseline (17), Spring (7.0.8) and Apache HttpClient (5.6.3) are unchanged.
- **Code format.** All Java source is formatted with Google Java Format through the Spotless Maven plugin, so the whole codebase was reformatted (spaces, not tabs). Run `mvn spotless:apply` before committing; `mvn spotless:check` and CI fail on a violation.
- **Releases.** `maven-release-plugin` is configured: `mvn release:prepare release:perform` drops `-SNAPSHOT`, tags `v<version>`, sets the next development version and deploys to Repsy. The *Maven Release* workflow runs it from GitHub (manual, `master` only, with a dry run on by default); it replaces the old workflow that ran on a GitHub release. See the README.
- **CI.** The build workflow now runs on `develop` as well as `master`, checks the code format first, cancels a superseded run, and uploads the test reports along with the coverage report.
- Tests grew from 47 to 267 (the number `mvn test` runs; the live check below is one more `@Test`).
- A manual live check (`src/test/java/.../live/LiveSalesforceCheck.java`) runs the library against a real org. It is not part of `mvn test` and skips itself without credentials. See the README.
- Dead code was removed from the query, search and API templates, the error handlers and the cache.

## Known limitations (not changed in this release)

- **A 503 is always reported as `RateLimitExceededException`,** though it can also mean an outage. Chatter REST resources do return 503 when their hourly limit is exceeded.
- With no instance URL set, requests still default to `https://na1.salesforce.com`. Failing fast instead would be a breaking change.
- Building SOQL from untrusted input is still the caller's responsibility. The library only guarantees the text arrives unaltered.
- `SalesforceTemplate` holds mutable per-instance state (instance URL and API version). Assume single-threaded use per instance.
- `getBlob` reads the whole blob into memory. Use `downloadBlob` for large content.
