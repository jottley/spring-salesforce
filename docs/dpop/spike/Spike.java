/**
 * Copyright (C) 2017-2026 https://github.com/jottley/spring-salesforce
 *
 * <p>Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 * <p>http://www.apache.org/licenses/LICENSE-2.0
 *
 * <p>Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing permissions and
 * limitations under the License.
 */

import java.io.FileWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpServer;

/**
 * Phase 0 DPoP spike against a real Salesforce org. JDK only; run with {@code java docs/dpop/spike/Spike.java
 * <command> [flags]}. See docs/dpop/spike/README.md. Tokens, proofs and secrets are never printed or logged.
 */
public class Spike {

  static final String LOGIN = env("SF_LOGIN_URL", "https://login.salesforce.com").replaceAll("/+$", "");
  static final String CLIENT_ID = env("SF_CLIENT_ID", null);
  static final String CLIENT_SECRET = env("SF_CLIENT_SECRET", "");
  static final String VERSION = env("SF_API_VERSION", "v68.0");
  static final String APEX_PATH = env("SF_APEX_PATH", "");
  static final String REDIRECT = env("SF_REDIRECT_URI", "http://localhost:8080/login/oauth2/code/salesforce");
  static final String TOKEN_URL = LOGIN + "/services/oauth2/token";
  static final Path OUT = Paths.get("docs/dpop/spike/out");
  static final Path STATE = OUT.resolve("state.properties");
  static final HttpClient HTTP =
      HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
  static final Map<String, String> NONCES = new ConcurrentHashMap<>();
  static PrintWriter log;
  static Properties state = new Properties();
  static KeyPair key;

  record Resp(int status, Map<String, String> headers, String body) {}

  public static void main(String[] a) throws Exception {
    if (a.length == 0) {
      System.out.println(
          "commands: cc | rest | nonce | noncekey | rtr | rtr2 | skew | lifetime | neg | auth [jkt] [noproof] [nopkce] | refresh | userinfo | m5probe | m5migrate | m5dots | m5live [altered] [concurrent] [revoke] | revoke [noproof]");
      return;
    }
    if (CLIENT_ID == null) throw new IllegalStateException("SF_CLIENT_ID is not set");
    Files.createDirectories(OUT);
    log = new PrintWriter(new FileWriter(OUT.resolve(a[0] + ".log").toFile(), true), true);
    out("=== " + a[0] + " " + Arrays.toString(a) + " @ " + Instant.now() + " vs " + LOGIN);
    loadState();
    List<String> flags = Arrays.asList(a).subList(1, a.length);
    switch (a[0]) {
      case "cc" -> clientCredentials();
      case "rest" -> rest();
      case "lifetime" -> lifetime();
      case "neg" -> negative();
      case "auth" -> authCode(flags);
      case "refresh" -> refresh();
      case "nonce" -> nonceProbe();
      case "skew" -> skew();
      case "noncekey" -> nonceKey();
      case "rtr" -> rtr();
      case "rtr2" -> rtr2();
      case "userinfo" -> userinfo();
      case "m5probe" -> m5probe();
      case "m5live" -> m5live(flags);
      case "m5migrate" -> m5migrate();
      case "m5dots" -> m5dots();
      case "revoke" -> revoke(flags);
      default -> throw new IllegalArgumentException("unknown command " + a[0]);
    }
    saveState();
  }

  // ---- experiments -----------------------------------------------------------------------------

  /** Client credentials: no-nonce proof, challenge, retry with nonce. */
  static void clientCredentials() throws Exception {
    ensureKey(true);
    Map<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "client_credentials");
    form.put("client_id", CLIENT_ID);
    form.put("client_secret", CLIENT_SECRET);
    tokenCall(form, true);
  }

  /** Nonce behaviour on resource endpoints. */
  static void rest() throws Exception {
    requireToken();
    String url = base() + "/limits";
    String tokenNonce = state.getProperty("tokenNonce");
    out("-- A: nonce taken from the TOKEN endpoint, used on REST");
    send("GET", url, dpopHeaders("GET", url, tokenNonce, true), null, "A tokenNonce");
    out("-- B: no nonce claim");
    send("GET", url, dpopHeaders("GET", url, null, true), null, "B none");
    out("-- C: bogus nonce");
    send("GET", url, dpopHeaders("GET", url, "bogus-nonce", true), null, "C bogus");
    out("-- D: valid REST nonce (from latest response), sequential x3 reusing the SAME nonce");
    String n = nonceFor(url);
    out("   (current REST-host nonce known: " + (n != null) + ")");
    for (int i = 0; i < 3; i++) {
      send("GET", url, dpopHeaders("GET", url, n, true), null, "D reuse#" + i);
    }
    out("-- E: 10 parallel requests, same nonce");
    String shared = nonceFor(url);
    ExecutorService ex = Executors.newFixedThreadPool(10);
    List<Future<Resp>> fs = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      int id = i;
      fs.add(ex.submit(() -> send("GET", url, dpopHeaders("GET", url, shared, true), null, "E par#" + id)));
    }
    for (Future<Resp> f : fs) f.get();
    ex.shutdown();
    out("-- F: endpoint coverage (auto-retry once on nonce challenge)");
    String[] paths = {
      base() + "/query?q=SELECT+Id+FROM+User+LIMIT+1",
      base() + "/sobjects",
      base() + "/sobjects/Account/describe",
      base() + "/recent",
      base() + "/search?q=FIND+%7Btest%7D",
      instance() + "/services/data/" + VERSION + "/chatter/users/me",
      instance() + "/services/data/" + VERSION + "/connect/communities",
      instance() + "/services/data/" + VERSION + "/tooling/query?q=SELECT+Id+FROM+ApexClass+LIMIT+1",
      instance() + "/services/data/" + VERSION + "/composite/sobjects/Account?ids=001000000000000AAA",
      instance() + "/services/data/" + VERSION + "/limits/recentlyViewed",
    };
    for (String p : paths) callWithRetry("GET", p, null, p.replace(instance(), ""));
    if (!APEX_PATH.isBlank()) {
      String p = instance() + "/services/apexrest" + APEX_PATH;
      callWithRetry("GET", p, null, "apexrest");
    }
  }

  /** How long is a nonce good for. Takes about 20 minutes. */
  static void lifetime() throws Exception {
    requireToken();
    String url = base() + "/limits";
    String n0 = state.getProperty("tokenNonce");
    out("replaying the token-endpoint nonce (REST responses do not issue new ones) at intervals");
    send("GET", url, dpopHeaders("GET", url, n0, true), null, "age 0s");
    long start = System.currentTimeMillis();
    for (int wait : new int[] {10, 30, 60, 120, 300, 600}) {
      long due = start + wait * 1000L;
      Thread.sleep(Math.max(0, due - System.currentTimeMillis()));
      out("-- replaying original nonce after ~" + wait + "s");
      send("GET", url, dpopHeaders("GET", url, n0, true), null, "age " + wait + "s");
    }
  }

  /** Things that should fail; record how. */
  static void negative() throws Exception {
    requireToken();
    String url = base() + "/limits";
    callWithRetry("GET", url, null, "warm nonce");
    String tok = state.getProperty("access");
    KeyPair other = newKey();

    out("-- bearer scheme with a bound token");
    send("GET", url, Map.of("Authorization", "Bearer " + tok), null, "bearer");
    out("-- DPoP scheme, no DPoP header");
    send("GET", url, Map.of("Authorization", "DPoP " + tok), null, "no proof");
    out("-- proof signed by a different key");
    send("GET", url, hdr(tok, proof(other, "GET", url, nonceFor(url), ath(tok), null, null)), null, "wrong key");
    out("-- missing ath");
    send("GET", url, dpopHeaders("GET", url, nonceFor(url), false), null, "no ath");
    out("-- wrong ath");
    send("GET", url, hdr(tok, proof(key, "GET", url, nonceFor(url), ath("x" + tok), null, null)), null, "bad ath");
    out("-- wrong htm");
    send("GET", url, hdr(tok, proof(key, "POST", url, nonceFor(url), ath(tok), null, null)), null, "bad htm");
    out("-- wrong htu");
    send("GET", url, hdr(tok, proof(key, "GET", base() + "/sobjects", nonceFor(url), ath(tok), null, null)), null, "bad htu");
    out("-- iat 10 minutes ago");
    send("GET", url, hdr(tok, proof(key, "GET", url, nonceFor(url), ath(tok), Instant.now().minusSeconds(600), null)), null, "old iat");
    out("-- iat 10 minutes ahead");
    send("GET", url, hdr(tok, proof(key, "GET", url, nonceFor(url), ath(tok), Instant.now().plusSeconds(600), null)), null, "future iat");
    out("-- jti replay (same proof twice)");
    String p = proof(key, "GET", url, nonceFor(url), ath(tok), null, null);
    send("GET", url, hdr(tok, p), null, "replay #1");
    send("GET", url, hdr(tok, p), null, "replay #2");
  }

  /** Is a nonce tied to the key that asked for it? Compares nonces from two keys; prints equality only. */
  static void nonceKey() throws Exception {
    KeyPair a = key != null ? key : newKey();
    KeyPair b = newKey();
    String na = probeNonce(a, "key A");
    String nb = probeNonce(b, "key B");
    String na2 = probeNonce(a, "key A again");
    out("nonce(A) == nonce(B): " + (na != null && na.equals(nb)));
    out("nonce(A) == nonce(A again): " + (na != null && na.equals(na2)));
  }

  static String probeNonce(KeyPair kp, String label) throws Exception {
    Map<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "client_credentials");
    form.put("client_id", CLIENT_ID);
    form.put("client_secret", CLIENT_SECRET);
    Resp r = send("POST", TOKEN_URL, dpopOnly(proof(kp, "POST", TOKEN_URL, null, null, null, null)), formBody(form), "nonce probe " + label);
    return r.headers().get("dpop-nonce");
  }

  /** Refresh token rotation: how long is the old token still accepted, and is the family revoked after. */
  static void rtr() throws Exception {
    requireToken();
    String rt0 = state.getProperty("refresh");
    if (rt0 == null) throw new IllegalStateException("no refresh token in state (run auth jkt first)");
    out("-- rotate: refresh with rt0");
    tokenCall(refreshForm(rt0), true);
    String rt1 = state.getProperty("refresh");
    out("rotated: " + (rt1 != null && !rt1.equals(rt0)));
    long start = System.currentTimeMillis();
    boolean refused = false;
    for (int delay : new int[] {3, 10, 30, 60, 120}) {
      Thread.sleep(Math.max(0, start + delay * 1000L - System.currentTimeMillis()));
      Resp r = tokenCallNoSave(refreshForm(rt0), true, "replay rt0 after ~" + delay + "s");
      if (r.status() != 200) {
        out("old refresh token refused after ~" + delay + "s");
        refused = true;
        break;
      }
    }
    if (!refused) out("old refresh token was accepted for the whole test window");
    out("-- is rt1 (the rotated token) still good after the replays?");
    Resp t = tokenCall(refreshForm(rt1), true);
    out("rt1 refresh status: " + t.status());
  }

  /**
   * Cleaner reuse-detection test than {@link #rtr()}: rotate once, wait past the grace window, replay the
   * old token once, then see whether the rotated token survives. No replays inside the grace window.
   */
  static void rtr2() throws Exception {
    requireToken();
    String rt0 = state.getProperty("refresh");
    if (rt0 == null) throw new IllegalStateException("no refresh token in state (run auth jkt first)");
    out("-- rotate: refresh with rt0");
    tokenCall(refreshForm(rt0), true);
    String rt1 = state.getProperty("refresh");
    out("rotated: " + (rt1 != null && !rt1.equals(rt0)));
    out("-- waiting 45 s, past the grace window seen in rtr");
    Thread.sleep(45_000);
    Resp r = tokenCallNoSave(refreshForm(rt0), true, "replay rt0 after 45s");
    out("old token replay status: " + r.status());
    out("-- is rt1 (the rotated token) still good?");
    Resp t = tokenCall(refreshForm(rt1), true);
    out("rt1 refresh status: " + t.status());
  }

  static Map<String, String> refreshForm(String rt) {
    Map<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "refresh_token");
    form.put("refresh_token", rt);
    form.put("client_id", CLIENT_ID);
    if (!CLIENT_SECRET.isBlank()) form.put("client_secret", CLIENT_SECRET);
    return form;
  }

  /** How far can the proof's iat be from the server's clock. Each proof is unique (new jti). */
  static void skew() throws Exception {
    requireToken();
    String url = base() + "/limits";
    String tok = state.getProperty("access");
    for (int off : new int[] {0, -30, 30, -60, 60, -120, 120, -300, 300}) {
      send("GET", url,
          hdr(tok, proof(key, "GET", url, nonceFor(url), ath(tok), Instant.now().plusSeconds(off), null)),
          null, "iat offset " + off + "s");
    }
  }

  /** Authorization code flow. Flags: jkt, noproof, nopkce. */
  static void authCode(List<String> flags) throws Exception {
    ensureKey(true);
    boolean jkt = flags.contains("jkt"), noProof = flags.contains("noproof"), noPkce = flags.contains("nopkce");
    String verifier = b64u(random(32));
    String challenge = b64u(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    String st = b64u(random(16));
    StringBuilder u = new StringBuilder(LOGIN + "/services/oauth2/authorize?response_type=code");
    u.append("&client_id=").append(enc(CLIENT_ID)).append("&redirect_uri=").append(enc(REDIRECT));
    u.append("&scope=").append(enc(env("SF_SCOPE", "api refresh_token"))).append("&state=").append(st);
    if (!noPkce) u.append("&code_challenge=").append(challenge).append("&code_challenge_method=S256");
    if (jkt) u.append("&dpop_jkt=").append(thumbprint(key));
    out("Open this URL in a browser and log in:\n" + u);
    URI r = URI.create(REDIRECT);
    CompletableFuture<Map<String, String>> got = new CompletableFuture<>();
    HttpServer s = HttpServer.create(new InetSocketAddress("localhost", r.getPort()), 0);
    s.createContext(r.getPath(), ex -> {
      Map<String, String> q = new HashMap<>();
      for (String kv : Optional.ofNullable(ex.getRequestURI().getRawQuery()).orElse("").split("&")) {
        String[] p = kv.split("=", 2);
        if (p.length == 2) q.put(p[0], URLDecoder.decode(p[1], StandardCharsets.UTF_8));
      }
      byte[] b = "Spike received the callback. You can close this tab.".getBytes();
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
      ex.close();
      got.complete(q);
    });
    s.start();
    Map<String, String> q = got.get(5, TimeUnit.MINUTES);
    s.stop(0);
    if (!st.equals(q.get("state"))) throw new IllegalStateException("state mismatch");
    if (q.get("code") == null) throw new IllegalStateException("no code: " + q.keySet());
    out("callback received; params: " + q.keySet());
    Map<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "authorization_code");
    form.put("code", q.get("code"));
    form.put("client_id", CLIENT_ID);
    if (!CLIENT_SECRET.isBlank()) form.put("client_secret", CLIENT_SECRET);
    form.put("redirect_uri", REDIRECT);
    if (!noPkce) form.put("code_verifier", verifier);
    tokenCall(form, !noProof);
  }

  /** Refresh: wrong key, no proof, bad nonce, then the real one, then replay the old token. */
  static void refresh() throws Exception {
    requireToken();
    String rt = state.getProperty("refresh");
    if (rt == null) throw new IllegalStateException("no refresh token in state (run auth first)");
    Map<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "refresh_token");
    form.put("refresh_token", rt);
    form.put("client_id", CLIENT_ID);
    if (!CLIENT_SECRET.isBlank()) form.put("client_secret", CLIENT_SECRET);

    out("-- 1: wrong key (with correct nonce handling)");
    KeyPair real = key;
    key = newKey();
    tokenCallNoSave(form, true, "wrong key");
    key = real;
    out("-- 2: no proof at all");
    send("POST", TOKEN_URL, Map.of("Content-Type", "application/x-www-form-urlencoded"), formBody(form), "no proof");
    out("-- 3: bogus nonce");
    send("POST", TOKEN_URL, dpopOnly(proof(key, "POST", TOKEN_URL, "bogus-nonce", null, null, null)), formBody(form), "bogus nonce");
    out("-- 4: correct refresh (token endpoint saved on success)");
    Resp ok = tokenCall(form, true);
    String newRt = state.getProperty("refresh");
    out("refresh token rotated: " + (newRt != null && !newRt.equals(rt)));
    if (newRt != null && !newRt.equals(rt)) {
      out("-- 5: replay the OLD refresh token after rotation");
      Map<String, String> old = new LinkedHashMap<>(form);
      old.put("refresh_token", rt);
      tokenCallNoSave(old, true, "replay old");
    }
    out("-- 6: second refresh straight away (checks ui_sid / first-refresh differences)");
    form.put("refresh_token", state.getProperty("refresh"));
    tokenCall(form, true);
  }

  /** Userinfo under DPoP. */
  static void userinfo() throws Exception {
    requireToken();
    String url = LOGIN + "/services/oauth2/userinfo";
    callWithRetry("GET", url, null, "userinfo on login host");
    callWithRetry("POST", url, "", "userinfo POST (the Salesforce guide's example)");
    String u2 = instance() + "/services/oauth2/userinfo";
    callWithRetry("GET", u2, null, "userinfo on instance host");
  }

  /** Revocation with and without proof. Destroys the token; run last. */
  static void revoke(List<String> flags) throws Exception {
    requireToken();
    String url = LOGIN + "/services/oauth2/revoke";
    String tok = state.getProperty("refresh") != null ? state.getProperty("refresh") : state.getProperty("access");
    Map<String, String> form = Map.of("token", tok);
    String access = state.getProperty("access");
    if (flags.contains("noproof")) {
      out("-- revoke WITHOUT a proof (what the library's revokeToken sends today)");
      tokenCallRaw(url, form, false, "revoke noproof");
    } else {
      out("-- revoke with proof");
      Resp r = tokenCallRaw(url, form, true, "revoke+proof");
      if (r.status() != 200) {
        out("-- revoke without proof");
        tokenCallRaw(url, form, false, "revoke noproof");
      }
    }
    out("-- is the old access token dead now?");
    String api = base() + "/limits";
    send("GET", api, hdr(access, proof(key, "GET", api, nonceFor(api), ath(access), null, null)), null, "REST after revoke");
  }

  // ---- DPoP + HTTP plumbing ---------------------------------------------------------------------

  /**
   * M5 experiments that need no session, using made-up code and refresh token values only: can the
   * nonce probe use them, does the app accept a request without a client secret, and what do the
   * gateway hosts answer.
   */
  static void m5probe() throws Exception {
    KeyPair kp = key != null ? key : newKey();
    String bogus = "bogus-" + java.util.UUID.randomUUID();
    // Baselines on My Domain: no proof at all, and a proof carrying a valid nonce (from a client
    // credentials probe), so the bogus token is the only thing that can be wrong.
    String validNonce = probeNonce(kp, "nonce for the baselines");
    for (String grant : new String[] {"refresh_token", "authorization_code"}) {
      Map<String, String> form = new LinkedHashMap<>();
      form.put("grant_type", grant);
      form.put("client_id", CLIENT_ID);
      form.put("client_secret", CLIENT_SECRET);
      if (grant.equals("refresh_token")) {
        form.put("refresh_token", bogus);
      } else {
        form.put("code", bogus);
        form.put("redirect_uri", REDIRECT);
        form.put("code_verifier", "x".repeat(64));
      }
      Resp none = send("POST", TOKEN_URL, java.util.Map.of("Content-Type", "application/x-www-form-urlencoded"), formBody(form), "baseline | " + grant + " | no proof at all");
      out("   => status " + none.status() + ", error " + jget(none.body(), "error"));
      Resp withNonce = send("POST", TOKEN_URL, dpopOnly(proof(kp, "POST", TOKEN_URL, validNonce, null, null, null)), formBody(form), "baseline | " + grant + " | proof WITH a valid nonce");
      out("   => status " + withNonce.status() + ", error " + jget(withNonce.body(), "error"));
    }
    String[][] hosts = {{"My Domain", TOKEN_URL}, {"gateway login.salesforce.com", "https://login.salesforce.com/services/oauth2/token"}};
    for (String[] h : hosts) {
      for (boolean secret : new boolean[] {true, false}) {
        for (String grant : new String[] {"refresh_token", "authorization_code"}) {
          Map<String, String> form = new LinkedHashMap<>();
          form.put("grant_type", grant);
          form.put("client_id", CLIENT_ID);
          if (secret) form.put("client_secret", CLIENT_SECRET);
          if (grant.equals("refresh_token")) {
            form.put("refresh_token", bogus);
          } else {
            form.put("code", bogus);
            form.put("redirect_uri", REDIRECT);
            form.put("code_verifier", "x".repeat(64));
          }
          String label = h[0] + " | " + grant + " | " + (secret ? "with secret" : "NO secret") + " | proof without nonce";
          Resp r = send("POST", h[1], dpopOnly(proof(kp, "POST", h[1], null, null, null, null)), formBody(form), label);
          out("   => status " + r.status() + ", error " + jget(r.body(), "error") + ", nonce header " + r.headers().containsKey("dpop-nonce"));
        }
      }
    }
  }

  /**
   * M5 experiments that need a DPoP session (run {@code auth jkt} first): altered refresh token probes
   * (nonce, public client, gateway host), concurrent refresh of one token, and whether revoke needs a
   * nonce. Flags: altered, concurrent, revoke. Run revoke last; it can end the session.
   */
  static void m5live(List<String> flags) throws Exception {
    requireToken();
    if (flags.contains("altered")) {
      String rt = state.getProperty("refresh");
      String altered = rt.substring(0, rt.length() - 1) + (rt.endsWith("A") ? "B" : "A");
      String[][] hosts = {{"My Domain", TOKEN_URL}, {"gateway login.salesforce.com", "https://login.salesforce.com/services/oauth2/token"}};
      for (String[] h : hosts) {
        for (boolean secret : new boolean[] {true, false}) {
          for (String nonceMode : new String[] {"no nonce", "valid nonce"}) {
            Map<String, String> form = refreshForm(altered);
            if (!secret) form.remove("client_secret");
            String nonce = nonceMode.equals("no nonce") ? null : probeNonce(key, "nonce for " + h[0]);
            String label = h[0] + " | altered refresh token | " + (secret ? "with secret" : "NO secret") + " | " + nonceMode;
            Resp r = send("POST", h[1], dpopOnly(proof(key, "POST", h[1], nonce, null, null, null)), formBody(form), label);
            out("   => status " + r.status() + ", error " + jget(r.body(), "error") + ", nonce header " + r.headers().containsKey("dpop-nonce"));
          }
        }
      }
    }
    if (flags.contains("concurrent")) {
      String rt = state.getProperty("refresh");
      out("-- 4 parallel refreshes of the SAME refresh token");
      ExecutorService ex = Executors.newFixedThreadPool(4);
      List<Future<Resp>> fs = new ArrayList<>();
      for (int i = 0; i < 4; i++) fs.add(ex.submit(() -> tokenCallRaw(TOKEN_URL, refreshForm(rt), true, "parallel refresh")));
      List<String> got = new ArrayList<>();
      for (Future<Resp> f : fs) {
        Resp r = f.get();
        String n = r.status() == 200 ? jget(r.body(), "refresh_token") : null;
        out("   => status " + r.status() + ", error " + jget(r.body(), "error") + ", new refresh token " + (n != null) + ", same as old " + (n != null && n.equals(rt)));
        if (n != null) got.add(n);
      }
      ex.shutdown();
      out("distinct new refresh tokens: " + new java.util.HashSet<>(got).size() + " of " + got.size());
      String last = null;
      for (String n : new java.util.LinkedHashSet<>(got)) {
        Resp r = tokenCallNoSave(refreshForm(n), true, "does a token from the parallel refresh still work");
        out("   => status " + r.status());
        if (r.status() == 200) {
          state.setProperty("access", jget(r.body(), "access_token"));
          if (jget(r.body(), "refresh_token") != null) state.setProperty("refresh", jget(r.body(), "refresh_token"));
          last = n;
          break;
        }
      }
      if (last == null) out("no token from the parallel refresh worked: the family is dead (re-run auth jkt)");
      saveState();
    }
    if (flags.contains("gateway")) {
      String gw = "https://login.salesforce.com/services/oauth2/token";
      String rt = state.getProperty("refresh");
      out("-- REAL refresh token against the gateway host (token is rotated; the result is saved if it works)");
      Resp r = tokenCallRaw(gw, refreshForm(rt), true, "real refresh on login.salesforce.com");
      out("   => status " + r.status() + ", error " + jget(r.body(), "error") + ", token_type " + jget(r.body(), "token_type"));
      if (r.status() == 200) {
        state.setProperty("access", jget(r.body(), "access_token"));
        if (jget(r.body(), "refresh_token") != null) state.setProperty("refresh", jget(r.body(), "refresh_token"));
        saveState();
      }
    }
    if (flags.contains("revoke")) {
      String url = LOGIN + "/services/oauth2/revoke";
      String api = base() + "/limits";
      for (String nonceMode : new String[] {"bogus-nonce", "no nonce"}) {
        String tok = state.getProperty("refresh");
        String access = state.getProperty("access");
        String nonce = nonceMode.equals("no nonce") ? null : "bogus-nonce";
        Resp r = send("POST", url, dpopOnly(proof(key, "POST", url, nonce, null, null, null)), formBody(Map.of("token", tok)), "revoke with proof, " + nonceMode);
        out("   => status " + r.status() + ", error " + jget(r.body(), "error"));
        Resp rest = send("GET", api, hdr(access, proof(key, "GET", api, nonceFor(api), ath(access), null, null)), null, "REST after that revoke");
        out("   => REST status " + rest.status());
        if (r.status() == 200) break;
      }
    }
  }

  /**
   * Experiment 6: what an existing Bearer grant does once the app requires DPoP. Run {@code auth
   * noproof} on a Bearer app first, switch "Require DPoP" on, then run this.
   */
  static void m5migrate() throws Exception {
    String access = state.getProperty("access");
    String api = LOGIN + "/services/data/" + VERSION + "/limits";
    Map<String, String> bearer = new LinkedHashMap<>();
    bearer.put("Authorization", "Bearer " + access);
    out("-- a: REST with the old Bearer access token");
    Resp a = send("GET", api, bearer, null, "old Bearer access token");
    out("   => status " + a.status());
    out("-- b: refresh with the old Bearer refresh token, no proof");
    Resp b = tokenCall(refreshForm(state.getProperty("refresh")), false);
    out("   => status " + b.status() + ", error " + jget(b.body(), "error") + ", token_type " + jget(b.body(), "token_type"));
    out("-- c: refresh with the (current) refresh token, with a proof from a new key");
    key = newKey();
    Resp c = tokenCall(refreshForm(state.getProperty("refresh")), true);
    out("   => status " + c.status() + ", error " + jget(c.body(), "error") + ", token_type " + jget(c.body(), "token_type"));
    if (c.status() == 200) {
      out("-- d: the new token on REST with DPoP");
      String t = state.getProperty("access");
      Resp d = send("GET", api, hdr(t, proof(key, "GET", api, nonceFor(api), ath(t), null, null)), null, "after c");
      out("   => status " + d.status());
    }
    saveState();
  }

  /**
   * Does Salesforce resolve dot segments in a request path? Sends GETs whose path only reaches the
   * limits resource if {@code ..} is resolved, each signed with the raw path and with the resolved
   * path as the proof's htu (the server may compare either). Needs a session ({@code cc}).
   */
  static void m5dots() throws Exception {
    requireToken();
    String base = base();
    String limits = base + "/limits";
    String[][] cases = {
      {"control: the plain limits URL", limits},
      {"literal ..", base + "/sobjects/../limits"},
      {"encoded %2e%2e", base + "/sobjects/%2e%2e/limits"},
      {"literal . segment", base + "/./limits"},
    };
    String tok = state.getProperty("access");
    for (String[] c : cases) {
      for (String htuMode : new String[] {"raw htu", "resolved htu"}) {
        String htu = htuMode.equals("raw htu") ? c[1] : limits;
        String nonce = probeNonce(key, "fresh nonce");
        Resp r = send("GET", c[1], hdr(tok, proof(key, "GET", htu, nonce, ath(tok), null, null)), null, c[0] + " | " + htuMode);
        out("   => status " + r.status() + (r.status() >= 400 ? ", " + r.body().replaceAll("\\s+", " ").substring(0, Math.min(120, r.body().length())) : ""));
      }
    }
  }

  static Resp tokenCall(Map<String, String> form, boolean withProof) throws Exception {
    Resp r = tokenCallNoSave(form, withProof, "token");
    if (r.status() == 200) {
      String at = jget(r.body(), "access_token");
      state.setProperty("access", at);
      if (jget(r.body(), "refresh_token") != null) state.setProperty("refresh", jget(r.body(), "refresh_token"));
      state.setProperty("instance", jget(r.body(), "instance_url"));
      String n = NONCES.get(host(TOKEN_URL));
      if (n != null) state.setProperty("tokenNonce", n);
      out("token_type=" + jget(r.body(), "token_type") + " scope=" + jget(r.body(), "scope")
          + " refresh_token=" + (jget(r.body(), "refresh_token") != null)
          + " ui_sid=" + (jget(r.body(), "ui_sid") != null)
          + " expires_in=" + jget(r.body(), "expires_in") + " keys=" + jsonKeys(r.body()));
    }
    return r;
  }

  static Resp tokenCallNoSave(Map<String, String> form, boolean withProof, String label) throws Exception {
    return tokenCallRaw(TOKEN_URL, form, withProof, label);
  }

  /** Posts a form; on a nonce challenge retries once with the nonce. */
  static Resp tokenCallRaw(String url, Map<String, String> form, boolean withProof, String label) throws Exception {
    String body = formBody(form);
    Resp r = null;
    for (int i = 0; i < 2; i++) {
      Map<String, String> h = new LinkedHashMap<>();
      h.put("Content-Type", "application/x-www-form-urlencoded");
      if (withProof) h.put("DPoP", proof(key, "POST", url, NONCES.get(host(url)), null, null, null));
      r = send("POST", url, h, body, label + " try" + (i + 1));
      if (r.status() == 200 || !isNonceChallenge(r)) break;
    }
    return r;
  }

  /** Resource call; retries once if the server asks for a (new) nonce. */
  static Resp callWithRetry(String method, String url, String body, String label) throws Exception {
    String tok = state.getProperty("access");
    Resp r = null;
    for (int i = 0; i < 2; i++) {
      r = send(method, url, dpopHeaders(method, url, NONCES.get(host(url)), true), body, label + " try" + (i + 1));
      if (r.status() < 400 || !isNonceChallenge(r)) break;
    }
    return r;
  }

  static boolean isNonceChallenge(Resp r) {
    String www = r.headers().getOrDefault("www-authenticate", "");
    return r.headers().containsKey("dpop-nonce")
        && (r.body().contains("use_dpop_nonce") || www.contains("use_dpop_nonce") || r.status() == 401 || r.status() == 400);
  }

  static Map<String, String> dpopHeaders(String m, String url, String nonce, boolean ath) throws Exception {
    String tok = state.getProperty("access");
    return hdr(tok, proof(key, m, url, nonce, ath ? ath(tok) : null, null, null));
  }

  static Map<String, String> hdr(String tok, String proof) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("Authorization", "DPoP " + tok);
    h.put("DPoP", proof);
    return h;
  }

  static Map<String, String> dpopOnly(String proof) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("Content-Type", "application/x-www-form-urlencoded");
    h.put("DPoP", proof);
    return h;
  }

  static String nonceFor(String url) {
    return NONCES.get(host(url));
  }

  static Resp send(String method, String url, Map<String, String> headers, String body, String label) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofSeconds(60));
    headers.forEach(b::header);
    b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    Map<String, String> h = new TreeMap<>();
    res.headers().map().forEach((k, v) -> h.put(k.toLowerCase(Locale.ROOT), String.join(", ", v)));
    if (h.containsKey("dpop-nonce")) NONCES.put(host(url), h.get("dpop-nonce"));
    Resp r = new Resp(res.statusCode(), h, res.body() == null ? "" : res.body());
    StringBuilder sb = new StringBuilder("[" + label + "] " + method + " " + path(url) + " -> " + r.status());
    for (String k : new String[] {"dpop-nonce", "www-authenticate", "content-type"})
      if (h.containsKey(k)) sb.append("\n     ").append(k).append(": ").append(k.equals("dpop-nonce") ? "<present " + h.get(k).length() + " chars>" : h.get(k));
    sb.append("\n     body: ").append(redact(r.body()));
    out(sb.toString());
    return r;
  }

  static String proof(KeyPair kp, String htm, String htu, String nonce, String ath, Instant iat, String jti) throws Exception {
    ECPublicKey pub = (ECPublicKey) kp.getPublic();
    String header = "{\"typ\":\"dpop+jwt\",\"alg\":\"ES256\",\"jwk\":" + jwk(pub) + "}";
    StringBuilder c = new StringBuilder("{");
    c.append("\"jti\":\"").append(jti != null ? jti : UUID.randomUUID()).append("\"");
    c.append(",\"htm\":\"").append(htm).append("\"");
    c.append(",\"htu\":\"").append(htuOf(htu)).append("\"");
    c.append(",\"iat\":").append((iat != null ? iat : Instant.now()).getEpochSecond());
    if (nonce != null) c.append(",\"nonce\":\"").append(nonce).append("\"");
    if (ath != null) c.append(",\"ath\":\"").append(ath).append("\"");
    c.append("}");
    String input = b64u(header.getBytes(StandardCharsets.UTF_8)) + "." + b64u(c.toString().getBytes(StandardCharsets.UTF_8));
    Signature s = Signature.getInstance("SHA256withECDSA");
    s.initSign(kp.getPrivate());
    s.update(input.getBytes(StandardCharsets.US_ASCII));
    return input + "." + b64u(derToRaw(s.sign(), 32));
  }

  static String htuOf(String url) {
    URI u = URI.create(url);
    return u.getScheme() + "://" + u.getRawAuthority() + (u.getRawPath() == null ? "" : u.getRawPath());
  }

  static String ath(String token) throws Exception {
    return b64u(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
  }

  static String jwk(ECPublicKey k) {
    return "{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"" + b64u(fixed(k.getW().getAffineX())) + "\",\"y\":\"" + b64u(fixed(k.getW().getAffineY())) + "\"}";
  }

  /** RFC 7638 thumbprint (lexicographic member order: crv, kty, x, y). */
  static String thumbprint(KeyPair kp) throws Exception {
    ECPublicKey k = (ECPublicKey) kp.getPublic();
    String j = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + b64u(fixed(k.getW().getAffineX())) + "\",\"y\":\"" + b64u(fixed(k.getW().getAffineY())) + "\"}";
    return b64u(MessageDigest.getInstance("SHA-256").digest(j.getBytes(StandardCharsets.UTF_8)));
  }

  static byte[] fixed(java.math.BigInteger v) {
    byte[] b = v.toByteArray(), o = new byte[32];
    int len = Math.min(b.length, 32);
    System.arraycopy(b, b.length - len, o, 32 - len, len);
    return o;
  }

  /** ASN.1 DER ECDSA signature to the raw R||S form JWS requires. */
  static byte[] derToRaw(byte[] der, int n) {
    int off = 3, rl = der[off] & 0xFF;
    byte[] r = Arrays.copyOfRange(der, off + 1, off + 1 + rl);
    off = off + 1 + rl + 1;
    int sl = der[off] & 0xFF;
    byte[] s = Arrays.copyOfRange(der, off + 1, off + 1 + sl);
    byte[] o = new byte[2 * n];
    System.arraycopy(r, Math.max(0, r.length - n), o, n - Math.min(n, r.length), Math.min(n, r.length));
    System.arraycopy(s, Math.max(0, s.length - n), o, 2 * n - Math.min(n, s.length), Math.min(n, s.length));
    return o;
  }

  // ---- state, keys, misc -----------------------------------------------------------------------

  static KeyPair newKey() throws Exception {
    KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
    g.initialize(new ECGenParameterSpec("secp256r1"));
    return g.generateKeyPair();
  }

  /** @param fresh generate a new key (a new binding); otherwise keep the one in state */
  static void ensureKey(boolean fresh) throws Exception {
    if (fresh || key == null) {
      key = newKey();
      state.setProperty("pk", Base64.getEncoder().encodeToString(key.getPrivate().getEncoded()));
      state.setProperty("pub", Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
      out("generated a new P-256 key; thumbprint " + thumbprint(key));
    }
  }

  static void loadState() throws Exception {
    if (!Files.exists(STATE)) return;
    try (InputStream in = Files.newInputStream(STATE)) {
      state.load(in);
    }
    if (state.getProperty("pk") != null) {
      KeyFactory kf = KeyFactory.getInstance("EC");
      key = new KeyPair(
          kf.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(state.getProperty("pub")))),
          kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(state.getProperty("pk")))));
    }
    // Each command is its own JVM, so seed the nonce the token endpoint gave us. It is used on the
    // token host and on the instance host, which is how a real client would first use it.
    String tn = state.getProperty("tokenNonce");
    if (tn != null) {
      NONCES.put(host(TOKEN_URL), tn);
      if (state.getProperty("instance") != null) NONCES.put(host(state.getProperty("instance")), tn);
    }
  }

  /** Asks the token endpoint for a fresh nonce: a no-nonce proof gets a 400 that carries one. */
  static String freshNonce() throws Exception {
    NONCES.remove(host(TOKEN_URL));
    Map<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "client_credentials");
    form.put("client_id", CLIENT_ID);
    form.put("client_secret", CLIENT_SECRET);
    Map<String, String> h = dpopOnly(proof(key, "POST", TOKEN_URL, null, null, null, null));
    send("POST", TOKEN_URL, h, formBody(form), "fresh-nonce probe");
    return NONCES.get(host(TOKEN_URL));
  }

  /** Does a fresh nonce work on REST while the older one does or does not? */
  static void nonceProbe() throws Exception {
    requireToken();
    String url = base() + "/limits";
    String old = state.getProperty("tokenNonce");
    String fresh = freshNonce();
    out("fresh nonce differs from the saved one: " + (fresh != null && !fresh.equals(old)));
    out("-- fresh nonce on REST");
    send("GET", url, dpopHeaders("GET", url, fresh, true), null, "fresh on REST");
    out("-- saved (older) nonce on REST");
    send("GET", url, dpopHeaders("GET", url, old, true), null, "older on REST");
    out("-- fresh nonce again (single use?)");
    send("GET", url, dpopHeaders("GET", url, fresh, true), null, "fresh again");
  }

  static void saveState() throws Exception {
    try (OutputStream o = Files.newOutputStream(STATE)) {
      state.store(o, "spike state; contains tokens and a private key. Do not commit.");
    }
  }

  static void requireToken() {
    if (state.getProperty("access") == null || key == null)
      throw new IllegalStateException("no token/key in state; run cc or auth first");
  }

  static String instance() {
    return state.getProperty("instance");
  }

  static String base() {
    return instance() + "/services/data/" + VERSION;
  }

  static String host(String url) {
    return URI.create(url).getHost();
  }

  static String path(String url) {
    URI u = URI.create(url);
    return u.getHost() + u.getPath();
  }

  static String formBody(Map<String, String> f) {
    StringJoiner j = new StringJoiner("&");
    f.forEach((k, v) -> j.add(enc(k) + "=" + enc(v)));
    return j.toString();
  }

  static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  static String b64u(byte[] b) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  static byte[] random(int n) {
    byte[] b = new byte[n];
    new SecureRandom().nextBytes(b);
    return b;
  }

  static String jget(String json, String k) {
    Matcher m = Pattern.compile("\"" + k + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
    return m.find() ? m.group(1) : null;
  }

  static String jsonKeys(String json) {
    List<String> ks = new ArrayList<>();
    Matcher m = Pattern.compile("\"([A-Za-z_]+)\"\\s*:").matcher(json);
    while (m.find()) ks.add(m.group(1));
    return ks.toString();
  }

  /** Removes token-like values before anything is printed or logged. */
  static String redact(String body) {
    String s = body.replaceAll("(\"(?:access_token|refresh_token|id_token|ui_sid|sfdc_community_url|signature|id)\"\\s*:\\s*\")[^\"]*", "$1<redacted>");
    s = s.replaceAll("(access_token=|refresh_token=)[^&\\s]*", "$1<redacted>");
    return s.length() > 600 ? s.substring(0, 600) + "...[" + s.length() + " chars]" : s;
  }

  static void out(String s) {
    System.out.println(s);
    if (log != null) log.println(s);
  }

  static String env(String k, String d) {
    String v = System.getenv(k);
    return v == null || v.isBlank() ? d : v;
  }
}
