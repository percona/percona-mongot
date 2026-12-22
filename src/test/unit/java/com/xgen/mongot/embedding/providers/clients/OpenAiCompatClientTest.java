package com.xgen.mongot.embedding.providers.clients;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.xgen.mongot.embedding.EmbeddingRequestContext;
import com.xgen.mongot.embedding.VectorOrError;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderNonTransientException;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderTransientException;
import com.xgen.mongot.embedding.providers.configs.EmbeddingModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EmbeddingProvider;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.ServiceTier;
import com.xgen.mongot.index.definition.quantization.VectorAutoEmbedQuantization;
import com.xgen.mongot.util.DeploymentEnvironment;
import com.xgen.mongot.util.bson.FloatVector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

public class OpenAiCompatClientTest {

  private static final EmbeddingServiceConfig.ErrorHandlingConfig RETRY_CONFIG =
      new EmbeddingServiceConfig.ErrorHandlingConfig(3, 10L, 10L, 0.1);

  private static EmbeddingRequestContext floatContext() {
    return new EmbeddingRequestContext(
        "testdb", "testIndex", "testCollection", 3, VectorAutoEmbedQuantization.FLOAT);
  }

  private static EmbeddingModelConfig openAiModel(Optional<String> apiKey) {
    return openAiModel(apiKey, Optional.empty());
  }

  private static EmbeddingModelConfig openAiModel(
      Optional<String> apiKey, Optional<String> authHeaderName) {
    return openAiModel(
        apiKey,
        authHeaderName,
        new EmbeddingServiceConfig.OpenAiModelConfig(
            Optional.empty(), Optional.of(96), Optional.of(120_000), Optional.empty()));
  }

  private static EmbeddingModelConfig openAiModel(
      Optional<String> apiKey,
      Optional<String> authHeaderName,
      EmbeddingServiceConfig.OpenAiModelConfig modelConfig) {
    return openAiModel(
        new EmbeddingServiceConfig.OpenAiEmbeddingCredentials(apiKey, authHeaderName), modelConfig);
  }

  private static EmbeddingModelConfig openAiModel(
      EmbeddingServiceConfig.OpenAiEmbeddingCredentials creds,
      EmbeddingServiceConfig.OpenAiModelConfig modelConfig) {
    return openAiModel(creds, modelConfig, Optional.of("http://localhost:11434/v1/embeddings"));
  }

  private static EmbeddingModelConfig openAiModel(
      EmbeddingServiceConfig.OpenAiEmbeddingCredentials creds,
      EmbeddingServiceConfig.OpenAiModelConfig modelConfig,
      Optional<String> providerEndpoint) {
    EmbeddingServiceConfig.EmbeddingConfig config =
        new EmbeddingServiceConfig.EmbeddingConfig(
            Optional.empty(),
            modelConfig,
            RETRY_CONFIG,
            creds,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            true,
            providerEndpoint,
            false,
            Optional.empty());
    return EmbeddingModelConfig.create("bge-m3", EmbeddingProvider.OPENAI_COMPATIBLE, config);
  }

  private static OpenAiCompatClient newClient(EmbeddingModelConfig model) {
    return newClient(model, ServiceTier.QUERY);
  }

  private static OpenAiCompatClient newClient(EmbeddingModelConfig model, ServiceTier tier) {
    EmbeddingClientFactory factory =
        new EmbeddingClientFactory(new SimpleMeterRegistry(), DeploymentEnvironment.COMMUNITY);
    EmbeddingModelConfig.ConsolidatedWorkloadParams params =
        switch (tier) {
          case QUERY -> model.query();
          case CHANGE_STREAM -> model.changeStream();
          case COLLECTION_SCAN -> model.collectionScan();
        };
    ClientInterface client = factory.createEmbeddingClient(model, tier, params);
    assertTrue(
        "Expected OPENAI_COMPATIBLE provider to build an OpenAiCompatClient",
        client instanceof OpenAiCompatClient);
    return (OpenAiCompatClient) client;
  }

  private static String base64Floats(float... values) {
    ByteBuffer buffer =
        ByteBuffer.allocate(values.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
    for (float value : values) {
      buffer.putFloat(value);
    }
    return Base64.getEncoder().encodeToString(buffer.array());
  }

  private static HttpClient mockHttpClient(int statusCode, String body) throws Exception {
    HttpClient mockClient = mock(HttpClient.class);
    HttpResponse<String> mockResponse = mock(HttpResponse.class);
    doReturn(statusCode).when(mockResponse).statusCode();
    doReturn(body).when(mockResponse).body();
    doReturn(mockResponse)
        .when(mockClient)
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    doReturn(true).when(mockClient).awaitTermination(any(Duration.class));
    return mockClient;
  }

  @Test
  public void embed_decodesBase64FloatEmbeddings() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    String body =
        String.format(
            "{\"object\":\"list\",\"data\":[{\"embedding\":\"%s\",\"index\":0}],"
                + "\"usage\":{\"total_tokens\":1}}",
            base64Floats(1f, 2f, 3f));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, body));

    List<VectorOrError> results = client.embed(List.of("hello"), floatContext());

    assertEquals(1, results.size());
    assertTrue(results.get(0).vector.isPresent());
    assertEquals(3, results.get(0).vector.get().numDimensions());
  }

  @Test
  public void embed_emptyInputsReturnEmptyInputError() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, "{\"data\":[]}"));

    List<VectorOrError> results = client.embed(List.of("", ""), floatContext());

    assertEquals(2, results.size());
    assertEquals(VectorOrError.EMPTY_INPUT_ERROR, results.get(0));
    assertEquals(VectorOrError.EMPTY_INPUT_ERROR, results.get(1));
  }

  @Test
  public void embed_invalidRequestFailsFastAsPerInputError() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    OpenAiCompatClient.injectHttpClient(
        client, mockHttpClient(400, "{\"error\":{\"message\":\"bad model\"}}"));

    List<VectorOrError> results = client.embed(List.of("hello"), floatContext());

    assertEquals(1, results.size());
    assertTrue(results.get(0).errorMessage.isPresent());
    assertTrue(results.get(0).vector.isEmpty());
  }

  @Test
  public void embed_invalidRequestKeepsEmptyInputAsEmptyInputErrorSingleton() throws Exception {
    // Empty inputs are a local validation error, not a provider error: on a 400/422 the returned
    // per-input results must still map an originally-empty input to the EMPTY_INPUT_ERROR
    // singleton (as on the success path), not a fresh VectorOrError wrapping the batch error.
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    OpenAiCompatClient.injectHttpClient(
        client, mockHttpClient(400, "{\"error\":{\"message\":\"bad model\"}}"));

    List<VectorOrError> results = client.embed(List.of("", "hello"), floatContext());

    assertEquals(2, results.size());
    assertSame(VectorOrError.EMPTY_INPUT_ERROR, results.get(0));
    assertTrue(results.get(1).errorMessage.isPresent());
  }

  @Test
  public void embed_nonFloatQuantizationFailsFast() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, "{\"data\":[]}"));

    EmbeddingRequestContext scalarContext =
        new EmbeddingRequestContext(
            "testdb", "testIndex", "testCollection", 3, VectorAutoEmbedQuantization.SCALAR);

    org.junit.Assert.assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("hello"), scalarContext));
  }

  @Test
  public void embed_attachesBearerHeaderOnlyWhenApiKeyPresent() throws Exception {
    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));

    // With API key -> Authorization header present.
    OpenAiCompatClient withKey = newClient(openAiModel(Optional.of("secret-key")));
    HttpClient withKeyHttp = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(withKey, withKeyHttp);
    withKey.embed(List.of("hello"), floatContext());
    HttpRequest withKeyRequest = captureRequest(withKeyHttp);
    assertTrue(withKeyRequest.headers().firstValue("Authorization").isPresent());
    assertEquals("Bearer secret-key", withKeyRequest.headers().firstValue("Authorization").get());

    // Without API key -> no Authorization header (keyless local engine).
    OpenAiCompatClient withoutKey = newClient(openAiModel(Optional.empty()));
    HttpClient withoutKeyHttp = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(withoutKey, withoutKeyHttp);
    withoutKey.embed(List.of("hello"), floatContext());
    HttpRequest withoutKeyRequest = captureRequest(withoutKeyHttp);
    assertFalse(withoutKeyRequest.headers().firstValue("Authorization").isPresent());
  }

  @Test
  public void embed_usesAzureApiKeyHeaderWhenConfigured() throws Exception {
    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));

    // authHeaderName=api-key (Azure OpenAI) -> raw key in api-key header, no Bearer, no
    // Authorization header.
    OpenAiCompatClient client =
        newClient(openAiModel(Optional.of("secret-key"), Optional.of("api-key")));
    HttpClient http = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(client, http);
    client.embed(List.of("hello"), floatContext());
    HttpRequest request = captureRequest(http);
    assertEquals("secret-key", request.headers().firstValue("api-key").orElse(null));
    assertFalse(request.headers().firstValue("Authorization").isPresent());
  }

  @Test
  public void embed_azureShapedEndpoint_uriRoundTripsWithApiVersionQueryString() throws Exception {
    // Azure's per-deployment URL carries a required `api-version` query parameter.
    // buildRequestConfig builds the URI once via URI.create() and buildRequest passes that same
    // URI straight into HttpRequest.Builder with no re-parsing, so the query string must survive
    // untouched end to end.
    String azureEndpoint =
        "https://my-resource.openai.azure.com/openai/deployments/text-embedding-3-small/embeddings"
            + "?api-version=2024-02-01";
    EmbeddingServiceConfig.OpenAiEmbeddingCredentials creds =
        new EmbeddingServiceConfig.OpenAiEmbeddingCredentials(
            Optional.of("secret-key"), Optional.of("api-key"));
    EmbeddingServiceConfig.EmbeddingConfig config =
        new EmbeddingServiceConfig.EmbeddingConfig(
            Optional.empty(),
            new EmbeddingServiceConfig.OpenAiModelConfig(
                Optional.of(1536), Optional.of(96), Optional.of(120_000), Optional.empty()),
            RETRY_CONFIG,
            creds,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            true,
            Optional.of(azureEndpoint),
            false,
            Optional.empty());
    EmbeddingModelConfig model =
        EmbeddingModelConfig.create(
            "text-embedding-3-small", EmbeddingProvider.OPENAI_COMPATIBLE, config);
    OpenAiCompatClient client = newClient(model);

    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));
    HttpClient http = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(client, http);
    client.embed(List.of("hello"), floatContext());

    HttpRequest request = captureRequest(http);
    assertEquals(azureEndpoint, request.uri().toString());
  }

  @Test
  public void embed_modelIdSentVerbatimAsWireModelField_regardlessOfDeploymentPathSegment()
      throws Exception {
    // The wire `model` field is always the catalog key (this.modelId), independent of whatever
    // deployment segment appears in the URL path. This pins today's behavior: if manual Azure
    // verification finds the wire model must instead match the deployment name, update this test
    // alongside the fix rather than discovering the gap from scratch.
    String azureEndpoint =
        "https://my-resource.openai.azure.com/openai/deployments/my-embed-deploy/embeddings"
            + "?api-version=2024-02-01";
    EmbeddingServiceConfig.OpenAiEmbeddingCredentials creds =
        new EmbeddingServiceConfig.OpenAiEmbeddingCredentials(
            Optional.of("secret-key"), Optional.of("api-key"));
    EmbeddingServiceConfig.EmbeddingConfig config =
        new EmbeddingServiceConfig.EmbeddingConfig(
            Optional.empty(),
            new EmbeddingServiceConfig.OpenAiModelConfig(
                Optional.of(1536), Optional.of(96), Optional.of(120_000), Optional.empty()),
            RETRY_CONFIG,
            creds,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            true,
            Optional.of(azureEndpoint),
            false,
            Optional.empty());
    EmbeddingModelConfig model =
        EmbeddingModelConfig.create("my-catalog-key", EmbeddingProvider.OPENAI_COMPATIBLE, config);
    OpenAiCompatClient client = newClient(model);

    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));
    HttpClient http = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(client, http);
    client.embed(List.of("hello"), floatContext());

    BsonDocument sentBody = BsonDocument.parse(requestBody(captureRequest(http)));
    assertEquals("my-catalog-key", sentBody.getString("model").getValue());
  }

  @Test
  public void embed_forwardsDimensionsOnlyWhenOptedIn() throws Exception {
    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));

    // forwardDimensions=true -> `dimensions` in request body, and the value is the index's
    // resolved numDimensions from the context (512), NOT the catalog default (1536). one client
    // serves many indexes, so the per-request dimension must win.
    EmbeddingServiceConfig.OpenAiModelConfig withForward =
        new EmbeddingServiceConfig.OpenAiModelConfig(
            Optional.of(1536),
            Optional.of(96),
            Optional.of(120_000),
            Optional.empty(),
            Optional.of(true));
    OpenAiCompatClient forwardClient =
        newClient(openAiModel(Optional.empty(), Optional.empty(), withForward));
    HttpClient forwardHttp = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(forwardClient, forwardHttp);
    EmbeddingRequestContext forwardContext =
        new EmbeddingRequestContext(
            "testdb", "testIndex", "testCollection", 512, VectorAutoEmbedQuantization.FLOAT);
    forwardClient.embed(List.of("hello"), forwardContext);
    String forwardBody = requestBody(captureRequest(forwardHttp));
    assertTrue(
        "Expected the context dimension forwarded when opted in: " + forwardBody,
        forwardBody.contains("\"dimensions\"") && forwardBody.contains("512"));
    assertFalse(
        "Catalog default must not be forwarded; the per-request dimension wins: " + forwardBody,
        forwardBody.contains("1536"));

    // default (no forwardDimensions): outputDimensions is set but NOT forwarded
    // (local engines reject the dimensions field).
    EmbeddingServiceConfig.OpenAiModelConfig noForward =
        new EmbeddingServiceConfig.OpenAiModelConfig(
            Optional.of(768), Optional.of(96), Optional.of(120_000), Optional.empty());
    OpenAiCompatClient defaultClient =
        newClient(openAiModel(Optional.empty(), Optional.empty(), noForward));
    HttpClient defaultHttp = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(defaultClient, defaultHttp);
    defaultClient.embed(List.of("hello"), floatContext());
    String defaultBody = requestBody(captureRequest(defaultHttp));
    assertFalse(
        "Expected no dimensions field by default: " + defaultBody,
        defaultBody.contains("\"dimensions\""));
  }

  @Test
  public void embed_prependsTierAwarePrefix() throws Exception {
    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));
    EmbeddingServiceConfig.OpenAiModelConfig withPrefixes =
        new EmbeddingServiceConfig.OpenAiModelConfig(
            Optional.empty(),
            Optional.of(96),
            Optional.of(120_000),
            Optional.empty(),
            Optional.empty(),
            Optional.of("search_query: "),
            Optional.of("search_document: "));
    EmbeddingModelConfig model = openAiModel(Optional.empty(), Optional.empty(), withPrefixes);

    // QUERY tier -> queryPrefix.
    OpenAiCompatClient queryClient = newClient(model, ServiceTier.QUERY);
    HttpClient queryHttp = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(queryClient, queryHttp);
    queryClient.embed(List.of("hello"), floatContext());
    assertTrue(requestBody(captureRequest(queryHttp)).contains("search_query: hello"));

    // Indexing tier (collection scan) -> documentPrefix.
    OpenAiCompatClient scanClient = newClient(model, ServiceTier.COLLECTION_SCAN);
    HttpClient scanHttp = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(scanClient, scanHttp);
    scanClient.embed(List.of("hello"), floatContext());
    assertTrue(requestBody(captureRequest(scanHttp)).contains("search_document: hello"));

    // No prefixes configured -> input sent verbatim.
    OpenAiCompatClient plainClient = newClient(openAiModel(Optional.empty()), ServiceTier.QUERY);
    HttpClient plainHttp = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(plainClient, plainHttp);
    plainClient.embed(List.of("hello"), floatContext());
    assertFalse(requestBody(captureRequest(plainHttp)).contains("search_query"));
  }

  private static EmbeddingModelConfig cohereModel() {
    return openAiModel(
        Optional.empty(),
        Optional.empty(),
        new EmbeddingServiceConfig.OpenAiModelConfig(
            Optional.empty(),
            Optional.of(96),
            Optional.of(120_000),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.of("query"),
            Optional.of("document")));
  }

  private static BsonDocument sentBody(EmbeddingModelConfig model, ServiceTier tier)
      throws Exception {
    OpenAiCompatClient client = newClient(model, tier);
    HttpClient http =
        mockHttpClient(
            200,
            String.format(
                "{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f)));
    OpenAiCompatClient.injectHttpClient(client, http);
    client.embed(List.of("hello"), floatContext());
    return BsonDocument.parse(requestBody(captureRequest(http)));
  }

  @Test
  public void embed_queryTierWithInputTypes_sendsQueryInputType() throws Exception {
    BsonDocument body = sentBody(cohereModel(), ServiceTier.QUERY);

    assertEquals(new BsonString("query"), body.get("input_type"));
  }

  @Test
  public void embed_indexingTierWithInputTypes_sendsDocumentInputType() throws Exception {
    BsonDocument body = sentBody(cohereModel(), ServiceTier.CHANGE_STREAM);

    assertEquals(new BsonString("document"), body.get("input_type"));
  }

  @Test
  public void embed_noInputTypes_omitsInputTypeField() throws Exception {
    BsonDocument body = sentBody(openAiModel(Optional.empty()), ServiceTier.QUERY);

    assertNull(body.get("input_type"));
  }

  @Test
  public void embed_rateLimited429_throwsTransient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(429, "{\"error\":\"rate limit\"}"));

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));
  }

  @Test
  public void embed_rateLimited429WithRetryAfterHeader_ignoresHeaderAndThrowsTransient()
      throws Exception {
    // Regression test documenting CURRENT intentional behavior: 429 handling here is shared
    // OPENAI_COMPATIBLE/EmbeddingProviderManager retry-loop behavior, not Azure-specific, and does
    // not parse Retry-After -- retries use fixed exponential backoff from ErrorHandlingConfig
    // regardless of what the server suggests. If a future change adds real Retry-After handling,
    // update this test as part of that change rather than treating a failure here as a regression.
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient mockClient = mock(HttpClient.class);
    HttpResponse<String> mockResponse = mock(HttpResponse.class);
    doReturn(429).when(mockResponse).statusCode();
    doReturn("{\"error\":\"rate limit\"}").when(mockResponse).body();
    doReturn(HttpHeaders.of(Map.of("Retry-After", List.of("120")), (name, value) -> true))
        .when(mockResponse)
        .headers();
    doReturn(mockResponse)
        .when(mockClient)
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    doReturn(true).when(mockClient).awaitTermination(any(Duration.class));
    OpenAiCompatClient.injectHttpClient(client, mockClient);

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));

    // Discriminating assertion: proves the header is never inspected, not just "still throws
    // transient" -- which would pass trivially even after Retry-After parsing was added.
    org.mockito.Mockito.verify(mockResponse, org.mockito.Mockito.never()).headers();
  }

  @Test
  public void embed_authFailure401or403_throwsNonTransient() throws Exception {
    // A bad/missing API key must fail fast (non-transient), not be retried as a transient error.
    for (int statusCode : new int[] {401, 403}) {
      OpenAiCompatClient client = newClient(openAiModel(Optional.of("bad-key")));
      OpenAiCompatClient.injectHttpClient(
          client, mockHttpClient(statusCode, "{\"error\":\"unauthorized\"}"));

      org.junit.Assert.assertThrows(
          "HTTP " + statusCode + " should be non-transient",
          EmbeddingProviderNonTransientException.class,
          () -> client.embed(List.of("hello"), floatContext()));
    }
  }

  @Test
  public void embed_timeout408_throwsTransient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(408, "{\"error\":\"timeout\"}"));

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));
  }

  @Test
  public void embed_serverError500_throwsTransient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(500, "internal error"));

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));
  }

  @Test
  public void embed_otherClientErrors_throwNonTransient() throws Exception {
    // A misconfigured providerEndpoint (wrong path/port) is a permanent error: retrying the
    // identical request would only get the identical result, so these must fail fast rather than
    // burn retries as if they were transient.
    for (int statusCode : new int[] {404, 405, 410}) {
      OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
      OpenAiCompatClient.injectHttpClient(client, mockHttpClient(statusCode, "not found"));

      org.junit.Assert.assertThrows(
          "HTTP " + statusCode + " should be non-transient",
          EmbeddingProviderNonTransientException.class,
          () -> client.embed(List.of("hello"), floatContext()));
    }
  }

  @Test
  public void embed_errorResponseEchoesAuthHeader_redactsApiKeyInAllStatusPaths() throws Exception {
    // Simulates a misconfigured gateway/proxy that echoes request headers (including
    // Authorization) back in its error body -- a real gateway-misconfiguration pattern. The API
    // key must be redacted from every status-code error path, not just the buildRequest failure.
    String echoedKeyBody =
        "{\"error\":\"upstream rejected\",\"headers\":{\"Authorization\":\"Bearer secret-key\"}}";

    // 400/422: fails fast as a per-input error (not thrown).
    OpenAiCompatClient badRequestClient = newClient(openAiModel(Optional.of("secret-key")));
    OpenAiCompatClient.injectHttpClient(badRequestClient, mockHttpClient(400, echoedKeyBody));
    String badRequestMessage =
        badRequestClient.embed(List.of("hello"), floatContext()).get(0).errorMessage.orElseThrow();
    assertFalse(
        "API key must be redacted from 400 error message: " + badRequestMessage,
        badRequestMessage.contains("secret-key"));

    // 429: thrown directly as EmbeddingProviderTransientException.
    OpenAiCompatClient rateLimitClient = newClient(openAiModel(Optional.of("secret-key")));
    OpenAiCompatClient.injectHttpClient(rateLimitClient, mockHttpClient(429, echoedKeyBody));
    EmbeddingProviderTransientException rateLimitException =
        org.junit.Assert.assertThrows(
            EmbeddingProviderTransientException.class,
            () -> rateLimitClient.embed(List.of("hello"), floatContext()));
    assertFalse(
        "API key must be redacted from 429 error message: " + rateLimitException.getMessage(),
        rateLimitException.getMessage().contains("secret-key"));

    // 408: rethrown as HttpTimeoutException, wrapped as EmbeddingProviderTransientException.
    OpenAiCompatClient timeoutClient = newClient(openAiModel(Optional.of("secret-key")));
    OpenAiCompatClient.injectHttpClient(timeoutClient, mockHttpClient(408, echoedKeyBody));
    EmbeddingProviderTransientException timeoutException =
        org.junit.Assert.assertThrows(
            EmbeddingProviderTransientException.class,
            () -> timeoutClient.embed(List.of("hello"), floatContext()));
    String timeoutMessage =
        timeoutException.getCause() != null ? timeoutException.getCause().getMessage() : "";
    assertFalse(
        "API key must be redacted from 408 error message: " + timeoutMessage,
        timeoutMessage.contains("secret-key"));

    // 401/403: thrown directly as EmbeddingProviderNonTransientException.
    OpenAiCompatClient authClient = newClient(openAiModel(Optional.of("secret-key")));
    OpenAiCompatClient.injectHttpClient(authClient, mockHttpClient(401, echoedKeyBody));
    EmbeddingProviderNonTransientException authException =
        org.junit.Assert.assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> authClient.embed(List.of("hello"), floatContext()));
    assertFalse(
        "API key must be redacted from 401 error message: " + authException.getMessage(),
        authException.getMessage().contains("secret-key"));
  }

  @Test
  public void embed_fewerVectorsThanInputs_throwsTransient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    // Two non-empty inputs but the engine returns a single embedding.
    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, body));

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello", "world"), floatContext()));
  }

  @Test
  public void embed_outOfOrderResponseData_matchesVectorsByIndexNotArrayOrder() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    // The backend returns the second input's vector first: array order != request order. Vectors
    // must be matched by `index`, not by position in `data[]`.
    String body =
        String.format(
            "{\"data\":["
                + "{\"embedding\":\"%s\",\"index\":1},"
                + "{\"embedding\":\"%s\",\"index\":0}"
                + "]}",
            base64Floats(4f, 5f, 6f), base64Floats(1f, 2f, 3f));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, body));

    List<VectorOrError> results = client.embed(List.of("first", "second"), floatContext());

    assertEquals(2, results.size());
    assertEquals(
        "input 'first' (request index 0) must get the vector tagged index 0",
        1f,
        ((FloatVector) results.get(0).vector.orElseThrow()).getFloatVector()[0],
        0f);
    assertEquals(
        "input 'second' (request index 1) must get the vector tagged index 1",
        4f,
        ((FloatVector) results.get(1).vector.orElseThrow()).getFloatVector()[0],
        0f);
  }

  @Test
  public void embed_mixedEmptyAndNonEmptyInputs_backfillsEmptyInputErrors() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    // One embedding for the single non-empty input; the empty input gets a back-filled error.
    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, body));

    List<VectorOrError> results = client.embed(List.of("", "hello"), floatContext());

    assertEquals(2, results.size());
    assertEquals(VectorOrError.EMPTY_INPUT_ERROR, results.get(0));
    assertTrue(results.get(1).vector.isPresent());
  }

  @Test
  public void embed_malformedResponseBody_throwsTransient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    // Valid JSON but missing the required `data` field -> parse error -> transient (retryable).
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, "{\"object\":\"list\"}"));

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));
  }

  @Test
  public void embed_malformedResponseEchoingKey_redactsKeyAndDropsCause() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.of("secret-key")));
    // JsonCodec.fromJson puts the whole unparseable body into its exception message
    OpenAiCompatClient.injectHttpClient(
        client, mockHttpClient(200, "<html>bad key secret-key</html>"));

    EmbeddingProviderTransientException e =
        org.junit.Assert.assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), floatContext()));
    assertFalse(e.getMessage().contains("secret-key"));
    assertNull(e.getCause());
  }

  @Test
  public void embed_interruptedDuringSend_throwsTransientAndRestoresInterruptFlag()
      throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient http = mockHttpClient(200, "{}");
    doThrow(new InterruptedException("interrupted"))
        .when(http)
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    OpenAiCompatClient.injectHttpClient(client, http);

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));

    assertTrue("Interrupt flag must be restored", Thread.interrupted());
  }

  @Test
  public void embed_connectTimeout_renewsHttpClientAndThrowsTransient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient http = mockHttpClient(200, "{}");
    doThrow(new HttpConnectTimeoutException("connect timed out"))
        .when(http)
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    OpenAiCompatClient.injectHttpClient(client, http);

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));

    assertTrue(
        "Expected a fresh HttpClient after a connect timeout", httpClientField(client) != http);
  }

  @Test
  public void embed_connectionLayerIoException_renewsHttpClient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient http = mockHttpClient(200, "{}");
    doThrow(new IOException("connection reset by peer"))
        .when(http)
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    OpenAiCompatClient.injectHttpClient(client, http);

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));

    assertTrue(
        "Expected a fresh HttpClient after a connection-layer failure",
        httpClientField(client) != http);
  }

  @Test
  public void embed_sslFailureCause_renewsHttpClient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient http = mockHttpClient(200, "{}");
    doThrow(new IOException(new SSLException("handshake failed")))
        .when(http)
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    OpenAiCompatClient.injectHttpClient(client, http);

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));

    assertTrue("Expected a fresh HttpClient after a TLS failure", httpClientField(client) != http);
  }

  @Test
  public void embed_nonConnectionIoException_keepsHttpClient() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient http = mockHttpClient(200, "{}");
    doThrow(new IOException("truncated body"))
        .when(http)
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    OpenAiCompatClient.injectHttpClient(client, http);

    org.junit.Assert.assertThrows(
        EmbeddingProviderTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));

    assertTrue(
        "A non-connection IOException must not renew the HttpClient",
        httpClientField(client) == http);
  }

  @Test
  public void renewHttpClientIfStale_replacesClientAfterRefreshInterval() throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient http = mockHttpClient(200, "{}");
    OpenAiCompatClient.injectHttpClient(client, http);

    // Not stale yet -> kept.
    client.renewHttpClientIfStaleForTesting();
    assertTrue("Client must be kept before the refresh interval", httpClientField(client) == http);

    // Age the client past the refresh interval -> replaced.
    setHttpClientCreatedEpochMs(
        client, System.currentTimeMillis() - Duration.ofMinutes(11).toMillis());
    client.renewHttpClientIfStaleForTesting();
    assertTrue(
        "Client must be replaced after the refresh interval", httpClientField(client) != http);
  }

  @Test
  public void renewHttpClientAfterConnectionFailure_skipsWhenClientAlreadyReplaced()
      throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient current = mockHttpClient(200, "{}");
    OpenAiCompatClient.injectHttpClient(client, current);

    // The failing client was already replaced (different reference) -> no duplicate renewal.
    HttpClient staleCulprit = mockHttpClient(200, "{}");
    client.renewHttpClientAfterConnectionFailureForTesting(
        new IOException("connection reset"), staleCulprit);

    assertTrue(
        "Renewal must be skipped when the culprit client was already replaced",
        httpClientField(client) == current);
  }

  @Test
  public void renewHttpClientAfterConnectionFailure_cooldownSuppressesRepeatedRenewals()
      throws Exception {
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()));
    HttpClient original = mockHttpClient(200, "{}");
    OpenAiCompatClient.injectHttpClient(client, original);

    // First failure during the outage -> renews immediately (no prior connection-failure renewal).
    client.renewHttpClientAfterConnectionFailureForTesting(
        new IOException("connection reset"), original);
    HttpClient afterFirstRenewal = httpClientField(client);
    assertTrue("First connection failure must renew immediately", afterFirstRenewal != original);

    // Sustained outage: the new client also fails right away -> within the cooldown, so the
    // client must NOT be renewed again (avoids a shutdown thread per failed request).
    client.renewHttpClientAfterConnectionFailureForTesting(
        new IOException("connection reset"), afterFirstRenewal);
    assertTrue(
        "Renewal within the cooldown window must be suppressed",
        httpClientField(client) == afterFirstRenewal);

    // Cooldown has elapsed -> the next failure renews again.
    setLastConnectionFailureRenewalEpochMs(
        client, System.currentTimeMillis() - Duration.ofSeconds(6).toMillis());
    client.renewHttpClientAfterConnectionFailureForTesting(
        new IOException("connection reset"), afterFirstRenewal);
    assertTrue(
        "Renewal must resume once the cooldown has elapsed",
        httpClientField(client) != afterFirstRenewal);
  }

  @Test
  public void updateConfig_appliesNewCredentialsPrefixAndDimensions() throws Exception {
    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));
    // Start keyless with no prefix and no dimensions forwarding.
    OpenAiCompatClient client = newClient(openAiModel(Optional.empty()), ServiceTier.QUERY);

    EmbeddingServiceConfig.OpenAiModelConfig newModelConfig =
        new EmbeddingServiceConfig.OpenAiModelConfig(
            Optional.of(768),
            Optional.of(96),
            Optional.of(120_000),
            Optional.empty(),
            Optional.of(true),
            Optional.of("search_query: "),
            Optional.of("search_document: "));
    EmbeddingModelConfig updated =
        openAiModel(Optional.of("new-key"), Optional.of("api-key"), newModelConfig);
    client.updateConfig(updated.query());

    HttpClient http = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(client, http);
    client.embed(List.of("hello"), floatContext());

    HttpRequest request = captureRequest(http);
    assertEquals("new-key", request.headers().firstValue("api-key").orElse(null));
    String sentBody = requestBody(request);
    assertTrue(sentBody.contains("search_query: hello"));
    assertTrue(sentBody.contains("\"dimensions\""));
  }

  @Test
  public void updateConfig_nonOpenAiWorkloadParams_fallsBackToDefaults() throws Exception {
    String body =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));
    OpenAiCompatClient client =
        newClient(openAiModel(Optional.of("secret-key"), Optional.of("api-key")));

    // A non-OpenAI (Voyage) config exercises the defensive fallbacks: no key, default
    // Authorization header, no prefix, and the default endpoint.
    EmbeddingServiceConfig.VoyageEmbeddingCredentials voyageCreds =
        new EmbeddingServiceConfig.VoyageEmbeddingCredentials("token", "2024-10-15T22:32:20.925Z");
    EmbeddingServiceConfig.EmbeddingConfig voyageConfig =
        new EmbeddingServiceConfig.EmbeddingConfig(
            Optional.empty(),
            new EmbeddingServiceConfig.VoyageModelConfig(
                Optional.of(1024),
                Optional.of(EmbeddingServiceConfig.TruncationOption.NONE),
                Optional.of(100),
                Optional.of(120_000)),
            RETRY_CONFIG,
            voyageCreds,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            true,
            Optional.empty(),
            false,
            Optional.empty());
    EmbeddingModelConfig voyageModel =
        EmbeddingModelConfig.create(
            "voyage-4", EmbeddingServiceConfig.EmbeddingProvider.VOYAGE, voyageConfig);
    client.updateConfig(voyageModel.query());

    HttpClient http = mockHttpClient(200, body);
    OpenAiCompatClient.injectHttpClient(client, http);
    client.embed(List.of("hello"), floatContext());

    HttpRequest request = captureRequest(http);
    assertEquals(OpenAiCompatClient.DEFAULT_ENDPOINT, request.uri().toString());
    assertFalse(request.headers().firstValue("api-key").isPresent());
    assertFalse(request.headers().firstValue("Authorization").isPresent());
  }

  @Test
  public void embed_invalidAuthHeader_redactsApiKeyInError() throws Exception {
    // An invalid header name makes HttpRequest.Builder throw IllegalArgumentException; the client
    // must wrap it as transient and redact the API key from the message.
    OpenAiCompatClient client =
        newClient(openAiModel(Optional.of("secret-key"), Optional.of("bad\nheader")));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, "{}"));

    EmbeddingProviderTransientException e =
        org.junit.Assert.assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), floatContext()));

    String message = String.valueOf(e.getCause() != null ? e.getCause().getMessage() : "");
    assertFalse("API key must be redacted: " + message, message.contains("secret-key"));
  }

  @Test
  public void embed_invalidAuthHeaderValue_doesNotLeakApiKeyViaCauseChain() throws Exception {
    // A control character in the API key makes HttpRequest.Builder reject the header *value*; the
    // JDK's own IllegalArgumentException message embeds the raw value (e.g. "invalid header value:
    // \"Bearer secret-api-key\""). The client must not surface that unredacted message
    // anywhere in the thrown exception's cause chain, even though it's out of its control.
    String apiKey = "secret-api-key" + (char) 1;
    OpenAiCompatClient client = newClient(openAiModel(Optional.of(apiKey)));
    OpenAiCompatClient.injectHttpClient(client, mockHttpClient(200, "{}"));

    EmbeddingProviderTransientException e =
        org.junit.Assert.assertThrows(
            EmbeddingProviderTransientException.class,
            () -> client.embed(List.of("hello"), floatContext()));

    for (Throwable t = e; t != null; t = t.getCause()) {
      String message = String.valueOf(t.getMessage());
      assertFalse("API key must not leak via cause chain: " + message, message.contains(apiKey));
    }
  }

  private static HttpClient httpClientField(OpenAiCompatClient client) throws Exception {
    Field field = OpenAiCompatClient.class.getDeclaredField("httpClient");
    field.setAccessible(true);
    return (HttpClient) field.get(client);
  }

  private static void setHttpClientCreatedEpochMs(OpenAiCompatClient client, long epochMs)
      throws Exception {
    Field field = OpenAiCompatClient.class.getDeclaredField("httpClientCreatedEpochMs");
    field.setAccessible(true);
    field.setLong(client, epochMs);
  }

  private static void setLastConnectionFailureRenewalEpochMs(
      OpenAiCompatClient client, long epochMs) throws Exception {
    Field field = OpenAiCompatClient.class.getDeclaredField("lastConnectionFailureRenewalEpochMs");
    field.setAccessible(true);
    field.setLong(client, epochMs);
  }

  @Test
  public void embed_entraIdAuth_sendsBearerTokenInsteadOfApiKeyHeader() throws Exception {
    HttpClient embeddingHttpClient = mockHttpClientSequence(200);
    OpenAiCompatClient client = entraIdClient(embeddingHttpClient, "entra-token-1");

    List<VectorOrError> results = client.embed(List.of("hello"), floatContext());

    assertEquals(Optional.empty(), results.get(0).errorMessage);
    HttpRequest request = captureRequest(embeddingHttpClient);
    assertEquals(
        Optional.of("Bearer entra-token-1"), request.headers().firstValue("Authorization"));
    // authHeaderName (api-key) is ignored in Entra ID mode
    assertEquals(Optional.empty(), request.headers().firstValue("api-key"));
  }

  @Test
  public void embed_entraId401_refreshesTokenAndRetriesOnce() throws Exception {
    HttpClient embeddingHttpClient = mockHttpClientSequence(401, 200);
    OpenAiCompatClient client = entraIdClient(embeddingHttpClient, "stale-token", "fresh-token");

    List<VectorOrError> results = client.embed(List.of("hello"), floatContext());

    assertEquals(Optional.empty(), results.get(0).errorMessage);
    List<HttpRequest> requests = captureRequests(embeddingHttpClient, 2);
    assertEquals(
        Optional.of("Bearer stale-token"), requests.get(0).headers().firstValue("Authorization"));
    assertEquals(
        Optional.of("Bearer fresh-token"), requests.get(1).headers().firstValue("Authorization"));
  }

  @Test
  public void embed_entraId401Twice_throwsNonTransientWithRoleHint() throws Exception {
    HttpClient embeddingHttpClient = mockHttpClientSequence(401, 401);
    OpenAiCompatClient client = entraIdClient(embeddingHttpClient, "token-1", "token-2");

    EmbeddingProviderNonTransientException e =
        org.junit.Assert.assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), floatContext()));

    assertTrue(e.getMessage(), e.getMessage().contains("Cognitive Services User"));
    assertFalse(e.getMessage(), e.getMessage().contains("token-2"));
    captureRequests(embeddingHttpClient, 2);
  }

  @Test
  public void embed_entraId403_failsWithoutRetry() throws Exception {
    HttpClient embeddingHttpClient = mockHttpClientSequence(403);
    OpenAiCompatClient client = entraIdClient(embeddingHttpClient, "token-1");

    org.junit.Assert.assertThrows(
        EmbeddingProviderNonTransientException.class,
        () -> client.embed(List.of("hello"), floatContext()));

    captureRequests(embeddingHttpClient, 1);
  }

  @Test
  public void embed_entraId400EchoingBareToken_redactsToken() throws Exception {
    HttpClient embeddingHttpClient =
        mockHttpClient(400, "{\"error\":\"bad request\",\"token\":\"entra-token-1\"}");
    OpenAiCompatClient client = entraIdClient(embeddingHttpClient, "entra-token-1");

    String message =
        client.embed(List.of("hello"), floatContext()).get(0).errorMessage.orElseThrow();

    assertTrue(message, message.contains("bad request"));
    assertFalse(message, message.contains("entra-token-1"));
  }

  @Test
  public void embed_entraIdHttpEndpoint_failsBeforeFetchingToken() throws Exception {
    assertEntraIdEndpointRejected(
        Optional.of("http://my-resource.openai.azure.com/openai/v1/embeddings"));
  }

  @Test
  public void embed_entraIdWithoutEndpoint_failsBeforeFetchingToken() throws Exception {
    assertEntraIdEndpointRejected(Optional.empty());
  }

  private static void assertEntraIdEndpointRejected(Optional<String> providerEndpoint)
      throws Exception {
    EmbeddingModelConfig model = entraIdModel(providerEndpoint);
    HttpClient tokenHttpClient = mock(HttpClient.class);
    HttpClient embeddingHttpClient = mock(HttpClient.class);
    OpenAiCompatClient client = newClient(model);
    OpenAiCompatClient.injectTokenProvider(
        client,
        new EntraTokenProvider(
            ((EmbeddingServiceConfig.OpenAiEmbeddingCredentials) model.query().credentials())
                .entraId.orElseThrow(),
            tokenHttpClient,
            System::currentTimeMillis));
    OpenAiCompatClient.injectHttpClient(client, embeddingHttpClient);

    EmbeddingProviderNonTransientException e =
        org.junit.Assert.assertThrows(
            EmbeddingProviderNonTransientException.class,
            () -> client.embed(List.of("hello"), floatContext()));

    assertTrue(e.getMessage(), e.getMessage().contains("https URL of the Azure resource"));
    verifyNoInteractions(tokenHttpClient, embeddingHttpClient);
  }

  private static EmbeddingModelConfig entraIdModel() {
    return entraIdModel(Optional.of("https://my-resource.openai.azure.com/openai/v1/embeddings"));
  }

  private static EmbeddingModelConfig entraIdModel(Optional<String> providerEndpoint) {
    EmbeddingServiceConfig.EntraIdCredentials entraId =
        new EmbeddingServiceConfig.EntraIdCredentials(
            EmbeddingServiceConfig.EntraIdCredentials.Type.MANAGED_IDENTITY,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            EmbeddingServiceConfig.EntraIdCredentials.DEFAULT_SCOPE);
    return openAiModel(
        new EmbeddingServiceConfig.OpenAiEmbeddingCredentials(
            Optional.empty(), Optional.of("api-key"), Optional.of(entraId)),
        new EmbeddingServiceConfig.OpenAiModelConfig(
            Optional.empty(), Optional.of(96), Optional.of(120_000), Optional.empty()),
        providerEndpoint);
  }

  /** Client whose token provider answers successive token fetches with the given tokens. */
  private static OpenAiCompatClient entraIdClient(HttpClient embeddingHttpClient, String... tokens)
      throws Exception {
    HttpClient tokenHttpClient = mock(HttpClient.class);
    Object[] responses =
        Arrays.stream(tokens)
            .map(
                token -> {
                  HttpResponse<String> response = mock(HttpResponse.class);
                  doReturn(200).when(response).statusCode();
                  doReturn("{\"access_token\":\"" + token + "\",\"expires_in\":3600}")
                      .when(response)
                      .body();
                  return CompletableFuture.completedFuture(response);
                })
            .toArray();
    doReturn(responses[0], Arrays.copyOfRange(responses, 1, responses.length))
        .when(tokenHttpClient)
        .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    OpenAiCompatClient client = newClient(entraIdModel());
    OpenAiCompatClient.injectTokenProvider(
        client,
        new EntraTokenProvider(
            ((EmbeddingServiceConfig.OpenAiEmbeddingCredentials)
                    entraIdModel().query().credentials())
                .entraId.orElseThrow(),
            tokenHttpClient,
            System::currentTimeMillis));
    OpenAiCompatClient.injectHttpClient(client, embeddingHttpClient);
    return client;
  }

  /** Mock embedding HttpClient answering successive sends with the given statuses. */
  private static HttpClient mockHttpClientSequence(int... statusCodes) throws Exception {
    String okBody =
        String.format("{\"data\":[{\"embedding\":\"%s\",\"index\":0}]}", base64Floats(1f, 2f, 3f));
    Object[] responses =
        Arrays.stream(statusCodes)
            .mapToObj(
                status -> {
                  HttpResponse<String> response = mock(HttpResponse.class);
                  doReturn(status).when(response).statusCode();
                  doReturn(status == 200 ? okBody : "{\"error\":\"unauthorized\"}")
                      .when(response)
                      .body();
                  return response;
                })
            .toArray();
    HttpClient client = mock(HttpClient.class);
    doReturn(responses[0], Arrays.copyOfRange(responses, 1, responses.length))
        .when(client)
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    doReturn(true).when(client).awaitTermination(any(Duration.class));
    return client;
  }

  private static List<HttpRequest> captureRequests(HttpClient httpClient, int count)
      throws Exception {
    ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
    org.mockito.Mockito.verify(httpClient, org.mockito.Mockito.times(count))
        .send(captor.capture(), any(HttpResponse.BodyHandler.class));
    return captor.getAllValues();
  }

  private static HttpRequest captureRequest(HttpClient httpClient) throws Exception {
    ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
    org.mockito.Mockito.verify(httpClient)
        .send(captor.capture(), any(HttpResponse.BodyHandler.class));
    return captor.getValue();
  }

  /** Reads the JSON body out of the request's {@link HttpRequest.BodyPublisher}. */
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
