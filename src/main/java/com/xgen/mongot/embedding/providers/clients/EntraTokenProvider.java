package com.xgen.mongot.embedding.providers.clients;

import com.google.common.annotations.VisibleForTesting;
import com.google.errorprone.annotations.Var;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderNonTransientException;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderTransientException;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EntraIdCredentials;
import com.xgen.mongot.util.SecretsParser;
import com.xgen.mongot.util.bson.JsonCodec;
import com.xgen.mongot.util.bson.parser.BsonParseException;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fetches and caches a Microsoft Entra ID access token for an {@code OPENAI_COMPATIBLE} model
 * (Azure AI Foundry / Azure OpenAI with key auth disabled). Plain {@code java.net.http}, no Azure
 * SDK. Three sources, per {@link EntraIdCredentials.Type}:
 *
 * <ul>
 *   <li>client secret: OAuth2 client credentials grant against {@code login.microsoftonline.com};
 *   <li>workload identity: the same grant with the AKS-projected federated token as a client
 *       assertion;
 *   <li>managed identity: the Azure instance metadata service (IMDS).
 * </ul>
 *
 * <p>The token is cached until shortly before it expires. One caller at a time fetches; while the
 * cached token is still valid the others keep using it instead of waiting. Every fetch is bounded
 * by an overall timeout. Secret and federated token files are re-read on every fetch, so rotated
 * files take effect without a restart.
 */
class EntraTokenProvider {
  private static final Logger LOG = LoggerFactory.getLogger(EntraTokenProvider.class);

  private static final String AUTHORITY = "https://login.microsoftonline.com/";
  private static final String IMDS_TOKEN_ENDPOINT =
      "http://169.254.169.254/metadata/identity/oauth2/token";
  private static final String IMDS_API_VERSION = "2018-02-01";
  private static final String JWT_BEARER_ASSERTION_TYPE =
      "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
  private static final String DEFAULT_SCOPE_SUFFIX = "/.default";
  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  /** Refresh this long before expiry, or at half-life for tokens shorter than twice this. */
  private static final long REFRESH_MARGIN_MS = Duration.ofMinutes(5).toMillis();

  /**
   * Cache every token at least this long, so a bogus zero lifetime cannot force a fetch per embed
   * call; a token that really expired is replaced via the 401 retry.
   */
  private static final long MIN_CACHE_MS = Duration.ofSeconds(30).toMillis();

  /** A token with its refresh time and expiry; replaced as a whole, never mutated. */
  private static final class CachedToken {
    final String value;
    final long refreshAtEpochMs;
    final long expiresAtEpochMs;

    CachedToken(String value, long refreshAtEpochMs, long expiresAtEpochMs) {
      this.value = value;
      this.refreshAtEpochMs = refreshAtEpochMs;
      this.expiresAtEpochMs = expiresAtEpochMs;
    }
  }

  private final EntraIdCredentials credentials;
  private final HttpClient httpClient;
  private final LongSupplier clockMs;
  private final Duration timeout;

  /** Held by the one caller that is fetching. */
  private final ReentrantLock fetchLock = new ReentrantLock();

  /** Written only under {@link #fetchLock}. */
  private final AtomicReference<CachedToken> cached = new AtomicReference<>();

  /** Fetches that ended with a token or a provider error. Written only under {@link #fetchLock}. */
  private final AtomicLong fetchCount = new AtomicLong();

  /** Error of the last fetch, null if it got a token. Written only under {@link #fetchLock}. */
  private final AtomicReference<RuntimeException> lastFetchError = new AtomicReference<>();

  EntraTokenProvider(EntraIdCredentials credentials) {
    this(credentials, newHttpClient(credentials), System::currentTimeMillis);
  }

  @VisibleForTesting
  EntraTokenProvider(EntraIdCredentials credentials, HttpClient httpClient, LongSupplier clockMs) {
    this(credentials, httpClient, clockMs, TIMEOUT);
  }

  @VisibleForTesting
  EntraTokenProvider(
      EntraIdCredentials credentials,
      HttpClient httpClient,
      LongSupplier clockMs,
      Duration timeout) {
    this.credentials = credentials;
    this.httpClient = httpClient;
    this.clockMs = clockMs;
    this.timeout = timeout;
  }

  private static HttpClient newHttpClient(EntraIdCredentials credentials) {
    HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(TIMEOUT);
    if (credentials.type() == EntraIdCredentials.Type.MANAGED_IDENTITY) {
      // IMDS is a link-local address that must never be reached through a proxy
      builder.proxy(HttpClient.Builder.NO_PROXY);
    }
    return builder.build();
  }

  EntraIdCredentials.Type type() {
    return this.credentials.type();
  }

  /**
   * Returns a valid access token, fetching a new one if none is cached or it is about to expire.
   */
  String getToken()
      throws EmbeddingProviderTransientException, EmbeddingProviderNonTransientException {
    long fetchesSeen = this.fetchCount.get();
    @Nullable CachedToken current = this.cached.get();
    long now = this.clockMs.getAsLong();
    if (current != null && now < current.refreshAtEpochMs) {
      return current.value;
    }
    if (current != null && now < current.expiresAtEpochMs) {
      // refresh due but the token is still valid: if another caller is already refreshing, keep
      // using the token instead of waiting behind a slow token endpoint
      if (!this.fetchLock.tryLock()) {
        return current.value;
      }
    } else {
      this.fetchLock.lock();
    }
    try {
      return refresh(fetchesSeen);
    } finally {
      this.fetchLock.unlock();
    }
  }

  /**
   * Drops the cached token if it is the one the provider rejected with HTTP 401. A token another
   * caller has already replaced is kept, so concurrent 401s on one token cause a single fetch.
   * Waits for a fetch in flight, which may store the rejected token again.
   */
  void invalidate(String rejected) {
    this.fetchLock.lock();
    try {
      @Nullable CachedToken current = this.cached.get();
      if (current != null && current.value.equals(rejected)) {
        this.cached.set(null);
      }
    } finally {
      this.fetchLock.unlock();
    }
  }

  private String refresh(long fetchesSeen) {
    // a caller that waited for the lock may find the token already refreshed
    @Nullable CachedToken current = this.cached.get();
    long now = this.clockMs.getAsLong();
    if (current != null && now < current.refreshAtEpochMs) {
      return current.value;
    }
    // or find that the fetch it waited for failed: take that error instead of fetching again,
    // so callers queued behind a stalled endpoint wait for one timeout, not one each in turn
    @Nullable RuntimeException fetchError = this.lastFetchError.get();
    if (fetchError != null && this.fetchCount.get() != fetchesSeen) {
      throw fetchError;
    }
    try {
      CachedToken fetched = fetch(now);
      this.cached.set(fetched);
      this.lastFetchError.set(null);
      this.fetchCount.incrementAndGet();
      return fetched.value;
    } catch (EmbeddingProviderTransientException | EmbeddingProviderNonTransientException e) {
      this.lastFetchError.set(e);
      this.fetchCount.incrementAndGet();
      // a failed refresh must not discard a token that is still valid, even on a non-transient
      // error such as a secret file mid-rotation: keep serving it and try again shortly. The clock
      // is read again because the fetch may have used its whole timeout.
      long after = this.clockMs.getAsLong();
      if (current == null || after >= current.expiresAtEpochMs) {
        throw e;
      }
      this.cached.set(
          new CachedToken(
              current.value,
              Math.min(after + MIN_CACHE_MS, current.expiresAtEpochMs),
              current.expiresAtEpochMs));
      Instant expiresAt = Instant.ofEpochMilli(current.expiresAtEpochMs);
      if (e instanceof EmbeddingProviderNonTransientException) {
        // embeddings keep working until the token expires, so this log line is the only signal
        LOG.error(
            "Refreshing the Microsoft Entra ID token failed: the credentials were rejected or"
                + " cannot be read. The cached token expires at {}, fix the credentials before"
                + " then: {}",
            expiresAt,
            e.getMessage());
      } else {
        LOG.warn(
            "Refreshing the Microsoft Entra ID token failed, using the cached one until it"
                + " expires at {}: {}",
            expiresAt,
            e.getMessage());
      }
      return current.value;
    }
  }

  private CachedToken fetch(long now) {
    @Var Optional<String> secret = Optional.empty();
    HttpRequest request =
        switch (this.credentials.type()) {
          case CLIENT_SECRET -> {
            String clientSecret = readClientSecret();
            secret = Optional.of(clientSecret);
            yield tokenEndpointRequest("client_secret=" + encode(clientSecret));
          }
          case WORKLOAD_IDENTITY -> {
            String assertion = readFederatedToken();
            secret = Optional.of(assertion);
            yield tokenEndpointRequest(
                "client_assertion_type="
                    + encode(JWT_BEARER_ASSERTION_TYPE)
                    + "&client_assertion="
                    + encode(assertion));
          }
          case MANAGED_IDENTITY -> imdsRequest();
        };

    // sendAsync + get bounds the whole exchange: the request timeout stops at the response
    // headers, so a stalled body would otherwise hold the fetch lock forever
    CompletableFuture<HttpResponse<String>> pending =
        this.httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    HttpResponse<String> response;
    try {
      response = pending.get(this.timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      pending.cancel(true);
      Thread.currentThread().interrupt();
      throw new EmbeddingProviderTransientException(e);
    } catch (TimeoutException e) {
      pending.cancel(true);
      throw new EmbeddingProviderTransientException(
          "Entra ID token request to "
              + request.uri().getHost()
              + " timed out after "
              + this.timeout.toSeconds()
              + "s");
    } catch (ExecutionException | CancellationException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      throw new EmbeddingProviderTransientException(
          "Entra ID token request to " + request.uri().getHost() + " failed: " + cause);
    }

    int status = response.statusCode();
    if (status != 200) {
      String message =
          redact(
              String.format(
                  "Entra ID token request (type=%s) failed with HTTP %d: %s",
                  this.credentials.type(), status, describeError(response.body())),
              secret);
      // 400/401/403: bad tenant, client id, secret, assertion or scope, or no identity on this
      // host; the same request will fail again. IMDS 404/410, 429 and 5xx are worth retrying.
      if (status == 400 || status == 401 || status == 403) {
        throw new EmbeddingProviderNonTransientException(message);
      }
      throw new EmbeddingProviderTransientException(message);
    }

    BsonDocument body;
    try {
      body = JsonCodec.fromJson(response.body());
    } catch (BsonParseException e) {
      throw new EmbeddingProviderTransientException("Malformed Entra ID token response");
    }
    BsonValue accessToken = body.get("access_token");
    // visible ASCII only: stricter than an HTTP header value, so building the embedding request
    // can never throw an exception that quotes the token
    if (accessToken == null
        || !accessToken.isString()
        || accessToken.asString().getValue().isEmpty()
        || !accessToken.asString().getValue().chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
      throw new EmbeddingProviderTransientException(
          "Entra ID token response has no valid access_token");
    }
    long expiresInMs = expiresInMs(body, now);
    LOG.info(
        "Fetched Microsoft Entra ID token: type={}, expiresInSec={}",
        this.credentials.type(),
        expiresInMs / 1000);
    return new CachedToken(
        accessToken.asString().getValue(),
        now + Math.max(MIN_CACHE_MS, expiresInMs - Math.min(REFRESH_MARGIN_MS, expiresInMs / 2)),
        now + expiresInMs);
  }

  private String readClientSecret() {
    // SecretsParser also rejects files readable by group or others; a local secret file that
    // cannot be read (wrong owner, not UTF-8) will not fix itself, so no error here is transient
    String path = this.credentials.clientSecretFile().orElseThrow();
    try {
      return SecretsParser.readSecretFile(Path.of(path));
    } catch (IllegalArgumentException e) {
      throw new EmbeddingProviderNonTransientException(
          "Invalid entraId.clientSecretFile: " + e.getMessage());
    } catch (IOException e) {
      throw new EmbeddingProviderNonTransientException(
          "Invalid entraId.clientSecretFile: cannot read " + path + ": " + e);
    }
  }

  private String readFederatedToken() {
    // the AKS-projected token is short-lived and not owner-only, so no permission check; it is
    // re-read on every exchange because the kubelet rotates it (an atomic swap, so the file is
    // never briefly missing: any read error is a misconfiguration, not transient)
    String path = this.credentials.federatedTokenFile().orElseThrow();
    try {
      return Files.readString(Path.of(path)).trim();
    } catch (IOException e) {
      throw new EmbeddingProviderNonTransientException(
          "Invalid entraId.federatedTokenFile: cannot read " + path + ": " + e);
    }
  }

  private HttpRequest tokenEndpointRequest(String credentialParams) {
    String body =
        "grant_type=client_credentials&client_id="
            + encode(this.credentials.clientId().orElseThrow())
            + "&scope="
            + encode(this.credentials.scope())
            + "&"
            + credentialParams;
    return HttpRequest.newBuilder()
        .uri(
            URI.create(
                AUTHORITY + this.credentials.tenantId().orElseThrow() + "/oauth2/v2.0/token"))
        .timeout(this.timeout)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
  }

  private HttpRequest imdsRequest() {
    // IMDS takes a resource URI, not a v2 scope
    String scope = this.credentials.scope();
    String resource =
        scope.endsWith(DEFAULT_SCOPE_SUFFIX)
            ? scope.substring(0, scope.length() - DEFAULT_SCOPE_SUFFIX.length())
            : scope;
    String query =
        "api-version="
            + IMDS_API_VERSION
            + "&resource="
            + encode(resource)
            + this.credentials.clientId().map(id -> "&client_id=" + encode(id)).orElse("");
    return HttpRequest.newBuilder()
        .uri(URI.create(IMDS_TOKEN_ENDPOINT + "?" + query))
        .timeout(this.timeout)
        .header("Metadata", "true")
        .GET()
        .build();
  }

  /**
   * Token lifetime from {@code expires_in} (seconds) or else {@code expires_on} (epoch seconds).
   */
  private static long expiresInMs(BsonDocument body, long now) {
    // prefer the absolute expires_on (the token's exp): IMDS hands out its cached token with
    // expires_in counted from issuance, not from now. Entra's v2 endpoint sends only expires_in.
    Optional<Long> expiresOn = numberField(body, "expires_on");
    if (expiresOn.isPresent()) {
      return Math.max(0, expiresOn.get() * 1000 - now);
    }
    Optional<Long> expiresIn = numberField(body, "expires_in");
    if (expiresIn.isPresent()) {
      return Math.max(0, expiresIn.get() * 1000);
    }
    throw new EmbeddingProviderTransientException(
        "Entra ID token response has neither expires_in nor expires_on");
  }

  /** IMDS returns numbers as JSON strings; the token endpoint returns JSON numbers. */
  private static Optional<Long> numberField(BsonDocument body, String name) {
    BsonValue value = body.get(name);
    if (value == null) {
      return Optional.empty();
    }
    if (value.isNumber()) {
      return Optional.of(value.asNumber().longValue());
    }
    if (value.isString()) {
      try {
        return Optional.of(Long.parseLong(value.asString().getValue().trim()));
      } catch (NumberFormatException e) {
        return Optional.empty();
      }
    }
    return Optional.empty();
  }

  /** Entra's {@code error: error_description}, or the raw body when it isn't the usual JSON. */
  private static String describeError(String responseBody) {
    try {
      BsonDocument error = JsonCodec.fromJson(responseBody);
      BsonValue code = error.get("error");
      BsonValue description = error.get("error_description");
      if (code != null && code.isString()) {
        return code.asString().getValue()
            + (description != null && description.isString()
                ? ": " + description.asString().getValue()
                : "");
      }
    } catch (BsonParseException | RuntimeException e) {
      // not JSON; fall through
    }
    return responseBody;
  }

  private static String redact(String message, Optional<String> secret) {
    return secret
        .filter(s -> !s.isEmpty())
        // also the URL-encoded form sent in the request body, which differs for e.g. "~" (%7E)
        .map(s -> message.replace(s, "<REDACTED>").replace(encode(s), "<REDACTED>"))
        .orElse(message);
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }
}
