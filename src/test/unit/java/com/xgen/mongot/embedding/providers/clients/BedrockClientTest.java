package com.xgen.mongot.embedding.providers.clients;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import com.xgen.mongot.embedding.EmbeddingRequestContext;
import com.xgen.mongot.embedding.VectorOrError;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderNonTransientException;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderRateLimitException;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderTransientException;
import com.xgen.mongot.embedding.providers.configs.BedrockApiSchema;
import com.xgen.mongot.embedding.providers.configs.EmbeddingModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.BedrockEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.BedrockModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EmbeddingProvider;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.ServiceTier;
import com.xgen.mongot.index.definition.quantization.VectorAutoEmbedQuantization;
import com.xgen.mongot.metrics.MetricsFactory;
import com.xgen.mongot.util.bson.FloatVector;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.bson.BsonDocument;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

public class BedrockClientTest {

  private final ListAppender<ILoggingEvent> log = new ListAppender<>();

  @Before
  public void captureLog() {
    this.log.start();
    bedrockLogger().addAppender(this.log);
  }

  @After
  public void releaseLog() {
    bedrockLogger().detachAppender(this.log);
  }

  private static ch.qos.logback.classic.Logger bedrockLogger() {
    return (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(BedrockClient.class);
  }

  /** Everything BedrockClient logged at WARN during the test, one line per event. */
  private String loggedWarnings() {
    return this.log.list.stream()
        .filter(event -> event.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .collect(Collectors.joining("\n"));
  }

  private static final EmbeddingServiceConfig.ErrorHandlingConfig RETRY_CONFIG =
      new EmbeddingServiceConfig.ErrorHandlingConfig(3, 10L, 10L, 0.1);

  private static final String ACCESS_KEY = "AKIDEXAMPLE";
  private static final String SECRET_KEY = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY";
  private static final String SESSION_TOKEN = "session-token-value";
  private static final String API_KEY = "bedrock-api-key-value";
  private static final String MODEL_ID = "amazon.titan-embed-text-v2:0";

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-11-12T10:15:30Z"), ZoneOffset.UTC);

  private static final String US_EAST_1_INVOKE_URL =
      "https://bedrock-runtime.us-east-1.amazonaws.com/model/amazon.titan-embed-text-v2%3A0/invoke";

  // the smallest size Titan v2 offers; the client refuses anything it doesn't
  private static final int DIMS = 256;

  private static final String OK_BODY =
      "{\"embedding\": [0.1, 0.2" + ", 0".repeat(DIMS - 2) + "], \"inputTextTokenCount\": 4}";

  private static EmbeddingRequestContext context(int dims) {
    return new EmbeddingRequestContext(
        "testdb", "testIndex", "testCollection", dims, VectorAutoEmbedQuantization.FLOAT);
  }

  private static BedrockEmbeddingCredentials staticKeys() {
    return new BedrockEmbeddingCredentials(
        Optional.of(ACCESS_KEY), Optional.of(SECRET_KEY), Optional.empty(), Optional.empty());
  }

  private static BedrockEmbeddingCredentials sessionKeys() {
    return new BedrockEmbeddingCredentials(
        Optional.of(ACCESS_KEY),
        Optional.of(SECRET_KEY),
        Optional.of(SESSION_TOKEN),
        Optional.empty());
  }

  private static BedrockEmbeddingCredentials apiKey(String key) {
    return new BedrockEmbeddingCredentials(
        Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(key));
  }

  private static BedrockModelConfig modelConfig(
      Optional<String> modelId, Optional<String> region, Optional<Boolean> normalize) {
    return new BedrockModelConfig(
        modelId,
        region,
        Optional.of(DIMS),
        Optional.of(8),
        Optional.of(65_536),
        Optional.of(VectorAutoEmbedQuantization.FLOAT),
        normalize);
  }

  private static BedrockModelConfig defaultModelConfig() {
    return modelConfig(Optional.of(MODEL_ID), Optional.of("us-east-1"), Optional.empty());
  }

  private static EmbeddingModelConfig bedrockModel(
      BedrockModelConfig modelConfig,
      BedrockEmbeddingCredentials credentials,
      Optional<String> endpoint) {
    EmbeddingServiceConfig.EmbeddingConfig config =
        new EmbeddingServiceConfig.EmbeddingConfig(
            Optional.empty(),
            modelConfig,
            RETRY_CONFIG,
            credentials,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            true,
            endpoint,
            false,
            Optional.empty());
    return EmbeddingModelConfig.create(
        "titan-embed-text-v2", EmbeddingProvider.AWS_BEDROCK, config);
  }

  private static EmbeddingModelConfig bedrockModel(BedrockEmbeddingCredentials credentials) {
    return bedrockModel(defaultModelConfig(), credentials, Optional.empty());
  }

  /** Stands in for the default credential chain in tests that must not touch it. */
  private static AwsCredentialsProvider noDefaultCredentials() {
    throw new AssertionError("default credential chain must not be consulted");
  }

  /** Stands in for the default region chain in tests that must not touch it. */
  private static String noDefaultRegion() {
    throw new AssertionError("default region chain must not be consulted");
  }

  private static BedrockClient newClient(
      EmbeddingModelConfig model,
      Supplier<AwsCredentialsProvider> defaultCredentials,
      Supplier<String> defaultRegion,
      SimpleMeterRegistry registry) {
    return newClient(model, defaultCredentials, defaultRegion, registry, CLOCK);
  }

  private static BedrockClient newClient(
      EmbeddingModelConfig model,
      Supplier<AwsCredentialsProvider> defaultCredentials,
      Supplier<String> defaultRegion,
      SimpleMeterRegistry registry,
      Clock clock) {
    return new BedrockClient(
        model,
        ServiceTier.QUERY,
        model.query(),
        new MetricsFactory("embeddingClient", registry, Tags.empty()),
        Optional.empty(),
        defaultCredentials,
        defaultRegion,
        clock);
  }

  private static BedrockClient newClient(EmbeddingModelConfig model) {
    return newClient(
        model,
        BedrockClientTest::noDefaultCredentials,
        BedrockClientTest::noDefaultRegion,
        new SimpleMeterRegistry());
  }

  /** A clock the test moves by hand. */
  private static final class ManualClock extends Clock {
    private final AtomicReference<Instant> now = new AtomicReference<>(CLOCK.instant());

    void advance(Duration duration) {
      this.now.updateAndGet(instant -> instant.plus(duration));
    }

    @Override
    public Instant instant() {
      return this.now.get();
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException();
    }
  }

  /** Typed matcher, so stubbing {@code sendAsync} needs no unchecked conversion. */
  private static HttpResponse.BodyHandler<String> anyBodyHandler() {
    return any();
  }

  // mock() of a generic interface can't be expressed without the raw class
  @SuppressWarnings("unchecked")
  private static HttpResponse<String> response(int status, String body, String errorType) {
    HttpResponse<String> mockResponse = mock(HttpResponse.class);
    doReturn(status).when(mockResponse).statusCode();
    doReturn(body).when(mockResponse).body();
    Map<String, List<String>> headers =
        errorType.isEmpty() ? Map.of() : Map.of("x-amzn-errortype", List.of(errorType));
    doReturn(HttpHeaders.of(headers, (name, value) -> true)).when(mockResponse).headers();
    return mockResponse;
  }

  private static HttpResponse<String> ok() {
    return response(200, OK_BODY, "");
  }

  /** An HttpClient whose answer depends on the request's {@code inputText}. */
  private static HttpClient httpClient(
      Function<String, CompletableFuture<HttpResponse<String>>> byInputText) throws Exception {
    HttpClient mockClient = mock(HttpClient.class);
    doAnswer(
            invocation -> {
              HttpRequest request = invocation.getArgument(0);
              String inputText =
                  BsonDocument.parse(requestBody(request)).getString("inputText").getValue();
              return byInputText.apply(inputText);
            })
        .when(mockClient)
        .sendAsync(any(HttpRequest.class), anyBodyHandler());
    doReturn(true).when(mockClient).awaitTermination(any(Duration.class));
    return mockClient;
  }

  private static HttpClient httpClientReturning(HttpResponse<String> response) throws Exception {
    return httpClient(ignored -> CompletableFuture.completedFuture(response));
  }

  private static HttpClient httpClientFailing(Throwable failure) throws Exception {
    return httpClient(ignored -> CompletableFuture.failedFuture(failure));
  }

  private static BedrockClient clientReturning(HttpResponse<String> response) throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    BedrockClient.injectHttpClient(client, httpClientReturning(response));
    return client;
  }

  private static float[] floats(VectorOrError result) {
    return ((FloatVector) result.vector.orElseThrow()).getFloatVector();
  }

  private static List<HttpRequest> captureRequests(HttpClient httpClient, int count) {
    ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
    verify(httpClient, times(count))
        .sendAsync(captor.capture(), anyBodyHandler());
    return captor.getAllValues();
  }

  private static HttpRequest captureRequest(HttpClient httpClient) {
    return captureRequests(httpClient, 1).get(0);
  }

  private static String header(HttpRequest request, String name) {
    return request.headers().firstValue(name).orElseThrow();
  }

  private static BedrockClient meteredClientReturning(
      HttpResponse<String> response, SimpleMeterRegistry registry) throws Exception {
    BedrockClient client =
        newClient(
            bedrockModel(staticKeys()),
            BedrockClientTest::noDefaultCredentials,
            BedrockClientTest::noDefaultRegion,
            registry);
    BedrockClient.injectHttpClient(client, httpClientReturning(response));
    return client;
  }

  /** Counters named {@code name}, whatever prefix the MetricsFactory adds. */
  private static List<Counter> counters(SimpleMeterRegistry registry, String name) {
    return registry.getMeters().stream()
        .filter(meter -> meter.getId().getName().endsWith(name))
        .map(Counter.class::cast)
        .toList();
  }

  private static double count(SimpleMeterRegistry registry, String name, String tag, String value) {
    return counters(registry, name).stream()
        .filter(counter -> value.equals(counter.getId().getTag(tag)))
        .mapToDouble(Counter::count)
        .sum();
  }

  // ---- request shape ----

  @Test
  public void embed_staticKeys_signsRequestToRegionalEndpoint() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    List<VectorOrError> results = client.embed(List.of("hello"), context(DIMS));

    assertEquals(1, results.size());
    assertEquals(0.2f, floats(results.get(0))[1], 1e-6f);
    HttpRequest request = captureRequest(http);
    assertEquals("POST", request.method());
    // without it the JDK client waits for headers forever, and a hung request keeps its permit
    assertEquals(Optional.of(Duration.ofSeconds(60)), request.timeout());
    // ':' in the model id is escaped in the path
    assertEquals(
        US_EAST_1_INVOKE_URL,
        request.uri().toString());
    assertEquals("application/json", header(request, "Content-Type"));
    assertEquals("application/json", header(request, "Accept"));
    assertEquals("20261112T101530Z", header(request, "X-Amz-Date"));
    assertTrue(request.headers().firstValue("X-Amz-Security-Token").isEmpty());
    String authorization = header(request, "Authorization");
    assertTrue(
        authorization,
        authorization.startsWith(
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261112/us-east-1/bedrock/aws4_request, "));
    assertEquals(
        BsonDocument.parse("{inputText: 'hello', dimensions: 256}"),
        BsonDocument.parse(requestBody(request)));
  }

  @Test
  public void embed_staticKeys_signatureMatchesIndependentSigV4() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    client.embed(List.of("héllo \"wörld\""), context(DIMS));

    assertSignatureValid(captureRequest(http), SECRET_KEY, "us-east-1");
  }

  @Test
  public void embed_sessionToken_sentAndSigned() throws Exception {
    BedrockClient client = newClient(bedrockModel(sessionKeys()));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    client.embed(List.of("hello"), context(DIMS));

    HttpRequest request = captureRequest(http);
    assertEquals(SESSION_TOKEN, header(request, "X-Amz-Security-Token"));
    assertTrue(header(request, "Authorization").contains("x-amz-security-token"));
    assertSignatureValid(request, SECRET_KEY, "us-east-1");
  }

  @Test
  public void embed_apiKey_sendsBearerAndDoesNotSign() throws Exception {
    BedrockClient client = newClient(bedrockModel(apiKey(API_KEY)));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    client.embed(List.of("hello"), context(DIMS));

    HttpRequest request = captureRequest(http);
    assertEquals("Bearer " + API_KEY, header(request, "Authorization"));
    assertTrue(request.headers().firstValue("X-Amz-Date").isEmpty());
    assertEquals("application/json", header(request, "Content-Type"));
    assertEquals(
        US_EAST_1_INVOKE_URL,
        request.uri().toString());
  }

  @Test
  public void embed_apiKeyWithExplicitEndpoint_needsNoRegion() throws Exception {
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.of(MODEL_ID), Optional.empty(), Optional.empty()),
            apiKey(API_KEY),
            Optional.of("https://vpce-123.bedrock-runtime.eu-west-1.vpce.amazonaws.com/"));
    // noDefaultRegion fails the test if the region chain is consulted
    BedrockClient client = newClient(model);
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    client.embed(List.of("hello"), context(DIMS));

    assertEquals(
        "https://vpce-123.bedrock-runtime.eu-west-1.vpce.amazonaws.com"
            + "/model/amazon.titan-embed-text-v2%3A0/invoke",
        captureRequest(http).uri().toString());
  }

  @Test
  public void embed_explicitEndpointWithSigV4_signsForConfiguredRegion() throws Exception {
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.of(MODEL_ID), Optional.of("eu-west-1"), Optional.empty()),
            staticKeys(),
            Optional.of("https://bedrock-runtime-fips.eu-west-1.amazonaws.com"));
    BedrockClient client = newClient(model);
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    client.embed(List.of("hello"), context(DIMS));

    HttpRequest request = captureRequest(http);
    assertEquals("bedrock-runtime-fips.eu-west-1.amazonaws.com", request.uri().getHost());
    assertTrue(header(request, "Authorization").contains("/eu-west-1/bedrock/aws4_request"));
    assertSignatureValid(request, SECRET_KEY, "eu-west-1");
  }

  @Test
  public void embed_defaultChain_resolvesCredentialsAndRegionOnce() throws Exception {
    AtomicInteger credentialLookups = new AtomicInteger();
    AtomicInteger regionLookups = new AtomicInteger();
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.of(MODEL_ID), Optional.empty(), Optional.empty()),
            BedrockEmbeddingCredentials.defaultChain(),
            Optional.empty());
    BedrockClient client =
        newClient(
            model,
            () -> {
              credentialLookups.incrementAndGet();
              return StaticCredentialsProvider.create(
                  AwsSessionCredentials.create("ASIACHAIN", "chain-secret", "chain-token"));
            },
            () -> {
              regionLookups.incrementAndGet();
              return "ap-southeast-2";
            },
            new SimpleMeterRegistry());
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    client.embed(List.of("one"), context(DIMS));
    client.embed(List.of("two"), context(DIMS));

    // the chains are looked up once; the provider itself refreshes credentials
    assertEquals(1, credentialLookups.get());
    assertEquals(1, regionLookups.get());
    HttpRequest request = captureRequests(http, 2).get(0);
    assertEquals("bedrock-runtime.ap-southeast-2.amazonaws.com", request.uri().getHost());
    assertTrue(
        header(request, "Authorization")
            .contains("Credential=ASIACHAIN/20261112/ap-southeast-2/bedrock/aws4_request"));
    assertEquals("chain-token", header(request, "X-Amz-Security-Token"));
    assertSignatureValid(request, "chain-secret", "ap-southeast-2");
  }

  @Test
  public void construction_doesNotTouchDefaultChains() {
    // clients are built for every catalog entry at startup, AWS access or not
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.empty(), Optional.empty(), Optional.empty()),
            BedrockEmbeddingCredentials.defaultChain(),
            Optional.empty());
    BedrockClient client = newClient(model);

    BedrockClient.RequestConfig config = client.requestConfigForTesting();
    // modelId falls back to the catalog name
    assertEquals("titan-embed-text-v2", config.modelId());
    assertEquals(Optional.empty(), config.region());
    assertEquals(Optional.empty(), config.apiKey());
    assertEquals(Optional.empty(), config.staticCredentials());
  }

  @Test
  public void embed_noDefaultCredentials_transientUntilGraceRunsOut() throws Exception {
    EmbeddingModelConfig model =
        bedrockModel(
            defaultModelConfig(), BedrockEmbeddingCredentials.defaultChain(), Optional.empty());
    ManualClock clock = new ManualClock();
    BedrockClient client =
        newClient(
            model,
            () -> {
              throw new IllegalStateException("Unable to load credentials from any provider");
            },
            BedrockClientTest::noDefaultRegion,
            new SimpleMeterRegistry(),
            clock);
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    // could be IMDS not answering yet
    EmbeddingProviderTransientException early =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));
    assertTrue(early.getMessage(), early.getMessage().contains("No AWS credentials found"));

    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE.minusSeconds(1));
    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));

    clock.advance(Duration.ofSeconds(1));
    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("No AWS credentials found"));
    assertTrue(e.getMessage(), e.getMessage().contains("credentials.accessKeyId"));
    assertTrue(e.getMessage(), e.getMessage().contains("Unable to load credentials"));
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void embed_credentialLookupFailingAfterSuccess_staysTransient() throws Exception {
    AtomicBoolean reachable = new AtomicBoolean(false);
    EmbeddingModelConfig model =
        bedrockModel(
            defaultModelConfig(), BedrockEmbeddingCredentials.defaultChain(), Optional.empty());
    AwsCredentialsProvider flaky =
        () -> {
          if (!reachable.get()) {
            throw new IllegalStateException("instance metadata not reachable");
          }
          return AwsBasicCredentials.create("AKIDLATER", "later-secret");
        };
    ManualClock clock = new ManualClock();
    BedrockClient client =
        newClient(
            model,
            () -> flaky,
            BedrockClientTest::noDefaultRegion,
            new SimpleMeterRegistry(),
            clock);
    BedrockClient.injectHttpClient(client, httpClientReturning(ok()));

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(Duration.ofMinutes(4));
    reachable.set(true);
    assertTrue(client.embed(List.of("hello"), context(DIMS)).get(0).vector.isPresent());

    // it worked, so a later outage is waited out however long it lasts
    reachable.set(false);
    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(Duration.ofHours(1));
    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
  }

  @Test
  public void embed_credentialLookupFailingAfterSuccess_saysOutageAndKeepsCause()
      throws Exception {
    AtomicBoolean reachable = new AtomicBoolean(true);
    IllegalStateException outage = new IllegalStateException("instance metadata not reachable");
    EmbeddingModelConfig model =
        bedrockModel(
            defaultModelConfig(), BedrockEmbeddingCredentials.defaultChain(), Optional.empty());
    AwsCredentialsProvider flaky =
        () -> {
          if (!reachable.get()) {
            throw outage;
          }
          return AwsBasicCredentials.create("AKIDLATER", "later-secret");
        };
    BedrockClient client =
        newClient(
            model, () -> flaky, BedrockClientTest::noDefaultRegion, new SimpleMeterRegistry());
    BedrockClient.injectHttpClient(client, httpClientReturning(ok()));
    client.embed(List.of("hello"), context(DIMS));
    reachable.set(false);

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("failed after it had worked"));
    assertFalse(e.getMessage(), e.getMessage().contains("credentials.accessKeyId"));
    assertSame(outage, e.getCause());
  }

  @Test
  public void embed_noDefaultRegion_keepsCause() throws Exception {
    IllegalStateException missing = new IllegalStateException("Unable to load region");
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.of(MODEL_ID), Optional.empty(), Optional.empty()),
            staticKeys(),
            Optional.empty());
    BedrockClient client =
        newClient(
            model,
            BedrockClientTest::noDefaultCredentials,
            () -> {
              throw missing;
            },
            new SimpleMeterRegistry());

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertSame(missing, e.getCause());
  }

  @Test
  public void embed_failedCredentialLookup_isRetriedNextTime() throws Exception {
    AtomicInteger lookups = new AtomicInteger();
    EmbeddingModelConfig model =
        bedrockModel(
            defaultModelConfig(), BedrockEmbeddingCredentials.defaultChain(), Optional.empty());
    AwsCredentialsProvider flaky =
        () -> {
          if (lookups.incrementAndGet() == 1) {
            throw new IllegalStateException("instance metadata not reachable yet");
          }
          return AwsBasicCredentials.create("AKIDLATER", "later-secret");
        };
    BedrockClient client =
        newClient(
            model, () -> flaky, BedrockClientTest::noDefaultRegion, new SimpleMeterRegistry());
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    List<VectorOrError> results = client.embed(List.of("hello"), context(DIMS));

    assertTrue(results.get(0).vector.isPresent());
    assertTrue(header(captureRequest(http), "Authorization").contains("Credential=AKIDLATER/"));
  }

  @Test
  public void embed_noRegion_transientUntilGraceRunsOut() throws Exception {
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.of(MODEL_ID), Optional.empty(), Optional.empty()),
            staticKeys(),
            Optional.empty());
    ManualClock clock = new ManualClock();
    BedrockClient client =
        newClient(
            model,
            BedrockClientTest::noDefaultCredentials,
            () -> {
              throw new IllegalStateException("Unable to load region from any provider");
            },
            new SimpleMeterRegistry(),
            clock);

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE);

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("No AWS region configured"));
    assertTrue(e.getMessage(), e.getMessage().contains("modelConfig.region"));
  }

  @Test
  public void embed_invalidEndpoint_nonTransient() {
    EmbeddingModelConfig model =
        bedrockModel(defaultModelConfig(), staticKeys(), Optional.of("https://bad host/"));
    BedrockClient client = newClient(model);

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("Invalid Bedrock endpoint"));
    // only providerEndpoint can cause it, so the message must not send the operator elsewhere
    assertFalse(e.getMessage(), e.getMessage().contains("modelId"));
  }

  @Test
  public void invokeUri_modelIdWithReservedCharacters_staysInPath() {
    // a model id can't make the URL invalid or move the route: it is always encoded
    assertEquals(
        "https://bedrock-runtime.us-east-1.amazonaws.com/model/a%20b%2Fc%3Fd%23e/invoke",
        BedrockClient.invokeUri(Optional.empty(), "us-east-1", "a b/c?d#e").toString());
  }

  @Test
  public void embed_defaultRegionNotARegionName_nonTransientAndSendsNothing() throws Exception {
    // the region becomes the host name, so AWS_REGION=evil.com/x must not pick the host
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.of(MODEL_ID), Optional.empty(), Optional.empty()),
            staticKeys(),
            Optional.empty());
    BedrockClient client =
        newClient(
            model,
            BedrockClientTest::noDefaultCredentials,
            () -> "evil.com/x",
            new SimpleMeterRegistry());
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("not an AWS region name"));
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void embed_endpointWithoutHttpScheme_nonTransient() throws Exception {
    // "host:port" parses as a URI with scheme "host"; the JDK client would throw on it
    for (String endpoint :
        new String[] {
          "bedrock-runtime.us-east-1.amazonaws.com", "localhost:4566", "ftp://bedrock.example.com"
        }) {
      BedrockClient client =
          newClient(bedrockModel(defaultModelConfig(), staticKeys(), Optional.of(endpoint)));
      HttpClient http = httpClientReturning(ok());
      BedrockClient.injectHttpClient(client, http);

      EmbeddingProviderNonTransientException e =
          assertThrows(
              endpoint,
              EmbeddingProviderNonTransientException.class,
              () -> client.embed(List.of("hello"), context(DIMS)));

      assertTrue(e.getMessage(), e.getMessage().contains("must be a full URL"));
      verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
    }
  }

  @Test
  public void embed_apiKeyWithControlCharacter_nonTransientWithoutLeakingKey() throws Exception {
    BedrockClient client = newClient(bedrockModel(apiKey("bad\nkey-secret")));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertFalse(e.getMessage(), e.getMessage().contains("key-secret"));
    assertTrue(e.getMessage(), e.getMessage().contains("credentials.apiKey"));
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void embed_requestFailsToBuild_givesPermitBack() throws Exception {
    // a leaked permit per attempt would block every embed on this model after 64 retries, and
    // updateConfig keeps the same client, so fixing the key would not help
    BedrockClient client = newClient(bedrockModel(apiKey("bad\nkey")));
    BedrockClient.injectHttpClient(client, httpClientReturning(ok()));

    assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));

    assertEquals(
        BedrockClient.MAX_IN_FLIGHT_REQUESTS, client.availableInFlightPermitsForTesting());
  }

  @Test
  public void embed_sessionTokenWithControlCharacter_namesStaticKeyFields() throws Exception {
    BedrockClient client =
        newClient(
            bedrockModel(
                new BedrockEmbeddingCredentials(
                    Optional.of("AKIDEXAMPLE"),
                    Optional.of("secret"),
                    Optional.of("bad\ntoken-secret"),
                    Optional.empty())));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertFalse(e.getMessage(), e.getMessage().contains("token-secret"));
    assertTrue(
        e.getMessage(),
        e.getMessage().contains("credentials.accessKeyId or credentials.sessionToken"));
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void invokeUri_escapesArnAndStripsTrailingSlashes() {
    assertEquals(
        "https://bedrock-runtime.us-west-2.amazonaws.com/model/"
            + "arn%3Aaws%3Abedrock%3Aus-west-2%3A123456789012%3Ainference-profile%2F"
            + "us.amazon.titan-embed-text-v2%3A0/invoke",
        BedrockClient.invokeUri(
                Optional.empty(),
                "us-west-2",
                "arn:aws:bedrock:us-west-2:123456789012:inference-profile/"
                    + "us.amazon.titan-embed-text-v2:0")
            .toString());
    assertEquals(
        "http://localhost:4566/model/m/invoke",
        BedrockClient.invokeUri(Optional.of("http://localhost:4566///"), "ignored", "m")
            .toString());
  }

  @Test
  public void invokeUri_endpointWithPathPrefix_keepsPortAndPrefix() {
    assertEquals(
        "https://proxy.example.com:8443/bedrock/model/m/invoke",
        BedrockClient.invokeUri(Optional.of("https://proxy.example.com:8443/bedrock/"), "x", "m")
            .toString());
  }

  @Test
  public void invokeUri_endpointWithQuery_throws() {
    // the route would land in the query and the request would go to the root path
    assertThrows(
        IllegalArgumentException.class,
        () -> BedrockClient.invokeUri(Optional.of("https://proxy.example.com/?a=1"), "x", "m"));
  }

  @Test
  public void invokeUri_endpointWithFragment_throws() {
    // the route would land in the fragment, which is never sent
    assertThrows(
        IllegalArgumentException.class,
        () -> BedrockClient.invokeUri(Optional.of("https://proxy.example.com/#a"), "x", "m"));
  }

  @Test
  public void invokeUri_endpointWithUserInfo_throws() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            BedrockClient.invokeUri(
                Optional.of("https://user:pass@proxy.example.com/"), "x", "m"));
  }

  @Test
  public void embed_endpointWithQuery_nonTransientAndSendsNothing() throws Exception {
    BedrockClient client =
        newClient(
            bedrockModel(
                defaultModelConfig(),
                staticKeys(),
                Optional.of("https://bedrock-runtime.us-east-1.amazonaws.com/?a=1")));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("no query, fragment or user info"));
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void embed_normalizeForwardedOnlyWhenSet() throws Exception {
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.of(MODEL_ID), Optional.of("us-east-1"), Optional.of(false)),
            staticKeys(),
            Optional.empty());
    BedrockClient client = newClient(model);
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    client.embed(List.of("hello"), context(DIMS));

    assertEquals(
        BsonDocument.parse("{inputText: 'hello', dimensions: 256, normalize: false}"),
        BsonDocument.parse(requestBody(captureRequest(http))));
  }

  // ---- batching ----

  @Test
  public void embed_batch_oneRequestPerNonEmptyInput_resultsInInputOrder() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient http =
        httpClient(
            text ->
                CompletableFuture.completedFuture(
                    response(
                        200,
                        String.format(
                            "{\"embedding\": [%d%s], \"inputTextTokenCount\": 2}",
                            text.length(), ", 0".repeat(DIMS - 1)),
                        "")));
    BedrockClient.injectHttpClient(client, http);

    List<VectorOrError> results = client.embed(List.of("a", "", "ccc", "bb"), context(DIMS));

    assertEquals(4, results.size());
    assertEquals(1f, floats(results.get(0))[0], 1e-6f);
    assertSame(VectorOrError.EMPTY_INPUT_ERROR, results.get(1));
    assertEquals(3f, floats(results.get(2))[0], 1e-6f);
    assertEquals(2f, floats(results.get(3))[0], 1e-6f);
    captureRequests(http, 3);
  }

  @Test
  public void embed_allEmptyInputs_sendsNothing() throws Exception {
    // would fail on credential lookup if anything were resolved
    EmbeddingModelConfig model =
        bedrockModel(
            defaultModelConfig(), BedrockEmbeddingCredentials.defaultChain(), Optional.empty());
    BedrockClient client = newClient(model);
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    List<VectorOrError> results = client.embed(List.of("", ""), context(DIMS));

    assertEquals(
        List.of(VectorOrError.EMPTY_INPUT_ERROR, VectorOrError.EMPTY_INPUT_ERROR), results);
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void embed_onlyEmptyAndTooLongInputs_answersWithoutAwsLookup() throws Exception {
    // no region and the default chains: noDefaultCredentials and noDefaultRegion fail the test if
    // either is consulted
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    EmbeddingModelConfig model =
        bedrockModel(
            modelConfig(Optional.of(MODEL_ID), Optional.empty(), Optional.empty()),
            BedrockEmbeddingCredentials.defaultChain(),
            Optional.empty());
    BedrockClient client =
        newClient(
            model,
            BedrockClientTest::noDefaultCredentials,
            BedrockClientTest::noDefaultRegion,
            registry);
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    List<VectorOrError> results = client.embed(List.of("", "a".repeat(50_001)), context(DIMS));

    assertEquals(VectorOrError.EMPTY_INPUT_ERROR, results.get(0));
    String error = results.get(1).errorMessage.orElseThrow();
    assertTrue(error, error.contains("50001 characters"));
    assertEquals(1.0, count(registry, "inputTooLongCounter", "limit", "characters"), 0);
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void embed_recordsBilledInputTokens() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BedrockClient client =
        newClient(
            bedrockModel(staticKeys()),
            BedrockClientTest::noDefaultCredentials,
            BedrockClientTest::noDefaultRegion,
            registry);
    BedrockClient.injectHttpClient(client, httpClientReturning(ok()));

    client.embed(List.of("one", "two", "three"), context(DIMS));

    DistributionSummary summary =
        registry.getMeters().stream()
            .filter(meter -> meter.getId().getName().endsWith("inputTokenDistribution"))
            .map(DistributionSummary.class::cast)
            .findFirst()
            .orElseThrow();
    // one sample per batch: 3 inputs x 4 tokens each
    assertEquals(1, summary.count());
    assertEquals(12.0, summary.totalAmount(), 1e-9);
  }

  @Test
  public void embed_partlyThrottledBatch_recordsTokensOfSucceededRequests() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BedrockClient client =
        newClient(
            bedrockModel(staticKeys()),
            BedrockClientTest::noDefaultCredentials,
            BedrockClientTest::noDefaultRegion,
            registry);
    BedrockClient.injectHttpClient(
        client,
        httpClient(
            text ->
                CompletableFuture.completedFuture(
                    text.equals("throttled")
                        ? response(429, "{}", "ThrottlingException")
                        : ok())));

    assertThrows(
        EmbeddingProviderRateLimitException.class,
        () -> client.embed(List.of("one", "throttled"), context(DIMS)));

    DistributionSummary summary =
        registry.getMeters().stream()
            .filter(meter -> meter.getId().getName().endsWith("inputTokenDistribution"))
            .map(DistributionSummary.class::cast)
            .findFirst()
            .orElseThrow();
    // "one" was billed although the batch failed and will be retried whole
    assertEquals(1, summary.count());
    assertEquals(4.0, summary.totalAmount(), 1e-9);
  }

  @Test
  public void embed_nonFloatQuantization_nonTransient() throws Exception {
    BedrockClient client = clientReturning(ok());
    EmbeddingRequestContext binary =
        new EmbeddingRequestContext(
            "testdb", "testIndex", "testCollection", DIMS, VectorAutoEmbedQuantization.BINARY);

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), binary));

    assertTrue(e.getMessage(), e.getMessage().contains("only float embeddings"));
  }

  @Test
  public void embed_unsupportedDimensions_nonTransientAndSendsNothing() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(768)));

    assertTrue(e.getMessage(), e.getMessage().contains("256, 512 or 1024"));
    assertTrue(e.getMessage(), e.getMessage().contains("asks for 768"));
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void embed_largeBatch_capsRequestsInFlight() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpResponse<String> okResponse = ok();
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger maxInFlight = new AtomicInteger();
    HttpClient http = mock(HttpClient.class);
    doAnswer(
            invocation -> {
              maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
              // answer late, so an uncapped client would have the whole batch out at once
              return CompletableFuture.supplyAsync(
                  () -> {
                    inFlight.decrementAndGet();
                    return okResponse;
                  },
                  CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS));
            })
        .when(http)
        .sendAsync(any(HttpRequest.class), anyBodyHandler());
    doReturn(true).when(http).awaitTermination(any(Duration.class));
    BedrockClient.injectHttpClient(client, http);
    int inputCount = BedrockClient.MAX_IN_FLIGHT_REQUESTS + 40;
    List<String> inputs = new ArrayList<>();
    for (int i = 0; i < inputCount; i++) {
      inputs.add("text " + i);
    }

    List<VectorOrError> results = client.embed(inputs, context(DIMS));

    assertEquals(inputCount, results.size());
    assertTrue(results.stream().allMatch(result -> result.vector.isPresent()));
    assertTrue(
        "in flight at once: " + maxInFlight.get(),
        maxInFlight.get() <= BedrockClient.MAX_IN_FLIGHT_REQUESTS);
    verify(http, times(inputCount)).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test
  public void embed_requestWaitingForPermit_signedLateAndSentOnCurrentClient() throws Exception {
    ManualClock clock = new ManualClock();
    BedrockClient client =
        newClient(
            bedrockModel(staticKeys()),
            BedrockClientTest::noDefaultCredentials,
            BedrockClientTest::noDefaultRegion,
            new SimpleMeterRegistry(),
            clock);
    // the first client holds every response until the test lets one go
    List<CompletableFuture<HttpResponse<String>>> held = new ArrayList<>();
    CountDownLatch allHeld = new CountDownLatch(BedrockClient.MAX_IN_FLIGHT_REQUESTS);
    HttpClient first = mock(HttpClient.class);
    doAnswer(
            invocation -> {
              CompletableFuture<HttpResponse<String>> response = new CompletableFuture<>();
              synchronized (held) {
                held.add(response);
              }
              allHeld.countDown();
              return response;
            })
        .when(first)
        .sendAsync(any(HttpRequest.class), anyBodyHandler());
    doReturn(true).when(first).awaitTermination(any(Duration.class));
    BedrockClient.injectHttpClient(client, first);
    List<String> inputs = new ArrayList<>();
    for (int i = 0; i <= BedrockClient.MAX_IN_FLIGHT_REQUESTS; i++) {
      inputs.add("text " + i);
    }

    CompletableFuture<List<VectorOrError>> batch =
        CompletableFuture.supplyAsync(() -> client.embed(inputs, context(DIMS)));
    assertTrue(allHeld.await(10, TimeUnit.SECONDS));
    // the last input now waits for a permit; meanwhile time passes and the client is renewed
    clock.advance(Duration.ofMinutes(10));
    HttpClient renewed = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, renewed);
    HttpResponse<String> okResponse = ok();
    synchronized (held) {
      held.forEach(response -> response.complete(okResponse));
    }
    List<VectorOrError> results = batch.get(10, TimeUnit.SECONDS);

    assertTrue(results.stream().allMatch(result -> result.vector.isPresent()));
    captureRequests(first, BedrockClient.MAX_IN_FLIGHT_REQUESTS)
        .forEach(request -> assertEquals("20261112T101530Z", header(request, "X-Amz-Date")));
    assertEquals("20261112T102530Z", header(captureRequest(renewed), "X-Amz-Date"));
  }

  // ---- response handling ----

  @Test
  public void embed_inputOverSizeLimits_failsOnlyThatInput() throws Exception {
    // token limit, and the character limit as Bedrock words it
    for (String body :
        new String[] {
          "{\"message\":\"Too many input tokens\"}",
          "{\"message\":\"Malformed input request: expected maxLength: 50000, actual: 60000,"
              + " please reformat your input and try again.\"}"
        }) {
      BedrockClient client = newClient(bedrockModel(staticKeys()));
      HttpClient http =
          httpClient(
              text ->
                  CompletableFuture.completedFuture(
                      text.equals("too long")
                          ? response(
                              400, body, "ValidationException:http://internal.amazon.com/coral/")
                          : ok()));
      BedrockClient.injectHttpClient(client, http);

      List<VectorOrError> results =
          client.embed(List.of("fine", "too long", "also fine"), context(DIMS));

      assertTrue(results.get(0).vector.isPresent());
      assertTrue(results.get(2).vector.isPresent());
      String error = results.get(1).errorMessage.orElseThrow();
      assertTrue(error, error.contains("HTTP 400 ValidationException"));
      // the internal error-type URL is not echoed
      assertFalse(error, error.contains("internal.amazon.com"));
    }
  }

  @Test
  public void embed_inputOverSizeLimits_countedByLimit() throws Exception {
    Map<String, String> limits =
        Map.of(
            "{\"message\":\"Too many input tokens\"}", "tokens",
            "{\"message\":\"Malformed input request: expected maxLength: 50000, actual: 50001\"}",
                "characters");
    for (Map.Entry<String, String> entry : limits.entrySet()) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      BedrockClient client =
          meteredClientReturning(response(400, entry.getKey(), "ValidationException"), registry);

      client.embed(List.of("too long", "too long"), context(DIMS));

      assertEquals(
          entry.getValue(),
          2.0,
          count(registry, "inputTooLongCounter", "limit", entry.getValue()),
          0);
      assertEquals(2.0, counters(registry, "invalidRequestCounter").get(0).count(), 0);
    }
  }

  @Test
  public void embed_textOverCharacterLimit_failsWithoutRequest() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BedrockClient client =
        newClient(
            bedrockModel(staticKeys()),
            BedrockClientTest::noDefaultCredentials,
            BedrockClientTest::noDefaultRegion,
            registry);
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);
    String atLimit = "a".repeat(50_000);
    String overLimit = "a".repeat(50_001);

    List<VectorOrError> results = client.embed(List.of(atLimit, overLimit), context(DIMS));

    assertTrue(results.get(0).vector.isPresent());
    String error = results.get(1).errorMessage.orElseThrow();
    assertTrue(error, error.contains("50001 characters"));
    assertTrue(error, error.contains("not sent to Bedrock"));
    List<HttpRequest> sent = captureRequests(http, 1);
    assertEquals(
        atLimit, BsonDocument.parse(requestBody(sent.get(0))).getString("inputText").getValue());
    assertEquals(1.0, count(registry, "inputTooLongCounter", "limit", "characters"), 0);
  }

  @Test
  public void embed_characterLimitCountsCodePoints() throws Exception {
    // 50,000 emoji are 100,000 Java chars but 50,000 characters, so they still go out
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);

    List<VectorOrError> results =
        client.embed(List.of(Character.toString(0x1F600).repeat(50_000)), context(DIMS));

    assertTrue(results.get(0).vector.isPresent());
    captureRequest(http);
  }

  @Test
  public void embed_requestRejectedAsHttp400_nonTransient() throws Exception {
    // what Titan Embeddings G1 answers for the V2 request; as per-input errors every text would
    // fail and the index would finish building with no vectors in it
    BedrockClient client =
        clientReturning(
            response(
                400,
                "{\"message\":\"Malformed input request: extraneous key [dimensions] is not"
                    + " permitted, please reformat your input and try again.\"}",
                "ValidationException:http://internal.amazon.com/coral/"));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("one", "two"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("HTTP 400 ValidationException"));
    assertTrue(e.getMessage(), e.getMessage().contains("Titan Text Embeddings V2"));
    // Bedrock's answer is for the operator, in the log
    assertFalse(e.getMessage(), e.getMessage().contains("extraneous key"));
    assertTrue(loggedWarnings(), loggedWarnings().contains("extraneous key [dimensions]"));
  }

  @Test
  public void embed_unknownModelIdAsHttp400_nonTransient() throws Exception {
    // what Bedrock really answers for a mistyped modelId; as a per-input error it would let the
    // index finish building with no vectors in it
    BedrockClient client =
        clientReturning(
            response(
                400,
                "{\"message\":\"The provided model identifier is invalid.\"}",
                "ValidationException:http://internal.amazon.com/coral/"));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("one", "two"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("HTTP 400 ValidationException"));
    assertTrue(e.getMessage(), e.getMessage().contains("check modelId and region"));
  }

  @Test
  public void embed_quotaErrorsAsHttp400_areTransientRateLimits() throws Exception {
    for (String errorType :
        new String[] {"ServiceQuotaExceededException", "ThrottlingException"}) {
      BedrockClient client =
          clientReturning(response(400, "{\"message\":\"slow down\"}", errorType));

      EmbeddingProviderRateLimitException e =
          assertThrows(
              errorType,
              EmbeddingProviderRateLimitException.class,
              () -> client.embed(List.of("hello"), context(DIMS)));

      assertEquals(
          errorType,
          EmbeddingProviderTransientException.Reason.RATE_LIMIT_EXCEEDED,
          e.getReason());
    }
  }

  @Test
  public void embed_http429_transientRateLimit() throws Exception {
    BedrockClient client =
        clientReturning(
            response(429, "{\"message\":\"Too many requests\"}", "ThrottlingException"));

    EmbeddingProviderRateLimitException e =
        assertThrows(
            EmbeddingProviderRateLimitException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertEquals(EmbeddingProviderTransientException.Reason.RATE_LIMIT_EXCEEDED, e.getReason());
    // user-facing, so the same text as the other providers and nothing from AWS
    assertEquals("Embedding provider rate limit exceeded, retry later", e.getMessage());
  }

  @Test
  public void embed_http403_nonTransientWithIamHint() throws Exception {
    BedrockClient client =
        clientReturning(
            response(403, "{\"message\":\"not authorized\"}", "AccessDeniedException"));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("HTTP 403 AccessDeniedException"));
    assertTrue(e.getMessage(), e.getMessage().contains("bedrock:InvokeModel"));
  }

  @Test
  public void embed_expiredToken_defaultChain_isTransient() throws Exception {
    EmbeddingModelConfig model =
        bedrockModel(
            defaultModelConfig(), BedrockEmbeddingCredentials.defaultChain(), Optional.empty());
    BedrockClient client =
        newClient(
            model,
            () ->
                StaticCredentialsProvider.create(
                    AwsSessionCredentials.create("ASIACHAIN", "chain-secret", "chain-token")),
            BedrockClientTest::noDefaultRegion,
            new SimpleMeterRegistry());
    BedrockClient.injectHttpClient(
        client,
        httpClientReturning(
            response(403, "{\"message\":\"token expired\"}", "ExpiredTokenException")));

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("AWS credentials expired"));
  }

  @Test
  public void embed_defaultChain_picksUpRewrittenCredentialsFile() throws Throwable {
    // the SDK rereads the credentials file on every lookup, so rotated keys need no restart
    // Environment keys come before the profile in the chain and can't be cleared from Java. Bazel
    // doesn't pass them to tests, but a run from an IDE may have them: skip rather than test them.
    assumeTrue(
        "AWS keys in the environment would be used instead of the test's file",
        System.getenv("AWS_ACCESS_KEY_ID") == null
            && System.getenv("AWS_WEB_IDENTITY_TOKEN_FILE") == null);
    Path file = Files.createTempFile("credentials", "");
    Path emptyConfig = Files.createTempFile("config", "");
    // Keep the machine's own AWS setup out: system-property keys come before the profile in the
    // chain, aws.profile could pick another profile, and ~/.aws/config could add one with SSO or
    // credential_process. profileName also overrides AWS_PROFILE.
    Map<String, Optional<String>> properties =
        Map.of(
            "aws.sharedCredentialsFile", Optional.of(file.toString()),
            "aws.configFile", Optional.of(emptyConfig.toString()),
            "aws.profile", Optional.of("default"),
            "aws.accessKeyId", Optional.empty(),
            "aws.secretAccessKey", Optional.empty(),
            "aws.sessionToken", Optional.empty());
    try {
      withSystemProperties(
          properties,
          () -> {
            Files.writeString(
                file,
                "[default]\naws_access_key_id = AKIAOLD\naws_secret_access_key = old-secret\n");
            BedrockClient client =
                newClient(
                    bedrockModel(
                        defaultModelConfig(),
                        BedrockEmbeddingCredentials.defaultChain(),
                        Optional.empty()),
                    () -> DefaultCredentialsProvider.builder().profileName("default").build(),
                    BedrockClientTest::noDefaultRegion,
                    new SimpleMeterRegistry());
            HttpClient http = httpClientReturning(ok());
            BedrockClient.injectHttpClient(client, http);

            client.embed(List.of("one"), context(DIMS));
            Files.writeString(
                file,
                "[default]\naws_access_key_id = AKIANEW\naws_secret_access_key = new-secret\n");
            client.embed(List.of("two"), context(DIMS));

            List<HttpRequest> requests = captureRequests(http, 2);
            String first = header(requests.get(0), "Authorization");
            assertTrue(first, first.contains("Credential=AKIAOLD/"));
            String second = header(requests.get(1), "Authorization");
            assertTrue(second, second.contains("Credential=AKIANEW/"));
            assertSignatureValid(requests.get(1), "new-secret", "us-east-1");
          });
    } finally {
      Files.delete(file);
      Files.delete(emptyConfig);
    }
  }

  /** Runs {@code body} with system properties set (or cleared, when empty), then restores them. */
  private static void withSystemProperties(
      Map<String, Optional<String>> properties, ThrowingRunnable body) throws Throwable {
    Map<String, String> previous = new HashMap<>();
    properties.keySet().forEach(name -> previous.put(name, System.getProperty(name)));
    properties.forEach(
        (name, value) ->
            value.ifPresentOrElse(
                text -> System.setProperty(name, text), () -> System.clearProperty(name)));
    try {
      body.run();
    } finally {
      previous.forEach(
          (name, value) -> {
            if (value == null) {
              System.clearProperty(name);
            } else {
              System.setProperty(name, value);
            }
          });
    }
  }

  @Test
  public void embed_expiredToken_catalogSessionToken_nonTransient() throws Exception {
    // nothing renews a token written in the catalog, so retrying would never end
    BedrockClient client = newClient(bedrockModel(sessionKeys()));
    BedrockClient.injectHttpClient(
        client,
        httpClientReturning(
            response(403, "{\"message\":\"token expired\"}", "ExpiredTokenException")));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("AWS credentials expired"));
    assertTrue(e.getMessage(), e.getMessage().contains("replace the temporary"));
  }

  @Test
  public void embed_expiredToken_apiKey_nonTransientNamesApiKey() throws Exception {
    BedrockClient client = newClient(bedrockModel(apiKey(API_KEY)));
    BedrockClient.injectHttpClient(
        client,
        httpClientReturning(
            response(403, "{\"message\":\"token expired\"}", "ExpiredTokenException")));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("replace credentials.apiKey"));
    assertFalse(e.getMessage(), e.getMessage().contains("sessionToken"));
  }

  @Test
  public void embed_http404_nonTransient() throws Exception {
    BedrockClient client =
        clientReturning(
            response(404, "{\"message\":\"no such model\"}", "ResourceNotFoundException"));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("check modelId, region"));
  }

  @Test
  public void embed_retryableStatuses_areTransient() throws Exception {
    Map<Integer, EmbeddingProviderTransientException.Reason> expected =
        Map.of(
            408, EmbeddingProviderTransientException.Reason.HTTP_TIMEOUT,
            424, EmbeddingProviderTransientException.Reason.HTTP_NON_OK_STATUS,
            500, EmbeddingProviderTransientException.Reason.HTTP_NON_OK_STATUS,
            503, EmbeddingProviderTransientException.Reason.HTTP_NON_OK_STATUS);
    for (Map.Entry<Integer, EmbeddingProviderTransientException.Reason> entry :
        expected.entrySet()) {
      BedrockClient client = clientReturning(response(entry.getKey(), "{\"message\":\"x\"}", ""));

      EmbeddingProviderTransientException e =
          assertThrows(
              "HTTP " + entry.getKey(),
              EmbeddingProviderTransientException.class,
              () -> client.embed(List.of("hello"), context(DIMS)));

      assertEquals("HTTP " + entry.getKey(), entry.getValue(), e.getReason());
      assertEquals("HTTP " + entry.getKey(), Optional.of(entry.getKey()), e.getHttpStatusCode());
    }
  }

  @Test
  public void embed_retryableFailures_countedAsProviderErrors() throws Exception {
    // same counter and tags as Voyage, so one dashboard covers every provider
    Map<HttpResponse<String>, String> errorCodes =
        Map.of(
            response(503, "{}", ""), "503",
            response(429, "{}", "ThrottlingException"), "429",
            response(400, "{}", "ServiceQuotaExceededException"), "429",
            response(408, "{}", ""), "408");
    for (Map.Entry<HttpResponse<String>, String> entry : errorCodes.entrySet()) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      BedrockClient client = meteredClientReturning(entry.getKey(), registry);

      assertThrows(
          EmbeddingProviderTransientException.class,
          () -> client.embed(List.of("one", "two"), context(DIMS)));

      List<Counter> errors = counters(registry, "embeddingProviderErrors");
      // one per failed batch, not per request
      assertEquals(entry.getValue(), 1, errors.size());
      Meter.Id id = errors.get(0).getId();
      assertEquals(1.0, errors.get(0).count(), 0);
      assertEquals(entry.getValue(), id.getTag("errorCode"));
      assertEquals("EmbeddingProviderTransientException", id.getTag("exceptionType"));
      assertEquals("false", id.getTag("rebatchAttempt"));
    }
  }

  @Test
  public void embed_retryableFailure_providerErrorHasVoyageTagKeys() throws Exception {
    // Prometheus drops a meter whose tag keys differ from those already registered under its
    // name, so with Voyage in the same process one provider's errors would go missing
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BedrockClient client = meteredClientReturning(response(503, "{}", ""), registry);

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));

    Meter.Id id = counters(registry, "embeddingProviderErrors").get(0).getId();
    assertEquals(
        List.of(
            "errorCode",
            "exceptionType",
            "inferenceCloud",
            "inferenceGeography",
            "reason",
            "rebatchAttempt"),
        id.getTags().stream().map(Tag::getKey).toList());
    assertEquals("UNKNOWN", id.getTag("inferenceCloud"));
    assertEquals("UNKNOWN", id.getTag("inferenceGeography"));
  }

  @Test
  public void embed_transportFailures_countedWithoutHttpStatus() throws Exception {
    Map<Throwable, String> errorCodes =
        Map.of(
            new IOException("stream reset"), "none",
            new HttpTimeoutException("request timed out"), "408");
    for (Map.Entry<Throwable, String> entry : errorCodes.entrySet()) {
      SimpleMeterRegistry registry = new SimpleMeterRegistry();
      BedrockClient client =
          newClient(
              bedrockModel(staticKeys()),
              BedrockClientTest::noDefaultCredentials,
              BedrockClientTest::noDefaultRegion,
              registry);
      BedrockClient.injectHttpClient(client, httpClientFailing(entry.getKey()));

      assertThrows(
          EmbeddingProviderTransientException.class,
          () -> client.embed(List.of("hello"), context(DIMS)));

      List<Counter> errors = counters(registry, "embeddingProviderErrors");
      assertEquals(1, errors.size());
      assertEquals(entry.getValue(), errors.get(0).getId().getTag("errorCode"));
    }
  }

  @Test
  public void embed_nonTransientFailure_notCountedAsProviderError() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BedrockClient client =
        meteredClientReturning(response(403, "{}", "AccessDeniedException"), registry);

    assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));

    assertEquals(List.of(), counters(registry, "embeddingProviderErrors"));
  }

  @Test
  public void embed_longErrorBody_truncated() throws Exception {
    // e.g. an HTML error page from a proxy in front of the endpoint
    String body = "<html>" + "x".repeat(5_000) + "</html>";
    BedrockClient client = clientReturning(response(502, body, ""));

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertFalse(e.getMessage(), e.getMessage().contains("<html>"));
    String logged = loggedWarnings();
    assertTrue(logged, logged.contains("<html>xxx"));
    assertFalse(logged, logged.contains("</html>"));
    assertTrue(logged, logged.contains("x..."));
  }

  @Test
  public void embed_malformedOkBody_transientParseError() throws Exception {
    BedrockClient client = clientReturning(response(200, "<html>gateway</html>", ""));

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertEquals(EmbeddingProviderTransientException.Reason.RESPONSE_PARSE_ERROR, e.getReason());
    assertTrue(e.getMessage(), e.getMessage().contains("model titan-embed-text-v2"));
    assertTrue(e.getMessage(), e.getMessage().contains("HTTP 200, Content-Type none"));
    assertTrue(e.getMessage(), e.getMessage().contains("check providerEndpoint"));
    assertTrue(
        String.valueOf(e.getCause()),
        e.getCause() instanceof BedrockApiSchema.MalformedResponseException);
  }

  @Test
  public void embed_malformedOkBody_keepsOnlyPlainMediaType() throws Exception {
    BedrockClient client = newClient(bedrockModel(apiKey(API_KEY)));
    HttpResponse<String> answer = mock(HttpResponse.class);
    doReturn(200).when(answer).statusCode();
    doReturn("<html>proxy</html>").when(answer).body();
    doReturn(
            HttpHeaders.of(
                Map.of("Content-Type", List.of("text/html; charset=utf-8; echo=" + API_KEY)),
                (name, value) -> true))
        .when(answer)
        .headers();
    BedrockClient.injectHttpClient(client, httpClientReturning(answer));

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("Content-Type text/html)"));
    assertFalse(e.getMessage(), e.getMessage().contains(API_KEY));
  }

  @Test
  public void embed_malformedOkBody_secretAsMediaType_unrecognized() throws Exception {
    // a session token has '/' and '+', so it could pass for type/subtype if it weren't redacted
    BedrockClient client = newClient(bedrockModel(sessionKeys()));
    HttpResponse<String> answer = mock(HttpResponse.class);
    doReturn(200).when(answer).statusCode();
    doReturn("<html>proxy</html>").when(answer).body();
    doReturn(
            HttpHeaders.of(
                Map.of("Content-Type", List.of(SECRET_KEY)), (name, value) -> true))
        .when(answer)
        .headers();
    BedrockClient.injectHttpClient(client, httpClientReturning(answer));

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("Content-Type unrecognized"));
    assertFalse(e.getMessage(), e.getMessage().contains("K7MDENG"));
  }

  @Test
  public void embed_dimensionMismatch_nonTransient() throws Exception {
    BedrockClient client = clientReturning(ok());

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(1024)));

    assertTrue(e.getMessage(), e.getMessage().contains("256-dimensional vectors"));
    assertTrue(e.getMessage(), e.getMessage().contains("expects 1024"));
  }

  @Test
  public void embed_mixedFailures_nonTransientWinsAndAllRequestsAreAwaited() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    // answers only once the batch waits for it, which is after both failures were seen; a batch
    // that gave up early would leave it pending or cancel it
    CompletableFuture<HttpResponse<String>> slow =
        new CompletableFuture<>() {
          @Override
          public HttpResponse<String> get() throws InterruptedException, ExecutionException {
            complete(ok());
            return super.get();
          }
        };
    HttpClient http =
        httpClient(
            text ->
                switch (text) {
                  case "throttled" ->
                      CompletableFuture.completedFuture(
                          response(429, "{}", "ThrottlingException"));
                  case "denied" ->
                      CompletableFuture.completedFuture(
                          response(403, "{}", "AccessDeniedException"));
                  default -> slow;
                });
    BedrockClient.injectHttpClient(client, http);

    assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("throttled", "denied", "slow"), context(DIMS)));

    // a cancelled future counts as done, so check it completed normally
    assertFalse("the batch must not cancel requests it can wait for", slow.isCancelled());
    assertTrue("the batch must wait for every request before failing", slow.isDone());
  }

  @Test
  public void embed_errorBody_redactsCredentials() throws Exception {
    BedrockClient client = newClient(bedrockModel(sessionKeys()));
    // a signature mismatch quotes the canonical request, session token included
    String body =
        "{\"message\":\"The request signature we calculated does not match. Canonical String:"
            + " x-amz-security-token:"
            + SESSION_TOKEN
            + " secret "
            + SECRET_KEY
            + "\"}";
    BedrockClient.injectHttpClient(
        client, httpClientReturning(response(403, body, "InvalidSignatureException")));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertTrue(e.getMessage(), e.getMessage().contains("signature mismatch"));
    String logged = loggedWarnings();
    assertTrue(logged, logged.contains("The request signature we calculated"));
    assertFalse(logged, logged.contains(SESSION_TOKEN));
    assertFalse(logged, logged.contains(SECRET_KEY));
    assertTrue(logged, logged.contains("<REDACTED>"));
  }

  @Test
  public void embed_accessDenied_keepsCallerArnOutOfMessage() throws Exception {
    // the message reaches $vectorSearch users and the index status; the ARN names the account,
    // role and instance
    String arn = "arn:aws:sts::123456789012:assumed-role/mongot-prod/i-0abc";
    BedrockClient client =
        clientReturning(
            response(
                403,
                "{\"message\":\"User: " + arn + " is not authorized to perform:"
                    + " bedrock:InvokeModel\"}",
                "AccessDeniedException:http://internal.amazon.com/coral/"));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertFalse(e.getMessage(), e.getMessage().contains("123456789012"));
    assertTrue(e.getMessage(), e.getMessage().contains("HTTP 403 AccessDeniedException"));
    assertTrue(e.getMessage(), e.getMessage().contains("in the mongot log"));
    assertTrue(loggedWarnings(), loggedWarnings().contains(arn));
  }

  @Test
  public void embed_newKindOfErrorAnswer_loggedAtOnce() throws Exception {
    // the message points the operator at the log, so a 403 right after a logged 503 must not be
    // swallowed by the once-a-minute limit; the clock doesn't move in this test
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    BedrockClient.injectHttpClient(
        client,
        httpClient(
            text ->
                CompletableFuture.completedFuture(
                    text.equals("denied")
                        ? response(
                            403, "{\"message\":\"not authorized\"}", "AccessDeniedException")
                        : response(503, "{\"message\":\"unavailable\"}", ""))));

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("busy"), context(DIMS)));
    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("busy"), context(DIMS)));
    assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("denied"), context(DIMS)));

    String logged = loggedWarnings();
    assertTrue(logged, logged.contains("with HTTP 403 AccessDeniedException"));
    assertTrue(logged, logged.contains("not authorized"));
    // the repeated 503 is counted, not logged again
    assertEquals(logged, 1, logged.split("unavailable", -1).length - 1);
  }

  @Test
  public void embed_rejectedRequestAfterTooLongText_loggedAtOnce() throws Exception {
    // both are HTTP 400 ValidationException; the one that fails the index must still be logged
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    BedrockClient.injectHttpClient(
        client,
        httpClient(
            text ->
                CompletableFuture.completedFuture(
                    response(
                        400,
                        text.equals("too long")
                            ? "{\"message\":\"Too many input tokens\"}"
                            : "{\"message\":\"extraneous key [dimensions] is not permitted\"}",
                        "ValidationException"))));

    client.embed(List.of("too long"), context(DIMS));
    assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("other"), context(DIMS)));

    assertTrue(loggedWarnings(), loggedWarnings().contains("extraneous key [dimensions]"));
  }

  @Test
  public void embed_errorTypeThatIsNotAName_leftOutOfMessage() throws Exception {
    // a proxy in front of a custom endpoint may put its own text in the header
    BedrockClient client = clientReturning(response(403, "{}", "denied for 10.0.0.5 by proxy"));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertFalse(e.getMessage(), e.getMessage().contains("10.0.0.5"));
    assertTrue(e.getMessage(), e.getMessage().contains("HTTP 403;"));
  }

  @Test
  public void redact_secretWithJsonEscapedSlash_isRedacted() {
    // JSON encoders may write '/' as '\/'; the session token and secret key contain slashes
    assertEquals(
        "key=<REDACTED>",
        BedrockClient.redact(
            "key=wJalrXUtnFEMI\\/K7MDENG+bPxRfiCYEXAMPLEKEY", List.of(SECRET_KEY)));
  }

  @Test
  public void redact_secretWithUnicodeEscapes_isRedacted() {
    // e.g. an encoder with HTML escaping writes '=' as '='
    assertEquals(
        "token=<REDACTED>",
        BedrockClient.redact("token=abc\\u002Fdef\\u002bghi\\u003d", List.of("abc/def+ghi=")));
  }

  @Test
  public void redact_secretHoldingBackslashSequence_isRedactedAsGiven() {
    // a plain-text answer quoting such a secret verbatim; decoding first would turn it into
    // "abc/def" and the match would be lost
    assertEquals(
        "key=<REDACTED>", BedrockClient.redact("key=abc\\/def", List.of("abc\\/def")));
  }

  @Test
  public void redact_escapedControlCharacter_staysEscaped() {
    // decoded, it would split the log line
    String newlineAsHexCode = "\\" + "u000a";
    assertEquals(
        "one\\ntwo" + newlineAsHexCode,
        BedrockClient.redact("one\\ntwo" + newlineAsHexCode, List.of()));
  }

  @Test
  public void embed_errorBodyQuotingApiKey_redactedInLog() throws Exception {
    BedrockClient client = newClient(bedrockModel(apiKey(API_KEY)));
    BedrockClient.injectHttpClient(
        client,
        httpClientReturning(
            response(
                403,
                "{\"message\":\"Invalid API key: Bearer " + API_KEY + "\"}",
                "UnrecognizedClientException")));

    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertFalse(e.getMessage(), e.getMessage().contains(API_KEY));
    String logged = loggedWarnings();
    assertTrue(logged, logged.contains("Invalid API key: Bearer <REDACTED>"));
    assertFalse(logged, logged.contains(API_KEY));
  }

  @Test
  public void embed_errorBodyWithEscapedSecret_redactedInLog() throws Exception {
    BedrockClient client = newClient(bedrockModel(sessionKeys()));
    String escapedSecret = SECRET_KEY.replace("/", "\\/");
    BedrockClient.injectHttpClient(
        client,
        httpClientReturning(
            response(
                403,
                "{\"message\":\"signature mismatch, secret " + escapedSecret + "\"}",
                "InvalidSignatureException")));

    assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));

    String logged = loggedWarnings();
    assertTrue(logged, logged.contains("signature mismatch, secret <REDACTED>"));
    assertFalse(logged, logged.contains("K7MDENG"));
  }

  @Test
  public void redact_replacesEverySecretAndIgnoresEmptyOnes() {
    assertEquals(
        "key=<REDACTED> again=<REDACTED> other=<REDACTED>",
        BedrockClient.redact("key=abc again=abc other=xyz", List.of("abc", "", "xyz")));
    assertEquals("nothing to hide", BedrockClient.redact("nothing to hide", List.of()));
  }

  // ---- transport failures ----

  @Test
  public void embed_ioException_transient() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    BedrockClient.injectHttpClient(client, httpClientFailing(new IOException("stream reset")));

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertEquals(EmbeddingProviderTransientException.Reason.HTTP_IO_EXCEPTION, e.getReason());
  }

  @Test
  public void embed_requestTimeout_transientAndKeepsHttpClient() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient http = httpClientFailing(new HttpTimeoutException("request timed out"));
    BedrockClient.injectHttpClient(client, http);

    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertEquals(EmbeddingProviderTransientException.Reason.HTTP_TIMEOUT, e.getReason());
    // a slow response says nothing about the connection pool
    assertSame(http, client.httpClientForTesting());
  }

  @Test
  public void embed_connectFailures_renewHttpClient() throws Exception {
    for (Exception failure :
        new Exception[] {
          new HttpConnectTimeoutException("connect timed out"), new ConnectException("refused")
        }) {
      BedrockClient client = newClient(bedrockModel(staticKeys()));
      HttpClient http = httpClientFailing(failure);
      BedrockClient.injectHttpClient(client, http);

      assertThrows(
          EmbeddingProviderTransientException.class,
          () -> client.embed(List.of("hello"), context(DIMS)));

      assertNotSame(failure.toString(), http, client.httpClientForTesting());
    }
  }

  private static EmbeddingModelConfig bedrockModelIn(
      String region, BedrockEmbeddingCredentials credentials) {
    return bedrockModel(
        modelConfig(Optional.of(MODEL_ID), Optional.of(region), Optional.empty()),
        credentials,
        Optional.empty());
  }

  private static BedrockClient clientIn(String region, Clock clock) {
    return newClient(
        bedrockModelIn(region, staticKeys()),
        BedrockClientTest::noDefaultCredentials,
        BedrockClientTest::noDefaultRegion,
        new SimpleMeterRegistry(),
        clock);
  }

  /** Answers until {@code resolves} is cleared, then fails as an unknown host. */
  private static HttpClient httpClientResolvingWhile(AtomicBoolean resolves) throws Exception {
    return httpClient(
        ignored ->
            resolves.get()
                ? CompletableFuture.completedFuture(ok())
                : CompletableFuture.failedFuture(unresolvedHost()));
  }

  /** What the JDK client fails with when the host name doesn't resolve. */
  private static ConnectException unresolvedHost() {
    ConnectException failure = new ConnectException();
    failure.initCause(new UnresolvedAddressException());
    return failure;
  }

  @Test
  public void embed_regionalHostNeverResolves_nonTransientAfterGrace() throws Exception {
    // eu-centrl-1 passes the region check but has no Bedrock host
    ManualClock clock = new ManualClock();
    BedrockClient client = clientIn("eu-centrl-1", clock);
    BedrockClient.injectHttpClient(client, httpClientFailing(unresolvedHost()));

    EmbeddingProviderTransientException early =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));
    assertEquals(EmbeddingProviderTransientException.Reason.HTTP_IO_EXCEPTION, early.getReason());

    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE);
    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));
    assertTrue(
        e.getMessage(),
        e.getMessage().contains("Cannot resolve bedrock-runtime.eu-centrl-1.amazonaws.com"));
    assertTrue(e.getMessage(), e.getMessage().contains("check that region eu-centrl-1 exists"));
  }

  @Test
  public void embed_regionalHostStopsResolvingAfterSuccess_staysTransient() throws Exception {
    // a DNS outage, not a typo: the host has answered before. A region the SDK doesn't know, so
    // only that answer keeps it transient.
    ManualClock clock = new ManualClock();
    BedrockClient client = clientIn("eu-centrl-1", clock);
    AtomicBoolean resolves = new AtomicBoolean(true);
    BedrockClient.injectHttpClient(client, httpClientResolvingWhile(resolves));

    client.embed(List.of("hello"), context(DIMS));
    resolves.set(false);
    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE.multipliedBy(2));

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
  }

  @Test
  public void embed_knownRegionNeverResolves_staysTransient() throws Exception {
    // us-east-1 exists, so an unresolvable host is DNS trouble even right after a restart
    ManualClock clock = new ManualClock();
    BedrockClient client = clientIn("us-east-1", clock);
    BedrockClient.injectHttpClient(client, httpClientFailing(unresolvedHost()));

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE.multipliedBy(2));
    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));

    assertEquals(EmbeddingProviderTransientException.Reason.HTTP_IO_EXCEPTION, e.getReason());
    assertTrue(e.getMessage(), e.getMessage().contains("DNS or network trouble"));
  }

  @Test
  public void embed_chinaRegionNeverResolves_nonTransientAfterGrace() throws Exception {
    // known to the SDK, but its hosts live under amazonaws.com.cn, so the built one never resolves
    ManualClock clock = new ManualClock();
    BedrockClient client = clientIn("cn-north-1", clock);
    BedrockClient.injectHttpClient(client, httpClientFailing(unresolvedHost()));

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE);
    assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
  }

  @Test
  public void updateConfig_sameRegion_keepsHostState() throws Exception {
    ManualClock clock = new ManualClock();
    BedrockClient client = clientIn("eu-centrl-1", clock);
    AtomicBoolean resolves = new AtomicBoolean(true);
    BedrockClient.injectHttpClient(client, httpClientResolvingWhile(resolves));
    client.embed(List.of("hello"), context(DIMS));

    // e.g. rotated keys: the host is the same and has already answered
    client.updateConfig(bedrockModelIn("eu-centrl-1", sessionKeys()).query());
    resolves.set(false);

    // a fresh state would also pass the first failure, as the start of its grace window
    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE.multipliedBy(2));
    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
  }

  @Test
  public void updateConfig_whileBatchResolvesCredentials_answerCountsForOldRegionOnly()
      throws Exception {
    // the batch has read the old config and waits on instance metadata when the region changes
    CountDownLatch resolving = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean firstLookup = new AtomicBoolean(true);
    AwsCredentialsProvider slow =
        () -> {
          if (firstLookup.getAndSet(false)) {
            resolving.countDown();
            try {
              release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          return AwsBasicCredentials.create("AKIDLATER", "later-secret");
        };
    ManualClock clock = new ManualClock();
    BedrockClient client =
        newClient(
            bedrockModelIn("eu-centrl-1", BedrockEmbeddingCredentials.defaultChain()),
            () -> slow,
            BedrockClientTest::noDefaultRegion,
            new SimpleMeterRegistry(),
            clock);
    AtomicBoolean resolves = new AtomicBoolean(true);
    HttpClient http = httpClientResolvingWhile(resolves);
    BedrockClient.injectHttpClient(client, http);
    CompletableFuture<List<VectorOrError>> batch =
        CompletableFuture.supplyAsync(() -> client.embed(List.of("hello"), context(DIMS)));
    assertTrue(resolving.await(10, TimeUnit.SECONDS));

    client.updateConfig(
        bedrockModelIn("eu-westt-9", BedrockEmbeddingCredentials.defaultChain()).query());
    release.countDown();
    batch.get(10, TimeUnit.SECONDS);
    HttpRequest sent = captureRequests(http, 1).get(0);
    assertEquals("bedrock-runtime.eu-centrl-1.amazonaws.com", sent.uri().getHost());
    resolves.set(false);

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE);
    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));
    assertTrue(e.getMessage(), e.getMessage().contains("region eu-westt-9"));
  }

  @Test
  public void updateConfig_answerFromPreviousRegion_doesNotCountForNewRegion() throws Exception {
    // the batch was sent to the old region and answers after the switch
    ManualClock clock = new ManualClock();
    BedrockClient client = clientIn("eu-centrl-1", clock);
    CompletableFuture<HttpResponse<String>> held = new CompletableFuture<>();
    CountDownLatch sent = new CountDownLatch(1);
    AtomicBoolean resolves = new AtomicBoolean(true);
    BedrockClient.injectHttpClient(
        client,
        httpClient(
            ignored -> {
              if (!resolves.get()) {
                return CompletableFuture.failedFuture(unresolvedHost());
              }
              sent.countDown();
              return held;
            }));
    CompletableFuture<List<VectorOrError>> batch =
        CompletableFuture.supplyAsync(() -> client.embed(List.of("hello"), context(DIMS)));
    assertTrue(sent.await(10, TimeUnit.SECONDS));

    client.updateConfig(bedrockModelIn("eu-westt-9", staticKeys()).query());
    held.complete(ok());
    batch.get(10, TimeUnit.SECONDS);
    resolves.set(false);

    // the new region's own grace window starts with its first failure
    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE);
    EmbeddingProviderNonTransientException e =
        assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));
    assertTrue(e.getMessage(), e.getMessage().contains("region eu-westt-9"));
  }

  @Test
  public void embed_explicitEndpointNeverResolves_staysTransient() throws Exception {
    // providerEndpoint behaves as for the other providers; only the region-built host is judged
    ManualClock clock = new ManualClock();
    BedrockClient client =
        newClient(
            bedrockModel(
                defaultModelConfig(),
                staticKeys(),
                Optional.of("https://vpce-123.bedrock-runtime.us-east-1.vpce.amazonaws.com")),
            BedrockClientTest::noDefaultCredentials,
            BedrockClientTest::noDefaultRegion,
            new SimpleMeterRegistry(),
            clock);
    BedrockClient.injectHttpClient(client, httpClientFailing(unresolvedHost()));

    assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), context(DIMS)));
    clock.advance(BedrockClient.DEFAULT_CHAIN_GRACE.multipliedBy(2));
    EmbeddingProviderTransientException e =
        assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), context(DIMS)));
    assertEquals(EmbeddingProviderTransientException.Reason.HTTP_IO_EXCEPTION, e.getReason());
  }

  @Test
  public void renewAfterConnectionFailure_cooldownAndStaleCulpritAreIgnored() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient first = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, first);

    client.renewHttpClientAfterConnectionFailureForTesting(new IOException("boom"), first);
    HttpClient second = client.httpClientForTesting();
    assertNotSame(first, second);

    // a late failure from the client that was already replaced changes nothing
    client.renewHttpClientAfterConnectionFailureForTesting(new IOException("late"), first);
    assertSame(second, client.httpClientForTesting());
    // and a second failure inside the cooldown doesn't churn clients
    client.renewHttpClientAfterConnectionFailureForTesting(new IOException("again"), second);
    assertSame(second, client.httpClientForTesting());
  }

  @Test
  public void renewIfStale_replacesOnlyExpiredClient() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient first = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, first);

    client.renewHttpClientIfStaleForTesting();
    assertSame(first, client.httpClientForTesting());

    client.expireHttpClientForTesting();
    client.renewHttpClientIfStaleForTesting();
    assertNotSame(first, client.httpClientForTesting());
  }

  @Test
  public void embed_sendAsyncThrowsMidBatch_cancelsRequestsAlreadySent() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    CompletableFuture<HttpResponse<String>> first = new CompletableFuture<>();
    HttpClient http = mock(HttpClient.class);
    doReturn(first)
        .doThrow(new IllegalStateException("unexpected"))
        .when(http)
        .sendAsync(any(HttpRequest.class), anyBodyHandler());
    doReturn(true).when(http).awaitTermination(any(Duration.class));
    BedrockClient.injectHttpClient(client, http);

    assertThrows(
        IllegalStateException.class, () -> client.embed(List.of("one", "two"), context(DIMS)));

    // left running, it would keep its permit and the provider's quota
    assertTrue(first.isCancelled());
  }

  @Test
  public void embed_interruptedWhileWaiting_cancelsBatchAndRestoresInterruptFlag()
      throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    List<CompletableFuture<HttpResponse<String>>> sent = new ArrayList<>();
    // not httpClient(...): reading the request body would trip over the interrupt flag
    HttpClient http = mock(HttpClient.class);
    doAnswer(
            invocation -> {
              CompletableFuture<HttpResponse<String>> never = new CompletableFuture<>();
              sent.add(never);
              if (sent.size() == 2) {
                // sendAsync runs on the embedding thread: the interrupt lands once both are out
                Thread.currentThread().interrupt();
              }
              return never;
            })
        .when(http)
        .sendAsync(any(HttpRequest.class), anyBodyHandler());
    doReturn(true).when(http).awaitTermination(any(Duration.class));
    BedrockClient.injectHttpClient(client, http);

    try {
      EmbeddingProviderTransientException e =
          assertThrows(
              EmbeddingProviderTransientException.class,
              () -> client.embed(List.of("one", "two"), context(DIMS)));
      assertEquals(EmbeddingProviderTransientException.Reason.THREAD_INTERRUPTED, e.getReason());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      // clear the flag so it can't leak into the next test
      Thread.interrupted();
    }
    assertEquals(2, sent.size());
    assertTrue(sent.stream().allMatch(CompletableFuture::isCancelled));
  }

  @Test
  public void embed_interruptedBeforeSending_sendsNothing() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient http = mock(HttpClient.class);
    doReturn(true).when(http).awaitTermination(any(Duration.class));
    BedrockClient.injectHttpClient(client, http);

    Thread.currentThread().interrupt();
    try {
      EmbeddingProviderTransientException e =
          assertThrows(
              EmbeddingProviderTransientException.class,
              () -> client.embed(List.of("one", "two"), context(DIMS)));
      assertEquals(EmbeddingProviderTransientException.Reason.THREAD_INTERRUPTED, e.getReason());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    verify(http, never()).sendAsync(any(HttpRequest.class), anyBodyHandler());
  }

  @Test(timeout = 30_000)
  public void embed_sendAsyncThrows_doesNotLeakInFlightPermits() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    // the JDK client answers a shut-down client with a failed future; a throw from sendAsync is
    // a programming error, which must still give the permit back
    HttpClient broken = mock(HttpClient.class);
    doAnswer(
            invocation -> {
              throw new IllegalStateException("unexpected");
            })
        .when(broken)
        .sendAsync(any(HttpRequest.class), anyBodyHandler());
    doReturn(true).when(broken).awaitTermination(any(Duration.class));
    BedrockClient.injectHttpClient(client, broken);
    // more failed sends than there are permits
    for (int i = 0; i <= BedrockClient.MAX_IN_FLIGHT_REQUESTS; i++) {
      assertThrows(
          IllegalStateException.class, () -> client.embed(List.of("hello"), context(DIMS)));
    }

    BedrockClient.injectHttpClient(client, httpClientReturning(ok()));

    // would block forever had the failed sends kept their permits
    assertTrue(client.embed(List.of("hello"), context(DIMS)).get(0).vector.isPresent());
  }

  // ---- config updates ----

  @Test
  public void updateConfig_swapsRegionModelAndCredentials() throws Exception {
    BedrockClient client = newClient(bedrockModel(staticKeys()));
    HttpClient http = httpClientReturning(ok());
    BedrockClient.injectHttpClient(client, http);
    EmbeddingModelConfig updated =
        bedrockModel(
            modelConfig(
                Optional.of("us.amazon.titan-embed-text-v2:0"),
                Optional.of("us-west-2"),
                Optional.empty()),
            apiKey(API_KEY),
            Optional.empty());

    client.updateConfig(updated.query());
    client.embed(List.of("hello"), context(DIMS));

    HttpRequest request = captureRequest(http);
    assertEquals(
        "https://bedrock-runtime.us-west-2.amazonaws.com"
            + "/model/us.amazon.titan-embed-text-v2%3A0/invoke",
        request.uri().toString());
    assertEquals("Bearer " + API_KEY, header(request, "Authorization"));
  }

  // ---- helpers ----

  // ---- workload overrides ----

  @Test
  public void embed_collectionScanOverride_usedByIndexingClientOnly() throws Exception {
    // indexing may use its own region and credentials, e.g. a quota apart from queries
    BedrockModelConfig indexingModel =
        new BedrockModelConfig(
            Optional.empty(),
            Optional.of("eu-west-1"),
            Optional.empty(),
            Optional.of(2),
            Optional.empty(),
            Optional.empty(),
            Optional.empty());
    EmbeddingServiceConfig.WorkloadParams collectionScan =
        new EmbeddingServiceConfig.WorkloadParams(
            Optional.of(indexingModel),
            Optional.empty(),
            Optional.of(apiKey(API_KEY)),
            Optional.empty());
    EmbeddingModelConfig model =
        EmbeddingModelConfig.create(
            "titan-embed-text-v2",
            EmbeddingProvider.AWS_BEDROCK,
            new EmbeddingServiceConfig.EmbeddingConfig(
                Optional.empty(),
                defaultModelConfig(),
                RETRY_CONFIG,
                staticKeys(),
                Optional.empty(),
                Optional.of(collectionScan),
                Optional.empty(),
                Optional.empty(),
                true,
                Optional.empty()));
    BedrockModelConfig merged = (BedrockModelConfig) model.collectionScan().modelConfig();
    // fields the override leaves out come from the base config
    assertEquals(Optional.of(MODEL_ID), merged.modelId);
    assertEquals(DIMS, merged.getOutputDimensions());
    assertEquals(2, merged.getBatchSize());

    BedrockClient indexing =
        new BedrockClient(
            model,
            ServiceTier.COLLECTION_SCAN,
            model.collectionScan(),
            new MetricsFactory("embeddingClient", new SimpleMeterRegistry(), Tags.empty()),
            Optional.empty(),
            BedrockClientTest::noDefaultCredentials,
            BedrockClientTest::noDefaultRegion,
            CLOCK);
    HttpClient indexingHttp = httpClientReturning(ok());
    BedrockClient.injectHttpClient(indexing, indexingHttp);
    BedrockClient query = newClient(model);
    HttpClient queryHttp = httpClientReturning(ok());
    BedrockClient.injectHttpClient(query, queryHttp);

    indexing.embed(List.of("doc"), context(DIMS));
    query.embed(List.of("question"), context(DIMS));

    HttpRequest indexingRequest = captureRequest(indexingHttp);
    assertEquals("bedrock-runtime.eu-west-1.amazonaws.com", indexingRequest.uri().getHost());
    assertEquals("Bearer " + API_KEY, header(indexingRequest, "Authorization"));
    HttpRequest queryRequest = captureRequest(queryHttp);
    assertEquals(US_EAST_1_INVOKE_URL, queryRequest.uri().toString());
    assertSignatureValid(queryRequest, SECRET_KEY, "us-east-1");
  }

  // ---- against a local HTTP server ----

  /** Plain-HTTP stand-in for Bedrock Runtime that records what reached it. */
  private static final class LocalBedrock implements AutoCloseable {
    record Received(String rawPath, Headers headers, String body) {}

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();

    /** {@code answer} maps a request's inputText to status, x-amzn-ErrorType and body. */
    LocalBedrock(Function<String, Answer> answer) throws IOException {
      this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      this.server.createContext(
          "/",
          exchange -> {
            String body =
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            this.received.add(
                new Received(
                    exchange.getRequestURI().getRawPath(), exchange.getRequestHeaders(), body));
            Answer reply =
                answer.apply(BsonDocument.parse(body).getString("inputText").getValue());
            if (!reply.errorType().isEmpty()) {
              exchange.getResponseHeaders().add("x-amzn-ErrorType", reply.errorType());
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
              out.write(bytes);
            }
          });
      this.server.start();
    }

    String endpoint() {
      return "http://127.0.0.1:" + this.server.getAddress().getPort();
    }

    List<Received> received() {
      return this.received;
    }

    @Override
    public void close() {
      this.server.stop(0);
    }
  }

  private record Answer(int status, String errorType, String body) {
    static Answer ok() {
      return new Answer(200, "", OK_BODY);
    }
  }

  private static BedrockClient clientFor(LocalBedrock server, BedrockEmbeddingCredentials creds) {
    // the real JDK HttpClient, nothing injected
    return newClient(bedrockModel(defaultModelConfig(), creds, Optional.of(server.endpoint())));
  }

  @Test
  public void embed_localServer_signedRequestsOverRealHttp() throws Exception {
    try (LocalBedrock server = new LocalBedrock(text -> Answer.ok())) {
      BedrockClient client = clientFor(server, staticKeys());

      List<VectorOrError> results = client.embed(List.of("one", "", "two"), context(DIMS));

      assertEquals(0.2f, floats(results.get(0))[1], 1e-6f);
      assertEquals(VectorOrError.EMPTY_INPUT_ERROR, results.get(1));
      assertEquals(0.2f, floats(results.get(2))[1], 1e-6f);
      assertEquals(2, server.received().size());
      for (LocalBedrock.Received request : server.received()) {
        assertEquals("/model/amazon.titan-embed-text-v2%3A0/invoke", request.rawPath());
        // a non-default port is part of the signed host
        assertEquals(
            server.endpoint().substring("http://".length()), request.headers().getFirst("Host"));
        assertEquals("application/json", request.headers().getFirst("Content-Type"));
        assertSignatureValid(
            request.headers()::getFirst,
            request.rawPath(),
            request.body(),
            SECRET_KEY,
            "us-east-1");
      }
    }
  }

  @Test
  public void embed_localServer_apiKeySentAsBearer() throws Exception {
    try (LocalBedrock server = new LocalBedrock(text -> Answer.ok())) {
      BedrockClient client = clientFor(server, apiKey(API_KEY));

      client.embed(List.of("hello"), context(DIMS));

      Headers headers = server.received().get(0).headers();
      assertEquals("Bearer " + API_KEY, headers.getFirst("Authorization"));
      assertNull(headers.getFirst("X-Amz-Date"));
    }
  }

  @Test
  public void embed_localServer_errorAnswersOverRealHttp() throws Exception {
    String tooManyTokens = "{\"message\":\"Too many input tokens\"}";
    try (LocalBedrock server =
        new LocalBedrock(
            text ->
                switch (text) {
                  case "too long" ->
                      new Answer(
                          400,
                          "ValidationException:http://internal.amazon.com/coral/",
                          tooManyTokens);
                  case "throttled" ->
                      new Answer(
                          429,
                          "ThrottlingException:http://internal.amazon.com/coral/",
                          "{\"message\":\"Too many requests, please wait\"}");
                  default -> Answer.ok();
                })) {
      BedrockClient client = clientFor(server, staticKeys());

      List<VectorOrError> results = client.embed(List.of("fine", "too long"), context(DIMS));
      assertTrue(results.get(0).vector.isPresent());
      String error = results.get(1).errorMessage.orElseThrow();
      assertTrue(error, error.contains("HTTP 400 ValidationException"));
      assertTrue(error, error.contains("8192-token limit"));

      assertThrows(
          EmbeddingProviderRateLimitException.class,
          () -> client.embed(List.of("throttled"), context(DIMS)));
    }
  }

  private static final Pattern AUTHORIZATION =
      Pattern.compile(
          "AWS4-HMAC-SHA256 Credential=([^/]+)/(\\d{8})/([^/]+)/([^/]+)/aws4_request, "
              + "SignedHeaders=([^,]+), Signature=([0-9a-f]{64})");

  /**
   * Recompute the SigV4 signature from the request as it goes on the wire, with nothing but the
   * JDK, and compare it with the one the client sent. Follows the published algorithm: canonical
   * request, string to sign, derived signing key.
   */
  private static void assertSignatureValid(HttpRequest request, String secretKey, String region)
      throws Exception {
    assertSignatureValid(
        // the JDK client sets Host from the URI
        name -> name.equals("host") ? request.uri().getHost() : header(request, name),
        request.uri().getRawPath(),
        requestBody(request),
        secretKey,
        region);
  }

  /** Same check on the headers, path and body as some server received them. */
  private static void assertSignatureValid(
      Function<String, String> header,
      String rawPath,
      String body,
      String secretKey,
      String region)
      throws Exception {
    Matcher matcher = AUTHORIZATION.matcher(header.apply("Authorization"));
    assertTrue(header.apply("Authorization"), matcher.matches());
    String date = matcher.group(2);
    assertEquals(region, matcher.group(3));
    assertEquals("bedrock", matcher.group(4));
    String signedHeaders = matcher.group(5);
    String amzDate = header.apply("X-Amz-Date");
    assertTrue(amzDate.startsWith(date));

    StringBuilder canonicalHeaders = new StringBuilder();
    for (String name : signedHeaders.split(";")) {
      canonicalHeaders.append(name).append(':').append(header.apply(name).trim()).append('\n');
    }
    assertTrue("host must be signed", signedHeaders.contains("host"));
    assertTrue("x-amz-date must be signed", signedHeaders.contains("x-amz-date"));

    // every service but S3 URI-encodes each path segment twice in the canonical request
    String canonicalPath = rawPath.replace("%", "%25");
    String canonicalRequest =
        String.join(
            "\n",
            "POST",
            canonicalPath,
            "",
            canonicalHeaders.toString(),
            signedHeaders,
            sha256Hex(body.getBytes(StandardCharsets.UTF_8)));
    String scope = date + "/" + region + "/bedrock/aws4_request";
    String stringToSign =
        String.join(
            "\n",
            "AWS4-HMAC-SHA256",
            amzDate,
            scope,
            sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
    byte[] dateKey = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), date);
    byte[] signingKey = hmac(hmac(hmac(dateKey, region), "bedrock"), "aws4_request");

    assertEquals(HexFormat.of().formatHex(hmac(signingKey, stringToSign)), matcher.group(6));
  }

  private static byte[] hmac(byte[] key, String data) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
  }

  private static String sha256Hex(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static String requestBody(HttpRequest request) throws Exception {
    HttpRequest.BodyPublisher publisher = request.bodyPublisher().orElseThrow();
    List<byte[]> chunks = new ArrayList<>();
    CountDownLatch latch = new CountDownLatch(1);
    publisher.subscribe(
        new Flow.Subscriber<ByteBuffer>() {
          @Override
          public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
          }

          @Override
          public void onNext(ByteBuffer item) {
            byte[] chunk = new byte[item.remaining()];
            item.get(chunk);
            chunks.add(chunk);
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
    assertTrue(latch.await(5, TimeUnit.SECONDS));
    StringBuilder body = new StringBuilder();
    for (byte[] chunk : chunks) {
      body.append(new String(chunk, StandardCharsets.UTF_8));
    }
    return body.toString();
  }
}
