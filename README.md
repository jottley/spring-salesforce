# Spring Salesforce
Spring Salesforce is a Spring extension that provides connection support and API binding for the Salesforce
REST API.

## Usage
The library can leverage Spring Security or implement the OAuth2 flow independently of it.

There is a Spring Boot Example app available at https://github.com/jottley/spring-salesforce-quickstart

It gives examples of both use cases.

### Authorization code flow
For flows where a user signs in to Salesforce, create a Connected App (or External Client App) with a callback URL, then redirect the user to the authorize URL and exchange the returned code for a token:

```java
SalesforceServiceProvider provider = new SalesforceServiceProvider(clientId, clientSecret); // or (clientId, clientSecret, true) for a sandbox
SalesforceOAuth2Client oauth = provider.getOAuth2Client();

// 1. Send the user here (state should be a random value you verify on return).
//    Keep the PKCE verifier (for example in the user's session) until the callback.
String verifier = Pkce.generateCodeVerifier();
String authorizeUrl = oauth.buildAuthorizeUrl("https://myapp.example.com/callback", "api refresh_token", state,
        Pkce.codeChallenge(verifier));

// 2. In your callback handler, exchange the code Salesforce sends back, with the same verifier
AccessGrant grant = oauth.exchangeForAccess(code, "https://myapp.example.com/callback", verifier);
Salesforce salesforce = provider.getApi(grant.getAccessToken());

// 3. When the access token expires (requires the refresh_token scope)
AccessGrant refreshed = oauth.refreshAccess(grant.getRefreshToken());

// 4. On logout, revoke the refresh token (this also revokes the access tokens issued from it)
oauth.revokeToken(grant.getRefreshToken());
```

External Client Apps can require PKCE (it is the default for new apps), and Salesforce recommends it for every app, so pass the code challenge and the verifier as shown. If you send a challenge you must send the verifier, and the reverse. The older `buildAuthorizeUrl(redirectUri, scope, state)` and `exchangeForAccess(code, redirectUri)` still work for apps that do not require PKCE. If your app is a public client, create the client with a `null` secret and none is sent with the authorization-code and refresh requests; whether Salesforce accepts that depends on the app's settings. The library does not store the verifier; keep it between the redirect and the callback, as you do for `state`.

`revokeToken` accepts an access token or a refresh token and throws `HttpClientErrorException` (a 400) if Salesforce refuses it. Revoking a token that is already revoked gave `error=unsupported_token_type` in a form-encoded body (not JSON) when checked against a live org. Code that does not care, such as a logout, can catch the exception and ignore it. The revoke URL is the token URL with `/token` replaced by `/revoke`.

The redirect URI must match the one configured on the app. The `refresh_token` scope must be granted to receive a refresh token.

### Client credentials flow
For server-to-server use with no user interaction, configure an External Client App (or Connected App) with the client credentials flow enabled and a run-as user, then point the provider at your My Domain token URL (the flow is not available on login.salesforce.com):

```java
SalesforceServiceProvider provider = new SalesforceServiceProvider(
        clientId, clientSecret,
        "https://mydomain.my.salesforce.com/services/oauth2/authorize",
        "https://mydomain.my.salesforce.com/services/oauth2/token");

AccessGrant grant = provider.getOAuth2Client().clientCredentialsAccess(null);
Salesforce salesforce = provider.getApi(grant.getAccessToken());
```

No refresh token is returned; request a new token when the current one expires.

### DPoP (sender-constrained tokens)
Salesforce can require DPoP ([RFC 9449](https://www.rfc-editor.org/rfc/rfc9449)) on an app: the access token is then bound to a key pair you hold, and every request must carry a fresh proof signed with that key. It needs a My Domain URL. DPoP is opt-in; existing Bearer methods and constructors are unchanged.

```java
DPoPBinding binding = DPoPBinding.generate();   // one key per authorized client; keep it with the token

AccessGrant grant = provider.getOAuth2Client().clientCredentialsAccess(null, binding);
Salesforce salesforce = provider.getApi(grant.getAccessToken(), grant.getInstanceUrl(), binding);
```

- The binding is passed per call, not stored on the OAuth client, because the client is shared. If the token response is not DPoP-bound, `DPoPException` is thrown rather than falling back to Bearer.
- The library keeps nothing between runs: keys, tokens and nonces are yours to store. `DPoPBinding.of(privateKeyPkcs8, publicKeyX509)` rebuilds a binding from `privateKeyPkcs8()` and `publicKeyX509()`; treat the private key as a secret. Nonces are held in memory by default; pass a `DPoPNonceStore` to the `SalesforceOAuth2Client` constructor to share them.
- Nonces come only from the token endpoint. REST calls are sent with the current nonce, and on `401 INVALID_AUTH_HEADER` the library fetches a new nonce and retries once with a new proof. Any other failure is reported as usual.
- A Bearer call with a DPoP-bound token looks like an expired session (`INVALID_SESSION_ID`); do not refresh on that, check that the call is signed.
- Authorization code, refresh and revoke are supported on the native `SalesforceOAuth2Client` (see below). The Spring Security adapter covers client credentials and, below, a user login with refresh.

#### Authorization code, refresh and revoke

```java
DPoPBinding binding = DPoPBinding.generate();   // made at login, kept with the session

// 1. Send the user to Salesforce. PKCE is required, and the key's thumbprint is sent as dpop_jkt
String url = client.buildAuthorizeUrl(redirectUri, "api refresh_token", state, pkceChallenge, binding);

// 2. In the callback, exchange the code with the same key
AccessGrant grant = client.exchangeForAccess(code, redirectUri, pkceVerifier, binding);

// 3. Later, refresh through the coordinator
DPoPRefreshCoordinator coordinator = new DPoPRefreshCoordinator(client, store);
AccessGrant fresh = coordinator.refresh(sessionKey);

// 4. On logout, revoke with a proof (the plain revokeToken(token) leaves a DPoP session alive)
client.revokeToken(refreshToken, binding);
```

- Salesforce rotates the refresh token on every refresh and, after a short grace window, revokes the whole token family if the old one is replayed. `DPoPRefreshCoordinator` therefore saves the new refresh token **before** it returns the access token, and runs refreshes for one key one after the other. Its lock is per process only: with several instances, add your own lock (a database row lock, for instance) around `refresh`.
- You supply a `DPoPRefreshStore` (`load`, `save`, `invalidate`) that keeps the refresh token, the key (`privateKeyPkcs8()` and `publicKeyX509()`) and the instance URL. `InMemoryDPoPRefreshStore` is for tests and demos only; encrypt real storage and never log the values.
- If `save` fails after a successful refresh, `RotatedTokenNotPersistedException` carries the new grant: it is the only copy of the new refresh token.
- On `invalid_grant` the coordinator invalidates the credential and throws `DPoPReauthorizationRequiredException`. Expiry, revocation and reuse after rotation look the same, so the user has to authorize again.
- A refresh signed with a different key fails with `invalid_dpop_proof` and revokes nothing.

#### With Spring Security (client credentials)

Spring Security has no client-side DPoP, so the library adds it. `spring-security-oauth2-client` is an optional dependency: add it yourself (built and tested against 7.2, and also tested against 7.0). Nothing outside the `org.springframework.salesforce.security` package uses it.

```java
DPoPBindings bindings = new InMemoryDPoPBindings();     // one key per registration, in memory
DPoPNonceStore nonces = new InMemoryDPoPNonceStore();   // share it between the two classes below

OAuth2AuthorizedClientManager manager = ...;            // as usual, with a ClientCredentialsOAuth2AuthorizedClientProvider
provider.setAccessTokenResponseClient(new DPoPClientCredentialsTokenResponseClient(bindings, nonces));

OAuth2AuthorizedClient client = manager.authorize(
    OAuth2AuthorizeRequest.withClientRegistrationId("salesforce").principal("app").build());
Salesforce salesforce = new SalesforceDPoP(bindings, nonces).api(client);
```

- Register the client with `client_secret_post` (or `client_secret_basic`) and the My Domain token URI. A token response that is not `DPoP` throws `DPoPException`.
- Spring Security's authorized client drops the token response's `instance_url`, so `api(client)` uses the origin of the registration's token URI. Pass the instance URL as a second argument if yours differs.
- `InMemoryDPoPBindings` makes a new key per process, so a restart needs a new token. That is fine for client credentials; implement `DPoPBindings` to persist keys.

#### With Spring Security (login and refresh)

Same optional dependency. Each login gets its own key, so one stolen key binds one login. Spring's refresh request does not say which user it is for, so the key is found by refresh token through `DPoPTokenBindings`; implement it over your own store to survive restarts (the in-memory one is for tests and demos).

```java
DPoPTokenBindings tokenBindings = new InMemoryDPoPTokenBindings();
DPoPNonceStore nonces = new InMemoryDPoPNonceStore();

// 1. The authorization request carries dpop_jkt and PKCE; the key stays in the server-side session.
DefaultOAuth2AuthorizationRequestResolver resolver =
    new DefaultOAuth2AuthorizationRequestResolver(registrations, "/oauth2/authorization");
resolver.setAuthorizationRequestCustomizer(new DPoPAuthorizationRequestCustomizer(Set.of("salesforce")));

// 2. Code exchange and refresh are signed with that key.
codeClient    = new DPoPAuthorizationCodeTokenResponseClient(tokenBindings, nonces);   // oauth2Login tokenEndpoint
refreshClient = new DPoPRefreshTokenTokenResponseClient(tokenBindings, nonces);        // RefreshTokenOAuth2AuthorizedClientProvider

// 3. Forget the key when the authorized client is removed.
OAuth2AuthorizedClientService service =
    new DPoPOAuth2AuthorizedClientService(new InMemoryOAuth2AuthorizedClientService(registrations), tokenBindings);

// 4. Calls.
Salesforce salesforce = new SalesforceDPoP(new InMemoryDPoPBindings(), nonces).userApi(authorizedClient, tokenBindings);
```

- Request the `refresh_token` scope: without a refresh token the key cannot be found, and `userApi` throws `DPoPException`. Nothing is ever sent unsigned.
- Refreshes of one token are serialized in this process, and the old token is forgotten once the rotated one is recorded, so a late second caller fails with `DPoPException` instead of replaying the old token and revoking the family. A multi-instance deployment needs its own lock.
- `invalid_grant` (not the IP restriction variant) forgets the key and surfaces Spring's `OAuth2AuthorizationException`: send the user back through login.
- Spring saves the refreshed client after the provider returns, so a crash in between can lose the rotated refresh token. The native `DPoPRefreshCoordinator` saves first and avoids this.

#### DPoP guide

**Setup checklist** (Salesforce app, then code)

1. Use a My Domain URL for the token and instance hosts. Client credentials requires it; refresh and revoke also work through `login.salesforce.com`.
2. In the External Client App: turn on DPoP (and "Require DPoP" when you are ready: it cannot be turned off again), the flows you use, the `api` scope, and `refresh_token` for user logins. Require PKCE and refresh token rotation too: from 30 March 2027 new installs need rotation, PKCE and one proof-of-possession control.
3. Pick the path: client credentials (native `clientCredentialsAccess(scope, binding)` or Spring `DPoPClientCredentialsTokenResponseClient`), or a user login (native `buildAuthorizeUrl` and `exchangeForAccess` with a binding, or the Spring classes above). Use `oauth2Client`, not `oauth2Login`: login calls userinfo with a Bearer header, which a bound token refuses.
4. Decide where keys live (below), and give refresh tokens the same care as the keys.

**Troubleshooting**

| You see | It means | Do |
|---|---|---|
| `INVALID_SESSION_ID` on REST | A Bearer call with a bound token, or a dead session. It looks like expiry. | Check the call is signed; do not refresh because of it |
| `401 INVALID_AUTH_HEADER` on REST | Any proof defect: stale nonce, wrong key, bad `ath`, reused `jti`. The library refreshes the nonce and retries once. | If it persists after the retry (`DPoPFailure.REJECTED_AFTER_RETRY`), check the key matches the token and the clock is within a minute |
| `400 use_dpop_nonce` | The token endpoint wants a nonce. Handled by the library with one retry; revoke answers form-encoded but is handled too. | Nothing, unless it repeats |
| `400 invalid_grant` on refresh | Expired, revoked or reused after rotation (Salesforce does not say which) | `DPoPReauthorizationRequiredException` or `OAuth2AuthorizationException`: send the user through login |
| `400 invalid_request`, "cannot bind an already unbound refresh token" | The grant was issued as Bearer before DPoP was required; it cannot be converted | Reported as "the stored grant predates DPoP": the user logs in again |
| `400 invalid_request`, "app requires proof of possession" | A Bearer request to a DPoP-required app | Send a proof; use a DPoP-aware method |
| `400 concurrent_request` on refresh | Two refreshes of one token ran at once; one wins | In one process the library serializes them. Across instances add your own lock, or retry after a moment. It is not a reason to log in again |
| `400 unknown_error`, "retry your request" | Salesforce does not recognise the token or code at all | Check the value; made-up or altered tokens always give this |
| `DPoPException`, "token type Bearer" | A proof was sent but the app issued a Bearer token | Enable DPoP on the app; the token is not used |

**Keys and rotation**

- The private key is a credential. Encrypt it at rest with the refresh token it belongs to, never log it, and keep it out of URLs, cookies and responses. The library persists nothing; the `InMemory*` classes are for tests and demos.
- A new key means a new token: losing a key means the user logs in again. There is no way to move a token to another key.
- Rotation: store the new refresh token before you use the new access token (the native coordinator does this for you), and never retry with the old one.
- Keep the host clock within about a minute: proofs carry the send time.

**Migrating from Bearer**

Salesforce stops honouring existing Bearer grants the moment "Require DPoP" is on (REST gives `INVALID_SESSION_ID`, refresh gives the `unbound refresh token` error above), and a grant cannot be converted. So:

1. Keep your Bearer path working and add the DPoP path next to it (the quickstart has both).
2. Turn "Require DPoP" on only when you are ready for every user to log in again; with it off, DPoP is optional per login.
3. On "the stored grant predates DPoP", send the user through the DPoP login. Then drop the Bearer path.

**Watching it work (`DPoPObserver`)**

An optional hook with no dependencies. Every method is a no-op by default and none receives a token, key, proof or nonce, only an origin or an enum: `nonceChallenge(origin)`, `restNonceRefreshed(origin)`, `tokenRefreshed()`, `bindingMissing()`, `reauthorizationRequired()`, `failure(DPoPFailure)`. Set it with `SalesforceOAuth2Client.setDPoPObserver`, or through the constructors of `SalesforceDPoP` and the three Spring token clients. An observer that throws is ignored. Debug logging uses the same rule: events and exception classes, never values.

```java
// A Micrometer bridge, in your application
DPoPObserver observer = new DPoPObserver() {
  public void nonceChallenge(String origin) { registry.counter("dpop.nonce.challenge").increment(); }
  public void restNonceRefreshed(String origin) { registry.counter("dpop.nonce.rest.refresh").increment(); }
  public void tokenRefreshed() { registry.counter("dpop.token.refresh").increment(); }
  public void reauthorizationRequired() { registry.counter("dpop.reauthorization").increment(); }
  public void failure(DPoPFailure kind) { registry.counter("dpop.failure", "kind", kind.name()).increment(); }
};
client.setDPoPObserver(observer);
```

The design notes and the live findings behind this are in [docs/dpop](docs/dpop/README.md).

## Maven
To include in your Maven project, use the following repository and dependency

```xml
    <repositories>
    ...
        <repository>
            <id>spring-salesforce</id>
            <url>https://repo.repsy.io/mvn/jottley/spring-salesforce</url>
        </repository>
    ...
    </repositories>

    <dependencies>
    ...
        <dependency>
          <groupId>org.springframework</groupId>
          <artifactId>spring-salesforce</artifactId>
          <version>3.2.0</version>
        </dependency>
    ...
    </dependencies>
```

## API versions
Requests use API version `v68.0` by default (`ApiOperations.DEFAULT_API_VERSION`). Call `salesforce.apiOperations().setVersion("v40.0")` to use another. Versions below `v31.0` are rejected with an `InvalidSalesforceApiVersionException`, and so is anything that is not of the form `v` plus a number, a dot and one digit.

## Supported Operations
 - Retrieve all available API versions
 - Retrieve services supported by a specific version of the API
 - Retrieve the list of sObjects
 - Retrieve summary metadata of a sObject
 - Retrieve full metadata of a sObject
 - Retrieve a row from a sObject
 - Retrieve a blob from a row in a sObject
 - Create a new sObject
 - Update an existing sObject
 - Retrieve recent changes feed
 - Execute a SOSL search and retrieve the results (with paging or all)
 - Run a SOQL query and retrieve the results (with paging or all)
   - query results can optionally include deleted records
   - the batch size (200 to 2000 records per page) can optionally be set, on the first and on later pages
 - Retrieve user profile
 - List the limits of an org
 - Check the current API limit and usage
 - Get a list of Communities (Digital Experience)
 - Get a list of Community (Digital Experience) users
 - Verify a Canvas signed request and use the token it carries (see **Canvas apps** below)

The Chatter user status operations (`getStatus`, `updateStatus`) are deprecated: Salesforce retired that resource in API 25, so they always fail.

## Canvas apps
A Salesforce Canvas app is your web app shown inside Salesforce (a Lightning page, a Visualforce page and so on). When the component loads, Salesforce POSTs a form field named `signed_request` to the app's Canvas URL. It is `signature.envelope`: a Base64 JSON envelope with the user, organization, links, application, environment and an OAuth token, and an HMAC-SHA256 of the envelope made with the Connected App's consumer secret. The signature is the authentication; there is no login.

```java
@PostMapping(path = "/canvas", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
public String canvas(@RequestParam("signed_request") String signedRequest) {
    try {
        SalesforceCanvasServiceProvider provider =
                new SalesforceCanvasServiceProvider(signedRequest, consumerSecret);

        CanvasRequest request = provider.getCanvasRequest();
        String who = request.canvasContext().userContext().fullName();

        // acts as the user who opened the component, with the request's token
        Salesforce salesforce = provider.getApi();
        ...
    } catch (SecurityException e) {
        // not signed with this secret, tampered with, or malformed: answer 403
    }
}
```

If you only need the API, `new SalesforceCanvasConnectionFactory(signedRequest, consumerSecret).createApi()` does the same in one line.

- **Verified first.** The constructor checks the signature before it reads anything in the envelope, always as HMAC-SHA256, and throws `SecurityException` (a null or blank secret throws `IllegalArgumentException`). A request is not rejected for being old: `issuedAt` is available if you want a limit.
- **The record depends on where the component is.** On Visualforce Salesforce sends the record in `environment.record`; `CanvasRecordContext.fields()` holds every field, nulls and custom fields included. On a Lightning record page the record is empty and only the id arrives in `environment.parameters` (`recordId`, and `type` if your wrapper passes it), so read it with `getApi()`.
- **Tokens are credentials.** `CanvasClient.toString()` masks the OAuth and refresh tokens, and exception messages never quote the request, but `getCanvasRequestJson()` returns the whole envelope: redact it before logging.
- **Spring Security.** Salesforce sends no CSRF token and shows the page in an iframe, so turn CSRF off for the Canvas URL only, and replace `X-Frame-Options: DENY` on that path with a `frame-ancestors` policy naming Salesforce's domains (`https://*.salesforce.com`, `https://*.force.com`, `https://*.visualforce.com`, `https://*.salesforce-setup.com`).
- **Unknown properties are fine.** The records ignore what they do not declare, so new properties from Salesforce do not break reading.

The [quickstart](https://github.com/jottley/spring-salesforce-quickstart) has a working Canvas page, with the Connected App, Lightning and Visualforce setup. It needs 3.1.0 or later.

## Checking against a real org
`src/test/java/org/springframework/salesforce/live/LiveSalesforceCheck.java` is a manual check that exercises the library against a Salesforce org. It is not part of `mvn test` and skips itself without credentials. It reads by default; writes need `SF_ENABLE_WRITES=true` and only run against a sandbox, scratch org or Developer Edition org.

```bash
export SF_MY_DOMAIN_URL=https://yourdomain.my.salesforce.com
export SF_CLIENT_ID=...
export SF_CLIENT_SECRET=...
mvn -Dtest=LiveSalesforceCheck -Djacoco.skip=true -DfailIfNoSpecifiedTests=false test
```

See the class comment for the optional variables (`SF_API_VERSION`, `SF_ENABLE_WRITES`, `SF_APEX_PATH`, `SF_PAGING_OBJECT`, `SF_ALLOW_WRITES_IN_PRODUCTION`, `SF_DPOP`). `SF_DPOP=true` runs only read-only DPoP checks with client credentials (native and Spring Security paths) instead of the Bearer checks (an app that requires DPoP refuses Bearer requests). With `SF_DPOP_REFRESH_TOKEN` and `SF_DPOP_KEY` (`base64(private).base64(public)`) from a DPoP login done elsewhere, it also checks refresh rotation and revoke; that run uses the session up, so log in again for the next one.

## Releasing

Releases go to the Repsy repository (the `repsy` entry in `distributionManagement`). The version is managed by `maven-release-plugin`: it drops `-SNAPSHOT` (`3.0.0-SNAPSHOT` is released as `3.0.0`), tags the commit `v3.0.0`, moves the pom to the next development version (`3.0.1-SNAPSHOT`) and deploys the tagged build.

**From GitHub:** run the *Maven Release* workflow from the Actions tab, on `master`. It needs the repository secrets `REPSY_USERNAME` and `REPSY_PASSWORD`. The *Dry run* box is ticked by default and only checks that the release could be prepared; untick it to release. The release and next-development versions are optional inputs.

**From your machine:**

```
mvn release:prepare -DdryRun=true     # check only; undo with: mvn release:clean
mvn release:prepare release:perform
```

The working tree must be clean. `release:prepare` runs the full build first (tests, coverage, Javadoc and license checks), then pushes the release commit, the tag and the next-version commit over the SSH URL in the pom's `scm` section. Add `-DreleaseVersion=3.1.0` or `-DdevelopmentVersion=3.2.0-SNAPSHOT` to override the defaults. If a release fails part way, run `mvn release:rollback`; a tag that was already pushed has to be deleted by hand. The release commits land on the branch you release from, so merge it back into `develop` afterwards.

## License
Apache License 2.0 (see `LICENSE`). The Canvas signed request classes in `org.springframework.salesforce.canvas` are adapted from the Salesforce Canvas Framework SDK and keep its BSD 3-clause license; see `THIRD-PARTY-LICENSES`.

## Historical Notes
The project maintains part of the package naming for historical reasons. It should be thought of as deprecated and will eventually be removed. It is not associated with Spring beyond that; it leverages libraries from Spring and is intended to be used by projects that use the Spring framework.
