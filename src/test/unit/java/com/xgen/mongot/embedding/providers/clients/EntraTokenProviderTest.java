package com.xgen.mongot.embedding.providers.clients;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderNonTransientException;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderTransientException;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EntraIdCredentials;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

public class EntraTokenProviderTest {

  private static final String TENANT = "11111111-2222-3333-4444-555555555555";
  private static final String CLIENT_ID = "app-client-id";
  private static final String SECRET = "super-secret-value";

  private final AtomicLong clockMs = new AtomicLong(1_000_000L);

  private static Path secretFile(String content, String permissions) throws IOException {
    Path file = Files.createTempFile("entra-secret", ".txt");
    Files.writeString(file, content + "\n");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
    file.toFile().deleteOnExit();
    return file;
  }

  private static EntraIdCredentials clientSecret(Path secretFile) {
    return new EntraIdCredentials(
        EntraIdCredentials.Type.CLIENT_SECRET,
        Optional.of(TENANT),
        Optional.of(CLIENT_ID),
        Optional.of(secretFile.toString()),
        Optional.empty(),
        EntraIdCredentials.DEFAULT_SCOPE);
  }

  private static HttpResponse<String> response(int status, String body) {
    @SuppressWarnings("unchecked")
    HttpResponse<String> response = mock(HttpResponse.class);
    doReturn(status).when(response).statusCode();
    doReturn(body).when(response).body();
    return response;
  }

  private static String tokenBody(String token, long expiresInSec) {
    return String.format(
        "{\"token_type\":\"Bearer\",\"expires_in\":%d,\"access_token\":\"%s\"}",
        expiresInSec, token);
  }

  /** Mock client answering successive sends with the given responses (last one repeats). */
  @SafeVarargs
  private static HttpClient httpClient(HttpResponse<String>... responses) throws Exception {
    HttpClient client = mock(HttpClient.class);
    Object[] futures = new Object[responses.length];
    for (int i = 0; i < responses.length; i++) {
      futures[i] = CompletableFuture.completedFuture(responses[i]);
    }
    doReturn(futures[0], Arrays.copyOfRange(futures, 1, futures.length))
        .when(client)
        .sendAsync(any(HttpRequest.class), any());
    return client;
  }

  private EntraTokenProvider provider(EntraIdCredentials credentials, HttpClient httpClient) {
    return new EntraTokenProvider(credentials, httpClient, this.clockMs::get);
  }

  private static List<HttpRequest> sentRequests(HttpClient client, int count) throws Exception {
    ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
    verify(client, times(count)).sendAsync(captor.capture(), any());
    return captor.getAllValues();
  }

  @Test
  public void getToken_clientSecret_postsClientCredentialsGrantAndCaches() throws Exception {
    HttpClient client = httpClient(response(200, tokenBody("tok-1", 3599)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThat(provider.getToken()).isEqualTo("tok-1");
    assertThat(provider.getToken()).isEqualTo("tok-1");

    HttpRequest request = sentRequests(client, 1).get(0);
    assertThat(request.method()).isEqualTo("POST");
    assertThat(request.uri().toString())
        .isEqualTo("https://login.microsoftonline.com/" + TENANT + "/oauth2/v2.0/token");
    assertThat(request.headers().firstValue("Content-Type"))
        .hasValue("application/x-www-form-urlencoded");
    String body = requestBody(request);
    assertThat(body).contains("grant_type=client_credentials");
    assertThat(body).contains("client_id=" + CLIENT_ID);
    assertThat(body).contains("scope=https%3A%2F%2Fai.azure.com%2F.default");
    assertThat(body).contains("client_secret=" + SECRET);
    // the secret file ends with a newline, which must be trimmed
    assertThat(body).doesNotContain("%0A");
  }

  @Test
  public void getToken_longLivedToken_refreshesFiveMinutesBeforeExpiry() throws Exception {
    HttpClient client =
        httpClient(
            response(200, tokenBody("tok-1", 3600)), response(200, tokenBody("tok-2", 3600)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThat(provider.getToken()).isEqualTo("tok-1");
    this.clockMs.addAndGet(Duration.ofMinutes(55).toMillis() - 1);
    assertThat(provider.getToken()).isEqualTo("tok-1");
    this.clockMs.addAndGet(1);
    assertThat(provider.getToken()).isEqualTo("tok-2");
    sentRequests(client, 2);
  }

  @Test
  public void getToken_shortLivedToken_refreshesAtHalfLife() throws Exception {
    HttpClient client =
        httpClient(response(200, tokenBody("tok-1", 300)), response(200, tokenBody("tok-2", 300)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThat(provider.getToken()).isEqualTo("tok-1");
    this.clockMs.addAndGet(Duration.ofSeconds(150).toMillis() - 1);
    assertThat(provider.getToken()).isEqualTo("tok-1");
    this.clockMs.addAndGet(1);
    assertThat(provider.getToken()).isEqualTo("tok-2");
  }

  @Test
  public void getToken_zeroLifetimeToken_cachesThirtySeconds() throws Exception {
    HttpClient client =
        httpClient(response(200, tokenBody("tok-1", 0)), response(200, tokenBody("tok-2", 0)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThat(provider.getToken()).isEqualTo("tok-1");
    this.clockMs.addAndGet(Duration.ofSeconds(30).toMillis() - 1);
    assertThat(provider.getToken()).isEqualTo("tok-1");
    this.clockMs.addAndGet(1);
    assertThat(provider.getToken()).isEqualTo("tok-2");
  }

  @Test
  public void invalidate_cachedToken_forcesNewFetch() throws Exception {
    HttpClient client =
        httpClient(
            response(200, tokenBody("tok-1", 3600)), response(200, tokenBody("tok-2", 3600)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThat(provider.getToken()).isEqualTo("tok-1");
    provider.invalidate("tok-1");
    assertThat(provider.getToken()).isEqualTo("tok-2");
  }

  @Test
  public void invalidate_alreadyReplacedToken_keepsCurrentToken() throws Exception {
    HttpClient client =
        httpClient(
            response(200, tokenBody("tok-1", 3600)), response(200, tokenBody("tok-2", 3600)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    provider.getToken();
    provider.invalidate("tok-1");
    provider.getToken();
    // a second request that was also rejected with tok-1 must not evict tok-2
    provider.invalidate("tok-1");

    assertThat(provider.getToken()).isEqualTo("tok-2");
    sentRequests(client, 2);
  }

  @Test
  public void getToken_refreshFailsWhileTokenValid_returnsCachedToken() throws Exception {
    HttpClient client =
        httpClient(response(200, tokenBody("tok-1", 3600)), response(503, "unavailable"));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    provider.getToken();
    this.clockMs.addAndGet(Duration.ofMinutes(55).toMillis());

    assertThat(provider.getToken()).isEqualTo("tok-1");
    // the failed refresh is retried after 30 s, not on every call
    assertThat(provider.getToken()).isEqualTo("tok-1");
    sentRequests(client, 2);
  }

  @Test
  public void getToken_refreshRejectedWhileTokenValid_returnsCachedTokenUntilExpiry()
      throws Exception {
    HttpClient client =
        httpClient(
            response(200, tokenBody("tok-1", 3600)),
            response(401, "{\"error\":\"invalid_client\"}"));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    provider.getToken();
    this.clockMs.addAndGet(Duration.ofMinutes(55).toMillis());

    ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(EntraTokenProvider.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    try {
      // e.g. a rotated secret that Entra does not accept: the cached token still works
      assertThat(provider.getToken()).isEqualTo("tok-1");
    } finally {
      logger.detachAppender(logs);
    }
    // embeddings keep working, so the log must say loudly when the credentials stop working
    assertThat(logs.list).hasSize(1);
    assertThat(logs.list.get(0).getLevel()).isEqualTo(Level.ERROR);
    assertThat(logs.list.get(0).getFormattedMessage())
        .contains("expires at " + Instant.ofEpochMilli(1_000_000L + 3_600_000L));

    this.clockMs.addAndGet(Duration.ofMinutes(5).toMillis());
    assertThrows(EmbeddingProviderNonTransientException.class, provider::getToken);
  }

  @Test
  public void getToken_refreshFailsAfterFullTimeout_waitsBeforeNextRefresh() throws Exception {
    HttpClient client = mock(HttpClient.class);
    doReturn(CompletableFuture.completedFuture(response(200, tokenBody("tok-1", 3600))))
        .doAnswer(
            invocation -> {
              // this refresh uses its whole 30 s timeout before failing
              this.clockMs.addAndGet(Duration.ofSeconds(30).toMillis());
              return CompletableFuture.completedFuture(response(503, "unavailable"));
            })
        .when(client)
        .sendAsync(any(HttpRequest.class), any());
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    provider.getToken();
    this.clockMs.addAndGet(Duration.ofMinutes(55).toMillis());

    assertThat(provider.getToken()).isEqualTo("tok-1");
    assertThat(provider.getToken()).isEqualTo("tok-1");
    sentRequests(client, 2);
  }

  @Test
  public void getToken_tokenExpiresDuringFailedRefresh_throwsTransient() throws Exception {
    HttpClient client = mock(HttpClient.class);
    doReturn(CompletableFuture.completedFuture(response(200, tokenBody("tok-1", 3600))))
        .doAnswer(
            invocation -> {
              this.clockMs.addAndGet(Duration.ofSeconds(30).toMillis());
              return CompletableFuture.completedFuture(response(503, "unavailable"));
            })
        .when(client)
        .sendAsync(any(HttpRequest.class), any());
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    provider.getToken();
    this.clockMs.addAndGet(Duration.ofSeconds(3600 - 10).toMillis());

    assertThrows(EmbeddingProviderTransientException.class, provider::getToken);
  }

  @Test
  public void getToken_stalledTokenResponse_timesOutAndCancelsRequest() throws Exception {
    CompletableFuture<HttpResponse<String>> stalled = new CompletableFuture<>();
    HttpClient client = mock(HttpClient.class);
    doReturn(stalled).when(client).sendAsync(any(HttpRequest.class), any());
    EntraTokenProvider provider =
        new EntraTokenProvider(
            clientSecret(secretFile(SECRET, "rw-------")),
            client,
            this.clockMs::get,
            Duration.ofMillis(50));

    EmbeddingProviderTransientException e =
        assertThrows(EmbeddingProviderTransientException.class, provider::getToken);

    assertThat(e).hasMessageThat().contains("timed out");
    assertThat(stalled.isCancelled()).isTrue();
  }

  @Test
  public void getToken_refreshInProgressWithValidToken_otherCallersUseCachedToken()
      throws Exception {
    CompletableFuture<HttpResponse<String>> stalled = new CompletableFuture<>();
    CountDownLatch refreshStarted = new CountDownLatch(1);
    HttpClient client = mock(HttpClient.class);
    doReturn(CompletableFuture.completedFuture(response(200, tokenBody("tok-1", 3600))))
        .doAnswer(
            invocation -> {
              refreshStarted.countDown();
              return stalled;
            })
        .when(client)
        .sendAsync(any(HttpRequest.class), any());
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);
    provider.getToken();
    this.clockMs.addAndGet(Duration.ofMinutes(55).toMillis());

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<String> refreshing = pool.submit(provider::getToken);
      assertThat(refreshStarted.await(5, TimeUnit.SECONDS)).isTrue();

      // does not wait for the stalled refresh
      assertThat(pool.submit(provider::getToken).get(1, TimeUnit.SECONDS)).isEqualTo("tok-1");

      stalled.complete(response(503, "unavailable"));
      assertThat(refreshing.get(5, TimeUnit.SECONDS)).isEqualTo("tok-1");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void invalidate_duringRefreshReturningRejectedToken_forcesNewFetch() throws Exception {
    CompletableFuture<HttpResponse<String>> stalled = new CompletableFuture<>();
    CountDownLatch refreshStarted = new CountDownLatch(1);
    HttpResponse<String> first = response(200, tokenBody("tok-1", 3600));
    HttpResponse<String> replayed = response(200, tokenBody("tok-1", 3600));
    HttpResponse<String> fresh = response(200, tokenBody("tok-2", 3600));
    HttpClient client = mock(HttpClient.class);
    doReturn(CompletableFuture.completedFuture(first))
        .doAnswer(
            invocation -> {
              refreshStarted.countDown();
              return stalled;
            })
        .doReturn(CompletableFuture.completedFuture(fresh))
        .when(client)
        .sendAsync(any(HttpRequest.class), any());
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);
    provider.getToken();
    this.clockMs.addAndGet(Duration.ofMinutes(55).toMillis());

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<String> refreshing = pool.submit(provider::getToken);
      assertThat(refreshStarted.await(5, TimeUnit.SECONDS)).isTrue();

      // a 401 on tok-1 arrives while the refresh is in flight: invalidate waits for it
      Thread invalidating = new Thread(() -> provider.invalidate("tok-1"));
      invalidating.setDaemon(true);
      invalidating.start();
      awaitWaitingOrDone(invalidating);
      assertThat(invalidating.isAlive()).isTrue();

      // the refresh gets the rejected token back, as a replaying token endpoint would
      stalled.complete(replayed);
      assertThat(refreshing.get(5, TimeUnit.SECONDS)).isEqualTo("tok-1");
      invalidating.join(5_000);
      assertThat(invalidating.isAlive()).isFalse();

      assertThat(provider.getToken()).isEqualTo("tok-2");
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * Waits until {@code thread} parks (here: on the fetch lock) or finishes, so the caller can tell
   * "blocked" apart from "not started yet".
   */
  private static void awaitWaitingOrDone(Thread thread) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (thread.isAlive()
        && thread.getState() != Thread.State.WAITING
        && System.nanoTime() < deadline) {
      Thread.sleep(1);
    }
  }

  @Test
  public void getToken_refreshFailsAfterExpiry_throwsTransient() throws Exception {
    HttpClient client =
        httpClient(response(200, tokenBody("tok-1", 3600)), response(503, "unavailable"));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    provider.getToken();
    this.clockMs.addAndGet(Duration.ofMinutes(60).toMillis());

    assertThrows(EmbeddingProviderTransientException.class, provider::getToken);
  }

  @Test
  public void getToken_clientSecret_rereadsRotatedSecretFile() throws Exception {
    Path file = secretFile("old-secret", "rw-------");
    HttpClient client = httpClient(response(200, tokenBody("tok", 3600)));
    EntraTokenProvider provider = provider(clientSecret(file), client);

    provider.getToken();
    Files.writeString(file, "new-secret");
    provider.invalidate("tok");
    provider.getToken();

    List<HttpRequest> requests = sentRequests(client, 2);
    assertThat(requestBody(requests.get(0))).contains("client_secret=old-secret");
    assertThat(requestBody(requests.get(1))).contains("client_secret=new-secret");
  }

  @Test
  public void getToken_secretFileReadableByOthers_throwsNonTransient() throws Exception {
    HttpClient client = httpClient(response(200, tokenBody("tok", 3600)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-r--r--")), client);

    EmbeddingProviderNonTransientException e =
        assertThrows(EmbeddingProviderNonTransientException.class, provider::getToken);
    assertThat(e).hasMessageThat().contains("clientSecretFile");
    sentRequests(client, 0);
  }

  @Test
  public void getToken_unreadableSecretFile_throwsNonTransient() throws Exception {
    // owner-only, so it passes the permission check, but the content is not UTF-8
    Path file = secretFile(SECRET, "rw-------");
    Files.write(file, new byte[] {(byte) 0xff, (byte) 0xfe});
    HttpClient client = httpClient(response(200, tokenBody("tok", 3600)));
    EntraTokenProvider provider = provider(clientSecret(file), client);

    EmbeddingProviderNonTransientException e =
        assertThrows(EmbeddingProviderNonTransientException.class, provider::getToken);

    assertThat(e).hasMessageThat().contains("clientSecretFile");
    assertThat(e).hasMessageThat().contains(file.toString());
    sentRequests(client, 0);
  }

  @Test
  public void getToken_workloadIdentityMissingTokenFile_throwsNonTransient() throws Exception {
    EntraIdCredentials credentials =
        new EntraIdCredentials(
            EntraIdCredentials.Type.WORKLOAD_IDENTITY,
            Optional.of(TENANT),
            Optional.of(CLIENT_ID),
            Optional.empty(),
            Optional.of("/nonexistent/azure-identity-token"),
            EntraIdCredentials.DEFAULT_SCOPE);
    HttpClient client = httpClient(response(200, tokenBody("tok", 3600)));
    EntraTokenProvider provider = provider(credentials, client);

    EmbeddingProviderNonTransientException e =
        assertThrows(EmbeddingProviderNonTransientException.class, provider::getToken);

    assertThat(e).hasMessageThat().contains("federatedTokenFile");
    assertThat(e).hasMessageThat().contains("/nonexistent/azure-identity-token");
    sentRequests(client, 0);
  }

  @Test
  public void getToken_workloadIdentity_sendsFederatedTokenAsClientAssertion() throws Exception {
    Path tokenFile = Files.createTempFile("federated", ".jwt");
    tokenFile.toFile().deleteOnExit();
    Files.writeString(tokenFile, "k8s-jwt-1\n");
    EntraIdCredentials credentials =
        new EntraIdCredentials(
            EntraIdCredentials.Type.WORKLOAD_IDENTITY,
            Optional.of(TENANT),
            Optional.of(CLIENT_ID),
            Optional.empty(),
            Optional.of(tokenFile.toString()),
            EntraIdCredentials.DEFAULT_SCOPE);
    HttpClient client = httpClient(response(200, tokenBody("tok", 3600)));
    EntraTokenProvider provider = provider(credentials, client);

    provider.getToken();
    Files.writeString(tokenFile, "k8s-jwt-2");
    provider.invalidate("tok");
    provider.getToken();

    List<HttpRequest> requests = sentRequests(client, 2);
    String first = requestBody(requests.get(0));
    assertThat(first)
        .contains(
            "client_assertion_type=urn%3Aietf%3Aparams%3Aoauth"
                + "%3Aclient-assertion-type%3Ajwt-bearer");
    assertThat(first).contains("client_assertion=k8s-jwt-1");
    assertThat(first).doesNotContain("client_secret");
    // the federated token file is re-read on every exchange
    assertThat(requestBody(requests.get(1))).contains("client_assertion=k8s-jwt-2");
  }

  @Test
  public void getToken_managedIdentity_callsImdsAndParsesStringExpiresOn() throws Exception {
    long nowSec = this.clockMs.get() / 1000;
    String imdsBody =
        String.format(
            "{\"access_token\":\"mi-tok\",\"expires_in\":\"3599\",\"expires_on\":\"%d\","
                + "\"resource\":\"https://ai.azure.com\",\"token_type\":\"Bearer\"}",
            nowSec + 3599);
    EntraIdCredentials credentials =
        new EntraIdCredentials(
            EntraIdCredentials.Type.MANAGED_IDENTITY,
            Optional.empty(),
            Optional.of("user-assigned-id"),
            Optional.empty(),
            Optional.empty(),
            EntraIdCredentials.DEFAULT_SCOPE);
    HttpClient client = httpClient(response(200, imdsBody));
    EntraTokenProvider provider = provider(credentials, client);

    assertThat(provider.getToken()).isEqualTo("mi-tok");
    this.clockMs.addAndGet(Duration.ofMinutes(50).toMillis());
    assertThat(provider.getToken()).isEqualTo("mi-tok");

    HttpRequest request = sentRequests(client, 1).get(0);
    assertThat(request.method()).isEqualTo("GET");
    assertThat(request.uri().toString())
        .isEqualTo(
            "http://169.254.169.254/metadata/identity/oauth2/token?api-version=2018-02-01"
                + "&resource=https%3A%2F%2Fai.azure.com&client_id=user-assigned-id");
    assertThat(request.headers().firstValue("Metadata")).hasValue("true");
  }

  @Test
  public void getToken_expiresInAndExpiresOn_prefersExpiresOn() throws Exception {
    // IMDS returns its cached token with expires_in counted from issuance
    long nowSec = this.clockMs.get() / 1000;
    HttpClient client =
        httpClient(
            response(
                200,
                String.format(
                    "{\"access_token\":\"t\",\"expires_in\":86400,\"expires_on\":%d}",
                    nowSec + 3600)),
            response(200, tokenBody("t2", 3600)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    provider.getToken();
    this.clockMs.addAndGet(Duration.ofMinutes(55).toMillis());

    assertThat(provider.getToken()).isEqualTo("t2");
  }

  @Test
  public void getToken_onlyExpiresOn_usesIt() throws Exception {
    long nowSec = this.clockMs.get() / 1000;
    HttpClient client =
        httpClient(
            response(
                200, String.format("{\"access_token\":\"t\",\"expires_on\":%d}", nowSec + 600)),
            response(200, tokenBody("t2", 3600)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    provider.getToken();
    this.clockMs.addAndGet(Duration.ofSeconds(301).toMillis());
    assertThat(provider.getToken()).isEqualTo("t2");
  }

  @Test
  public void getToken_badClientSecret400_throwsNonTransientWithoutSecret() throws Exception {
    String errorBody =
        "{\"error\":\"invalid_client\",\"error_description\":\"AADSTS7000215: Invalid client"
            + " secret provided: "
            + SECRET
            + "\"}";
    HttpClient client = httpClient(response(400, errorBody));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    EmbeddingProviderNonTransientException e =
        assertThrows(EmbeddingProviderNonTransientException.class, provider::getToken);
    assertThat(e).hasMessageThat().contains("invalid_client");
    assertThat(e).hasMessageThat().contains("HTTP 400");
    assertThat(e).hasMessageThat().doesNotContain(SECRET);
  }

  @Test
  public void getToken_errorPageEchoingEncodedSecret_throwsWithoutSecret() throws Exception {
    String secret = "abc~def";
    HttpClient client =
        httpClient(response(400, "<html>bad request: client_secret=abc%7Edef</html>"));
    EntraTokenProvider provider = provider(clientSecret(secretFile(secret, "rw-------")), client);

    EmbeddingProviderNonTransientException e =
        assertThrows(EmbeddingProviderNonTransientException.class, provider::getToken);

    assertThat(e).hasMessageThat().contains("HTTP 400");
    assertThat(e).hasMessageThat().doesNotContain("abc%7Edef");
  }

  @Test
  public void getToken_workloadIdentityErrorPageEchoingAssertion_throwsWithoutAssertion()
      throws Exception {
    String assertion = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJtb25nb3QifQ.c2lnbmF0dXJl";
    Path tokenFile = Files.createTempFile("federated", ".jwt");
    tokenFile.toFile().deleteOnExit();
    Files.writeString(tokenFile, assertion);
    EntraIdCredentials credentials =
        new EntraIdCredentials(
            EntraIdCredentials.Type.WORKLOAD_IDENTITY,
            Optional.of(TENANT),
            Optional.of(CLIENT_ID),
            Optional.empty(),
            Optional.of(tokenFile.toString()),
            EntraIdCredentials.DEFAULT_SCOPE);
    HttpClient client =
        httpClient(response(400, "<html>bad request: client_assertion=" + assertion + "</html>"));
    EntraTokenProvider provider = provider(credentials, client);

    EmbeddingProviderNonTransientException e =
        assertThrows(EmbeddingProviderNonTransientException.class, provider::getToken);

    assertThat(e).hasMessageThat().contains("HTTP 400");
    assertThat(e).hasMessageThat().doesNotContain(assertion);
  }

  @Test
  public void getToken_serviceUnavailable503_throwsTransient() throws Exception {
    HttpClient client = httpClient(response(503, "unavailable"));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThrows(EmbeddingProviderTransientException.class, provider::getToken);
  }

  @Test
  public void getToken_imdsIdentityNotReady404_throwsTransient() throws Exception {
    // IMDS answers 404 while a newly assigned identity is still being provisioned
    HttpClient client = httpClient(response(404, "{\"error\":\"not_found\"}"));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThrows(EmbeddingProviderTransientException.class, provider::getToken);
  }

  @Test
  public void getToken_ioError_throwsTransient() throws Exception {
    HttpClient client = mock(HttpClient.class);
    doReturn(CompletableFuture.failedFuture(new IOException("connection refused")))
        .when(client)
        .sendAsync(any(HttpRequest.class), any());
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThrows(EmbeddingProviderTransientException.class, provider::getToken);
  }

  @Test
  public void getToken_responseWithoutAccessToken_throwsTransient() throws Exception {
    HttpClient client = httpClient(response(200, "{\"expires_in\":3600}"));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    assertThrows(EmbeddingProviderTransientException.class, provider::getToken);
  }

  @Test
  public void getToken_accessTokenWithNewline_throwsTransientWithoutToken() throws Exception {
    HttpClient client = httpClient(response(200, tokenBody("tok-head\\ntok-tail", 3600)));
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    EmbeddingProviderTransientException e =
        assertThrows(EmbeddingProviderTransientException.class, provider::getToken);

    assertThat(e).hasMessageThat().doesNotContain("tok-head");
    assertThat(e).hasMessageThat().doesNotContain("tok-tail");
  }

  @Test
  public void getToken_concurrentCallers_fetchOnce() throws Exception {
    HttpClient client = mock(HttpClient.class);
    HttpResponse<String> ok = response(200, tokenBody("tok", 3600));
    doAnswer(
            invocation -> {
              Thread.sleep(100);
              return CompletableFuture.completedFuture(ok);
            })
        .when(client)
        .sendAsync(any(HttpRequest.class), any());
    EntraTokenProvider provider = provider(clientSecret(secretFile(SECRET, "rw-------")), client);

    ExecutorService pool = Executors.newFixedThreadPool(8);

    List<Future<String>> results;
    try {
      results =
          pool.invokeAll(
              Collections.<Callable<String>>nCopies(8, provider::getToken), 5, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }

    assertThat(results.stream().map(Future::resultNow).toList())
        .containsExactlyElementsIn(Collections.nCopies(8, "tok"));
    sentRequests(client, 1);
  }

  @Test
  public void getToken_concurrentCallersWithoutToken_shareOneFailedFetch() throws Exception {
    HttpClient client = mock(HttpClient.class);
    doAnswer(invocation -> new CompletableFuture<HttpResponse<String>>())
        .when(client)
        .sendAsync(any(HttpRequest.class), any());
    EntraTokenProvider provider =
        new EntraTokenProvider(
            clientSecret(secretFile(SECRET, "rw-------")),
            client,
            this.clockMs::get,
            Duration.ofMillis(500));

    int callers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(callers);
    long start = System.nanoTime();
    List<Future<Long>> results;
    try {
      results =
          pool.invokeAll(
              Collections.<Callable<Long>>nCopies(
                  callers,
                  () -> {
                    assertThrows(EmbeddingProviderTransientException.class, provider::getToken);
                    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                  }),
              30,
              TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }

    // callers queued behind a fetch that timed out must get its failure, not run their own
    // fetch one after another (8 x 500 ms here, 8 x 30 s with the real timeout)
    List<Long> failedAtMs = results.stream().map(Future::resultNow).sorted().toList();
    assertWithMessage("failure times, ms: %s", failedAtMs)
        .that(failedAtMs.get(callers - 1))
        .isLessThan(1500L);
    sentRequests(client, 1);
  }

  private static String requestBody(HttpRequest request) throws Exception {
    HttpRequest.BodyPublisher publisher = request.bodyPublisher().orElseThrow();
    StringBuilder sb = new StringBuilder();
    CountDownLatch latch = new CountDownLatch(1);
    publisher.subscribe(
        new Flow.Subscriber<ByteBuffer>() {
          @Override
          public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
          }

          @Override
          public void onNext(ByteBuffer item) {
            sb.append(StandardCharsets.UTF_8.decode(item));
          }

          @Override
          public void onError(Throwable throwable) {
            latch.countDown();
          }

          @Override
          public void onComplete() {
            latch.countDown();
          }
        });
    latch.await(5, TimeUnit.SECONDS);
    return sb.toString();
  }
}
