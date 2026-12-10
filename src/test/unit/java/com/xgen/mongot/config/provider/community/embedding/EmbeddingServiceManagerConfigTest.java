package com.xgen.mongot.config.provider.community.embedding;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.BedrockEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.BedrockModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EmbeddingProvider;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.HuggingFaceEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.HuggingFaceModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.OpenAiEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.OpenAiModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.VoyageEmbeddingCredentials;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.Test;
import org.slf4j.LoggerFactory;

public class EmbeddingServiceManagerConfigTest {

  private static final ch.qos.logback.classic.Logger CONFIG_LOGGER =
      (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(EmbeddingServiceManagerConfig.class);

  private static EmbeddingServiceManagerConfig loadWithTestCredentials() {
    EmbeddingServiceManagerConfig.VoyageCredentials credentials =
        new EmbeddingServiceManagerConfig.VoyageCredentials(
            new VoyageEmbeddingCredentials("test-query-key"),
            new VoyageEmbeddingCredentials("test-indexing-key"));

    Optional<EmbeddingServiceManagerConfig> result =
        EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(Optional.of(credentials));

    assertTrue("Expected non-empty Optional", result.isPresent());
    return result.get();
  }

  @Test
  public void loadEmbeddingServiceConfig_withValidCredentials_returnsConfig() {
    EmbeddingServiceManagerConfig config = loadWithTestCredentials();

    // Verify that configs were loaded from the YAML file
    assertFalse("Expected at least one config", config.configs().isEmpty());

    // Verify expected models are present (from embedding-service-configs.yml)
    Map<String, EmbeddingProvider> expectedModels =
        Map.of(
            "voyage-4-large", EmbeddingProvider.VOYAGE,
            "voyage-4", EmbeddingProvider.VOYAGE,
            "voyage-4-lite", EmbeddingProvider.VOYAGE,
            "voyage-code-3", EmbeddingProvider.VOYAGE,
            "bge-m3", EmbeddingProvider.OPENAI_COMPATIBLE,
            "nomic-embed-text", EmbeddingProvider.OPENAI_COMPATIBLE);
    Map<String, EmbeddingProvider> actualModels =
        config.configs().stream()
            .collect(
                Collectors.toMap(
                    serviceConfig -> serviceConfig.modelName,
                    serviceConfig -> serviceConfig.embeddingProvider));

    assertEquals(
        "Expected all models from YAML to be loaded with their providers",
        expectedModels,
        actualModels);

    // Verify credentials were injected/parsed for every config
    for (EmbeddingServiceConfig serviceConfig : config.configs()) {
      assertNotNull(
          "Expected credentials to be present for model: " + serviceConfig.modelName,
          serviceConfig.embeddingConfig.credentialsBase);
    }
  }

  @Test
  public void loadEmbeddingServiceConfig_voyage4_loadsSupportedDimensions() {
    EmbeddingServiceManagerConfig.VoyageCredentials credentials =
        new EmbeddingServiceManagerConfig.VoyageCredentials(
            new VoyageEmbeddingCredentials("test-query-key"),
            new VoyageEmbeddingCredentials("test-indexing-key"));

    EmbeddingServiceManagerConfig config =
        EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(Optional.of(credentials))
            .orElseThrow();

    EmbeddingServiceConfig voyage4 =
        config.configs().stream()
            .filter(serviceConfig -> serviceConfig.modelName.equals("voyage-4"))
            .findFirst()
            .orElseThrow();

    assertEquals(
        Optional.of(List.of(256, 512, 1024, 2048)),
        ((EmbeddingServiceConfig.VoyageModelConfig) voyage4.embeddingConfig.modelConfigBase)
            .supportedDimensions);
  }

  @Test
  public void loadEmbeddingServiceConfig_openAiCompatModels_parseWithOpenAiTypes() {
    EmbeddingServiceManagerConfig config = loadWithTestCredentials();

    EmbeddingServiceConfig bgeM3 =
        config.configs().stream()
            .filter(c -> c.modelName.equals("bge-m3"))
            .findFirst()
            .orElseThrow();

    assertEquals(EmbeddingProvider.OPENAI_COMPATIBLE, bgeM3.embeddingProvider);
    assertTrue(
        "Expected OpenAiModelConfig for OPENAI_COMPATIBLE model",
        bgeM3.embeddingConfig.modelConfigBase instanceof OpenAiModelConfig);
    assertTrue(
        "Expected OpenAiEmbeddingCredentials for OPENAI_COMPATIBLE model",
        bgeM3.embeddingConfig.credentialsBase instanceof OpenAiEmbeddingCredentials);
    // Keyless local engine: no API key injected.
    assertTrue(
        "Expected no API key for keyless local engine",
        ((OpenAiEmbeddingCredentials) bgeM3.embeddingConfig.credentialsBase).apiKey.isEmpty());
    assertEquals(
        Optional.of("http://localhost:11434/v1/embeddings"),
        bgeM3.embeddingConfig.providerEndpoint);
  }

  @Test
  public void loadEmbeddingServiceConfig_noCredentials_dropsVoyageKeepsOpenAiCompat() {
    Optional<EmbeddingServiceManagerConfig> result =
        EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(Optional.empty());

    assertTrue(
        "Expected config to load even without Voyage credentials (keyless local deployments)",
        result.isPresent());

    Map<String, EmbeddingProvider> actualModels =
        result.get().configs().stream()
            .collect(
                Collectors.toMap(
                    serviceConfig -> serviceConfig.modelName,
                    serviceConfig -> serviceConfig.embeddingProvider));

    // Voyage models require an API key and are dropped; OPENAI_COMPATIBLE models (optional key)
    // remain.
    Map<String, EmbeddingProvider> expectedModels =
        Map.of(
            "bge-m3", EmbeddingProvider.OPENAI_COMPATIBLE,
            "nomic-embed-text", EmbeddingProvider.OPENAI_COMPATIBLE);
    assertEquals(
        "Expected only OPENAI_COMPATIBLE models to remain without Voyage credentials",
        expectedModels,
        actualModels);
  }

  @Test
  public void loadEmbeddingServiceConfig_onDiskOverride_loadsFromFile() throws Exception {
    // An on-disk catalog fully replaces the bundled one: only the model defined in the file should
    // be present. This backs the "edit file + restart" workflow for adding/overriding models.
    String catalog =
        """
        configs:
          - modelName: custom-on-disk-model
            embeddingProvider: OPENAI_COMPATIBLE
            config:
              providerEndpoint: http://localhost:9999/v1/embeddings
              modelConfig:
                batchSize: 8
                batchTokenLimit: 1000
              errorHandlingConfig:
                maxRetries: 3
                initialRetryWaitMs: 100
                maxRetryWaitMs: 1000
                jitter: 0.1
              credentials: {}
        """;
    Path catalogFile = Files.createTempFile("embedding-service-configs", ".yml");
    try {
      Files.writeString(catalogFile, catalog, StandardCharsets.UTF_8);

      Optional<EmbeddingServiceManagerConfig> result =
          EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(
              Optional.empty(), Optional.of(catalogFile));

      assertTrue("Expected config to load from the on-disk catalog", result.isPresent());
      Map<String, EmbeddingProvider> actualModels =
          result.get().configs().stream()
              .collect(
                  Collectors.toMap(
                      serviceConfig -> serviceConfig.modelName,
                      serviceConfig -> serviceConfig.embeddingProvider));
      assertEquals(
          "Expected only the model defined in the on-disk catalog",
          Map.of("custom-on-disk-model", EmbeddingProvider.OPENAI_COMPATIBLE),
          actualModels);
    } finally {
      Files.deleteIfExists(catalogFile);
    }
  }

  @Test
  public void loadEmbeddingServiceConfig_azureOpenAiExample_parsesEndToEnd() throws Exception {
    // Mirrors the shipped catalog's commented Azure example verbatim (uncommented) -- see
    // src/main/resources/config/community/embedding-service-configs.yml. Keep these two in sync:
    // if you edit one, edit the other. It's a separate copy rather than a read of the real
    // resource because loadEmbeddingServiceConfig_withValidCredentials_returnsConfig asserts an
    // exact Map.of of catalog models, which uncommenting the shipped block would break.
    String catalog =
        """
        configs:
          - modelName: text-embedding-3-small
            embeddingProvider: OPENAI_COMPATIBLE
            config:
              providerEndpoint: https://my-resource.openai.azure.com/openai/deployments/text-embedding-3-small/embeddings?api-version=2024-02-01
              modelConfig:
                batchSize: 96
                batchTokenLimit: 120000
                outputDimensions: 1536
                quantization: float
                forwardDimensions: true
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 200
                maxRetryWaitMs: 10000
                jitter: 0.1
              credentials:
                apiKey: "test-azure-key"
                authHeaderName: api-key
        """;
    Path catalogFile = Files.createTempFile("embedding-service-configs-azure", ".yml");
    try {
      Files.writeString(catalogFile, catalog, StandardCharsets.UTF_8);

      Optional<EmbeddingServiceManagerConfig> result =
          EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(
              Optional.empty(), Optional.of(catalogFile));

      assertTrue("Expected the Azure catalog to load", result.isPresent());
      EmbeddingServiceConfig azureConfig =
          result.get().configs().stream()
              .filter(c -> c.modelName.equals("text-embedding-3-small"))
              .findFirst()
              .orElseThrow();

      assertEquals(EmbeddingProvider.OPENAI_COMPATIBLE, azureConfig.embeddingProvider);
      assertTrue(
          "Expected OpenAiModelConfig for OPENAI_COMPATIBLE model",
          azureConfig.embeddingConfig.modelConfigBase instanceof OpenAiModelConfig);
      assertTrue(
          "Expected OpenAiEmbeddingCredentials for OPENAI_COMPATIBLE model",
          azureConfig.embeddingConfig.credentialsBase instanceof OpenAiEmbeddingCredentials);

      OpenAiModelConfig modelConfig =
          (OpenAiModelConfig) azureConfig.embeddingConfig.modelConfigBase;
      assertEquals(Optional.of(1536), modelConfig.outputDimensions);
      assertTrue(modelConfig.shouldForwardDimensions());

      assertTrue(
          "Expected the per-deployment endpoint's api-version query string to survive parsing",
          azureConfig.embeddingConfig.providerEndpoint.orElseThrow().contains("?api-version="));

      OpenAiEmbeddingCredentials creds =
          (OpenAiEmbeddingCredentials) azureConfig.embeddingConfig.credentialsBase;
      assertEquals(Optional.of("api-key"), creds.authHeaderName);
      // Load-bearing: every other OPENAI_COMPATIBLE entry in the shipped catalog is keyless
      // (credentials: {}), so nothing else in this suite proves a catalog-supplied apiKey
      // actually survives parsing for this provider. If this comes back empty, that's an
      // in-scope bug, not a test mistake.
      assertEquals(Optional.of("test-azure-key"), creds.apiKey);
    } finally {
      Files.deleteIfExists(catalogFile);
    }
  }

  private static String shippedHuggingFaceExample() throws Exception {
    return shippedExample("bge-small-en-v1.5");
  }

  /**
   * Uncomments one of the shipped catalog's commented examples, so the tests can't drift from the
   * template users copy. The block starts at its {@code # - modelName:} line and runs while lines
   * stay commented.
   */
  private static String shippedExample(String modelName) throws Exception {
    String catalog;
    try (InputStream in =
        EmbeddingServiceManagerConfigTest.class
            .getClassLoader()
            .getResourceAsStream("config/community/embedding-service-configs.yml")) {
      assertNotNull("bundled catalog must be on the classpath", in);
      catalog = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    List<String> lines = List.of(catalog.split("\n"));
    int start = lines.indexOf("  # - modelName: " + modelName);
    assertTrue(modelName + " example block not found in the shipped catalog", start >= 0);
    List<String> block = new ArrayList<>();
    for (String line : lines.subList(start, lines.size())) {
      if (!line.startsWith("  # ")) {
        break;
      }
      block.add("  " + line.substring("  # ".length()));
    }
    return "configs:\n" + String.join("\n", block) + "\n";
  }

  private static Optional<EmbeddingServiceManagerConfig> loadCatalog(String yaml) throws Exception {
    Path catalogFile = Files.createTempFile("embedding-service-configs-hf", ".yml");
    try {
      Files.writeString(catalogFile, yaml, StandardCharsets.UTF_8);
      return EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(
          Optional.empty(), Optional.of(catalogFile));
    } finally {
      Files.deleteIfExists(catalogFile);
    }
  }

  @Test
  public void loadEmbeddingServiceConfig_huggingFaceShippedExample_parsesEndToEnd()
      throws Exception {
    String catalog =
        shippedHuggingFaceExample()
            .replace("\"<your-hugging-face-access-token>\"", "\"hf_test_token\"");

    Optional<EmbeddingServiceManagerConfig> result = loadCatalog(catalog);

    assertTrue("Expected the Hugging Face catalog example to load", result.isPresent());
    assertEquals(1, result.get().configs().size());
    EmbeddingServiceConfig hf = result.get().configs().get(0);
    assertEquals(EmbeddingProvider.HUGGINGFACE_INFERENCE, hf.embeddingProvider);
    assertEquals("bge-small-en-v1.5", hf.modelName);

    HuggingFaceModelConfig modelConfig =
        (HuggingFaceModelConfig) hf.embeddingConfig.modelConfigBase;
    assertEquals(Optional.of("BAAI/bge-small-en-v1.5"), modelConfig.modelId);
    assertEquals(Optional.of(384), modelConfig.outputDimensions);
    assertEquals(32, modelConfig.getBatchSize());
    assertTrue(modelConfig.shouldTruncate());
    assertEquals(Optional.empty(), hf.embeddingConfig.providerEndpoint);

    HuggingFaceEmbeddingCredentials creds =
        (HuggingFaceEmbeddingCredentials) hf.embeddingConfig.credentialsBase;
    assertEquals(Optional.of("hf_test_token"), creds.apiToken);
  }

  @Test
  public void loadEmbeddingServiceConfig_huggingFaceWithoutToken_skippedOthersKept()
      throws Exception {
    String catalog =
        shippedHuggingFaceExample().replace("\"<your-hugging-face-access-token>\"", "\"\"")
            + """
              - modelName: bge-m3
                embeddingProvider: OPENAI_COMPATIBLE
                config:
                  providerEndpoint: http://localhost:11434/v1/embeddings
                  modelConfig:
                    outputDimensions: 1024
                  errorHandlingConfig:
                    maxRetries: 10
                    initialRetryWaitMs: 200
                    maxRetryWaitMs: 10000
                    jitter: 0.1
                  credentials: {}
              - modelName: no-credentials-block
                embeddingProvider: HUGGINGFACE_INFERENCE
                config:
                  modelConfig:
                    outputDimensions: 384
                  errorHandlingConfig:
                    maxRetries: 10
                    initialRetryWaitMs: 200
                    maxRetryWaitMs: 10000
                    jitter: 0.1
              - modelName: blank-endpoint
                embeddingProvider: HUGGINGFACE_INFERENCE
                config:
                  providerEndpoint: ""
                  modelConfig:
                    outputDimensions: 384
                  errorHandlingConfig:
                    maxRetries: 10
                    initialRetryWaitMs: 200
                    maxRetryWaitMs: 10000
                    jitter: 0.1
              - modelName: query-token-only
                embeddingProvider: HUGGINGFACE_INFERENCE
                config:
                  modelConfig:
                    outputDimensions: 384
                  errorHandlingConfig:
                    maxRetries: 10
                    initialRetryWaitMs: 200
                    maxRetryWaitMs: 10000
                    jitter: 0.1
                  query:
                    credentials:
                      apiToken: hf_query_only
              - modelName: empty-query-override
                embeddingProvider: HUGGINGFACE_INFERENCE
                config:
                  modelConfig:
                    outputDimensions: 384
                  errorHandlingConfig:
                    maxRetries: 10
                    initialRetryWaitMs: 200
                    maxRetryWaitMs: 10000
                    jitter: 0.1
                  credentials:
                    apiToken: hf_base
                  query:
                    credentials: {}
              - modelName: blank-changestream-override
                embeddingProvider: HUGGINGFACE_INFERENCE
                config:
                  modelConfig:
                    outputDimensions: 384
                  errorHandlingConfig:
                    maxRetries: 10
                    initialRetryWaitMs: 200
                    maxRetryWaitMs: 10000
                    jitter: 0.1
                  credentials:
                    apiToken: hf_base
                  changeStream:
                    credentials:
                      apiToken: " "
            """;

    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    CONFIG_LOGGER.addAppender(appender);
    Optional<EmbeddingServiceManagerConfig> result;
    try {
      result = loadCatalog(catalog);
    } finally {
      CONFIG_LOGGER.detachAppender(appender);
    }

    assertTrue(result.isPresent());
    assertEquals(
        Map.of("bge-m3", EmbeddingProvider.OPENAI_COMPATIBLE),
        result.get().configs().stream()
            .collect(Collectors.toMap(c -> c.modelName, c -> c.embeddingProvider)));
    assertEquals(
        6,
        appender.list.stream()
            .filter(e -> e.getLevel() == Level.WARN)
            .filter(e -> e.getFormattedMessage().contains("Skipping Hugging Face embedding model"))
            .count());
  }

  @Test
  public void loadEmbeddingServiceConfig_huggingFaceTokensOnEveryWorkload_loads() throws Exception {
    String catalog =
        """
        configs:
          - modelName: bge-small-en-v1.5
            embeddingProvider: HUGGINGFACE_INFERENCE
            config:
              modelConfig:
                outputDimensions: 384
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 200
                maxRetryWaitMs: 10000
                jitter: 0.1
              query:
                credentials:
                  apiToken: hf_query
              collectionScan:
                credentials:
                  apiToken: hf_indexing
              changeStream:
                credentials:
                  apiToken: hf_indexing
          # a workload override without a credentials block keeps the base token
          - modelName: base-token-model-override
            embeddingProvider: HUGGINGFACE_INFERENCE
            config:
              modelConfig:
                outputDimensions: 384
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 200
                maxRetryWaitMs: 10000
                jitter: 0.1
              credentials:
                apiToken: hf_base
              query:
                modelConfig:
                  batchSize: 4
        """;

    Optional<EmbeddingServiceManagerConfig> result = loadCatalog(catalog);

    assertTrue(result.isPresent());
    assertEquals(2, result.get().configs().size());
  }

  @Test
  public void loadEmbeddingServiceConfig_huggingFaceKeylessWithEndpoint_loads() throws Exception {
    String catalog =
        """
        configs:
          - modelName: bge-small-en-v1.5
            embeddingProvider: HUGGINGFACE_INFERENCE
            config:
              providerEndpoint: http://tei:80/embed
              modelConfig:
                outputDimensions: 384
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 200
                maxRetryWaitMs: 10000
                jitter: 0.1
              query:
                modelConfig:
                  batchSize: 4
                credentials:
                  apiToken: hf_query_only
        """;

    Optional<EmbeddingServiceManagerConfig> result = loadCatalog(catalog);

    assertTrue(result.isPresent());
    EmbeddingServiceConfig hf = result.get().configs().get(0);
    assertEquals(Optional.of("http://tei:80/embed"), hf.embeddingConfig.providerEndpoint);
    assertFalse(((HuggingFaceEmbeddingCredentials) hf.embeddingConfig.credentialsBase).hasToken());
    // per-tier overrides get the provider discriminator too
    EmbeddingServiceConfig.WorkloadParams query = hf.embeddingConfig.queryParams.orElseThrow();
    assertEquals(
        Optional.of(4),
        ((HuggingFaceModelConfig) query.modelConfigOverride.orElseThrow()).batchSize);
    assertEquals(
        Optional.of("hf_query_only"),
        ((HuggingFaceEmbeddingCredentials) query.credentialsOverride.orElseThrow()).apiToken);
  }

  @Test
  public void loadEmbeddingServiceConfig_missingOverrideFile_failsClosed() {
    // An explicit embedding.modelConfigFile must not silently fall back to the bundled catalog
    // (which can point at localhost endpoints under the same model names). Fail closed so
    // auto-embedding stays inactive instead of routing to the wrong place.
    Path missingPath = Path.of("/nonexistent/embedding-service-configs.yml");
    ListAppender<ILoggingEvent> listAppender = new ListAppender<>();
    listAppender.start();
    CONFIG_LOGGER.addAppender(listAppender);
    try {
      Optional<EmbeddingServiceManagerConfig> result =
          EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(
              Optional.empty(), Optional.of(missingPath));

      assertTrue(
          "Expected empty result when explicit modelConfigFile is missing", result.isEmpty());

      ILoggingEvent error =
          listAppender.list.stream()
              .filter(event -> event.getLevel() == Level.ERROR)
              .filter(
                  event ->
                      event.getFormattedMessage().contains("Explicit embedding.modelConfigFile"))
              .filter(
                  event ->
                      event
                          .getFormattedMessage()
                          .contains("not falling back to the bundled catalog"))
              .filter(
                  event -> event.getFormattedMessage().contains("auto-embedding will be inactive"))
              .filter(event -> event.getFormattedMessage().contains(missingPath.toString()))
              .findFirst()
              .orElseThrow(
                  () ->
                      new AssertionError(
                          "expected ERROR naming the missing modelConfigFile and fail-closed"
                              + " behavior"));
      assertNotNull(error);
    } finally {
      CONFIG_LOGGER.detachAppender(listAppender);
    }
  }

  @Test
  public void loadEmbeddingServiceConfig_workloadOverrides_getProviderTagged() throws Exception {
    // Operators may override per-tier modelConfig/credentials under query / collectionScan /
    // changeStream without knowing about the internal _provider discriminator. Injection must
    // tag those nested docs the same way as the base fields, or parsing fails.
    String catalog =
        """
        configs:
          - modelName: workload-override-model
            embeddingProvider: OPENAI_COMPATIBLE
            config:
              providerEndpoint: http://localhost:9999/v1/embeddings
              modelConfig:
                batchSize: 8
                batchTokenLimit: 1000
              errorHandlingConfig:
                maxRetries: 3
                initialRetryWaitMs: 100
                maxRetryWaitMs: 1000
                jitter: 0.1
              credentials: {}
              query:
                credentials:
                  apiKey: query-only-key
              collectionScan:
                modelConfig:
                  batchSize: 16
                  batchTokenLimit: 2000
                  outputDimensions: 768
              changeStream:
                credentials:
                  apiKey: change-stream-key
                  authHeaderName: api-key
        """;
    Path catalogFile = Files.createTempFile("embedding-service-configs-workload", ".yml");
    try {
      Files.writeString(catalogFile, catalog, StandardCharsets.UTF_8);

      Optional<EmbeddingServiceManagerConfig> result =
          EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(
              Optional.empty(), Optional.of(catalogFile));

      assertTrue("Expected workload-override catalog to parse", result.isPresent());
      assertEquals(1, result.get().configs().size());

      EmbeddingServiceConfig serviceConfig = result.get().configs().get(0);
      assertEquals("workload-override-model", serviceConfig.modelName);

      assertTrue(serviceConfig.embeddingConfig.queryParams.isPresent());
      assertTrue(serviceConfig.embeddingConfig.queryParams.get().credentialsOverride.isPresent());
      OpenAiEmbeddingCredentials queryCreds =
          (OpenAiEmbeddingCredentials)
              serviceConfig.embeddingConfig.queryParams.get().credentialsOverride.get();
      assertEquals(Optional.of("query-only-key"), queryCreds.apiKey);

      assertTrue(serviceConfig.embeddingConfig.collectionScanParams.isPresent());
      assertTrue(
          serviceConfig.embeddingConfig.collectionScanParams.get().modelConfigOverride.isPresent());
      assertTrue(
          serviceConfig.embeddingConfig.collectionScanParams.get().modelConfigOverride.get()
              instanceof OpenAiModelConfig);

      assertTrue(serviceConfig.embeddingConfig.changeStreamParams.isPresent());
      OpenAiEmbeddingCredentials changeStreamCreds =
          (OpenAiEmbeddingCredentials)
              serviceConfig.embeddingConfig.changeStreamParams.get().credentialsOverride.get();
      assertEquals(Optional.of("change-stream-key"), changeStreamCreds.apiKey);
      assertEquals(Optional.of("api-key"), changeStreamCreds.authHeaderName);
    } finally {
      Files.deleteIfExists(catalogFile);
    }
  }

  @Test
  public void loadEmbeddingServiceConfig_malformedOverrideFile_failsClosed() throws Exception {
    // An explicit embedding.modelConfigFile with bad YAML must not crash startup, but also must
    // not silently fall back to the bundled catalog (wrong endpoints under familiar model names).
    Path catalogFile = Files.createTempFile("embedding-service-configs-malformed", ".yml");
    ListAppender<ILoggingEvent> listAppender = new ListAppender<>();
    listAppender.start();
    CONFIG_LOGGER.addAppender(listAppender);
    try {
      Files.writeString(
          catalogFile, "configs: [unterminated flow sequence\n", StandardCharsets.UTF_8);

      Optional<EmbeddingServiceManagerConfig> result =
          EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(
              Optional.empty(), Optional.of(catalogFile));

      assertTrue(
          "Expected empty result when explicit modelConfigFile is malformed", result.isEmpty());

      ILoggingEvent error =
          listAppender.list.stream()
              .filter(event -> event.getLevel() == Level.ERROR)
              .filter(
                  event ->
                      event
                          .getFormattedMessage()
                          .contains(
                              "Failed to load embedding configuration from explicit"
                                  + " modelConfigFile"))
              .filter(
                  event ->
                      event
                          .getFormattedMessage()
                          .contains("not falling back to the bundled catalog"))
              .filter(
                  event -> event.getFormattedMessage().contains("auto-embedding will be inactive"))
              .filter(event -> event.getFormattedMessage().contains(catalogFile.toString()))
              .findFirst()
              .orElseThrow(
                  () ->
                      new AssertionError(
                          "expected ERROR naming the malformed modelConfigFile and fail-closed"
                              + " behavior"));
      assertNotNull(error);
    } finally {
      CONFIG_LOGGER.detachAppender(listAppender);
      Files.deleteIfExists(catalogFile);
    }
  }

  @Test
  public void loadEmbeddingServiceConfig_missingSystemPropertyFile_fallsBackToBundledCatalog() {
    // The launcher always sets -Dmongot.embeddingModelConfigFile to the shipped file next to the
    // JAR. If that path is missing (unusual packaging), soft-fallback to the bundled resource is
    // fine — unlike an operator-chosen embedding.modelConfigFile.
    String previous = System.getProperty(EmbeddingServiceManagerConfig.MODEL_CONFIG_FILE_PROPERTY);
    try {
      System.setProperty(
          EmbeddingServiceManagerConfig.MODEL_CONFIG_FILE_PROPERTY,
          "/nonexistent/embedding-service-configs.yml");

      Optional<EmbeddingServiceManagerConfig> result =
          EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(Optional.empty());

      assertTrue("Expected fallback to the bundled catalog", result.isPresent());
      assertFalse("Expected bundled models to load", result.get().configs().isEmpty());
    } finally {
      if (previous == null) {
        System.clearProperty(EmbeddingServiceManagerConfig.MODEL_CONFIG_FILE_PROPERTY);
      } else {
        System.setProperty(EmbeddingServiceManagerConfig.MODEL_CONFIG_FILE_PROPERTY, previous);
      }
    }
  }

  @Test
  public void loadEmbeddingServiceConfig_malformedSystemPropertyFile_fallsBackToBundledCatalog()
      throws Exception {
    String previous = System.getProperty(EmbeddingServiceManagerConfig.MODEL_CONFIG_FILE_PROPERTY);
    Path catalogFile = Files.createTempFile("embedding-service-configs-sysprop-malformed", ".yml");
    try {
      Files.writeString(
          catalogFile, "configs: [unterminated flow sequence\n", StandardCharsets.UTF_8);
      System.setProperty(
          EmbeddingServiceManagerConfig.MODEL_CONFIG_FILE_PROPERTY, catalogFile.toString());

      Optional<EmbeddingServiceManagerConfig> result =
          EmbeddingServiceManagerConfig.loadEmbeddingServiceConfig(Optional.empty());

      assertTrue("Expected fallback to the bundled catalog on malformed YAML", result.isPresent());
      assertTrue(
          "Expected bundled OPENAI_COMPATIBLE model after fallback",
          result.get().configs().stream().anyMatch(c -> c.modelName.equals("bge-m3")));
    } finally {
      Files.deleteIfExists(catalogFile);
      if (previous == null) {
        System.clearProperty(EmbeddingServiceManagerConfig.MODEL_CONFIG_FILE_PROPERTY);
      } else {
        System.setProperty(EmbeddingServiceManagerConfig.MODEL_CONFIG_FILE_PROPERTY, previous);
      }
    }
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockShippedExample_parsesEndToEnd() throws Exception {
    String catalog =
        shippedExample("titan-embed-text-v2")
            .replace("\"<your-aws-access-key-id>\"", "\"AKIDEXAMPLE\"")
            .replace("\"<your-aws-secret-access-key>\"", "\"test-secret\"");

    Optional<EmbeddingServiceManagerConfig> result = loadCatalog(catalog);

    assertTrue("Expected the Bedrock catalog example to load", result.isPresent());
    assertEquals(1, result.get().configs().size());
    EmbeddingServiceConfig bedrock = result.get().configs().get(0);
    assertEquals(EmbeddingProvider.AWS_BEDROCK, bedrock.embeddingProvider);
    assertEquals("titan-embed-text-v2", bedrock.modelName);

    BedrockModelConfig modelConfig = (BedrockModelConfig) bedrock.embeddingConfig.modelConfigBase;
    assertEquals(Optional.of("amazon.titan-embed-text-v2:0"), modelConfig.modelId);
    assertEquals(Optional.of("us-east-1"), modelConfig.configuredRegion());
    assertEquals(Optional.of(1024), modelConfig.outputDimensions);
    assertEquals(8, modelConfig.getBatchSize());
    assertEquals(65_536, modelConfig.getBatchTokenLimit());
    assertEquals(Optional.empty(), bedrock.embeddingConfig.providerEndpoint);

    BedrockEmbeddingCredentials creds =
        (BedrockEmbeddingCredentials) bedrock.embeddingConfig.credentialsBase;
    assertEquals(Optional.of("AKIDEXAMPLE"), creds.accessKeyId);
    assertEquals(Optional.of("test-secret"), creds.secretAccessKey);
    assertTrue(creds.hasStaticKeys());
    assertFalse(creds.hasApiKey());

  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockWithoutCredentials_usesDefaultChain()
      throws Exception {
    // no Voyage keys and no credentials block: the entry still loads, the AWS default credential
    // chain is consulted at request time
    String catalog =
        """
        configs:
          - modelName: titan-embed-text-v2
            embeddingProvider: AWS_BEDROCK
            config:
              modelConfig:
                modelId: amazon.titan-embed-text-v2:0
                outputDimensions: 512
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 500
                maxRetryWaitMs: 30000
                jitter: 0.1
        """;

    Optional<EmbeddingServiceManagerConfig> result = loadCatalog(catalog);

    assertTrue(result.isPresent());
    EmbeddingServiceConfig bedrock = result.get().configs().get(0);
    assertEquals(EmbeddingProvider.AWS_BEDROCK, bedrock.embeddingProvider);
    assertEquals(
        BedrockEmbeddingCredentials.defaultChain(), bedrock.embeddingConfig.credentialsBase);
    BedrockModelConfig modelConfig = (BedrockModelConfig) bedrock.embeddingConfig.modelConfigBase;
    assertEquals(Optional.empty(), modelConfig.configuredRegion());
    assertEquals(512, modelConfig.getOutputDimensions());
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockApiKeyAndWorkloadOverride_parses()
      throws Exception {
    String catalog =
        """
        configs:
          - modelName: titan-embed-text-v2
            embeddingProvider: AWS_BEDROCK
            config:
              modelConfig:
                modelId: amazon.titan-embed-text-v2:0
                region: eu-central-1
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 500
                maxRetryWaitMs: 30000
                jitter: 0.1
              credentials:
                apiKey: "bedrock-api-key-index"
              query:
                modelConfig:
                  batchSize: 1
                credentials:
                  apiKey: "bedrock-api-key-query"
        """;

    Optional<EmbeddingServiceManagerConfig> result = loadCatalog(catalog);

    assertTrue(result.isPresent());
    EmbeddingServiceConfig.EmbeddingConfig config = result.get().configs().get(0).embeddingConfig;
    BedrockEmbeddingCredentials base = (BedrockEmbeddingCredentials) config.credentialsBase;
    assertEquals(Optional.of("bedrock-api-key-index"), base.apiKey);
    assertTrue(base.hasApiKey());
    EmbeddingServiceConfig.WorkloadParams query = config.queryParams.orElseThrow();
    assertEquals(
        Optional.of("bedrock-api-key-query"),
        ((BedrockEmbeddingCredentials) query.credentialsOverride.orElseThrow()).apiKey);
    assertEquals(
        Optional.of(1), ((BedrockModelConfig) query.modelConfigOverride.orElseThrow()).batchSize);
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockHalfKeyPair_failsClosed() throws Exception {
    // a lone accessKeyId must not quietly fall back to the default chain
    String catalog =
        shippedExample("titan-embed-text-v2")
            .replace("\"<your-aws-access-key-id>\"", "\"AKIDEXAMPLE\"")
            .replace("\"<your-aws-secret-access-key>\"", "\"\"");

    assertTrue(loadCatalog(catalog).isEmpty());
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockUnsupportedDimensions_failsClosed()
      throws Exception {
    // Titan would answer every text with a 400
    String catalog =
        shippedExample("titan-embed-text-v2")
            .replace("\"<your-aws-access-key-id>\"", "\"AKIDEXAMPLE\"")
            .replace("\"<your-aws-secret-access-key>\"", "\"test-secret\"");
    assertTrue(loadCatalog(catalog).isPresent());

    assertTrue(
        loadCatalog(catalog.replace("outputDimensions: 1024", "outputDimensions: 768")).isEmpty());
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockNonPositiveBatchSize_failsClosed()
      throws Exception {
    String catalog =
        shippedExample("titan-embed-text-v2")
            .replace("\"<your-aws-access-key-id>\"", "\"AKIDEXAMPLE\"")
            .replace("\"<your-aws-secret-access-key>\"", "\"test-secret\"");

    assertTrue(loadCatalog(catalog.replace("batchSize: 8", "batchSize: 0")).isEmpty());
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockOtherModelId_failsClosed() throws Exception {
    // G1 takes a different request body, so Bedrock would reject every text
    String catalog =
        shippedExample("titan-embed-text-v2")
            .replace("\"<your-aws-access-key-id>\"", "\"AKIDEXAMPLE\"")
            .replace("\"<your-aws-secret-access-key>\"", "\"test-secret\"");
    assertTrue(catalog, catalog.contains("modelId: amazon.titan-embed-text-v2:0"));

    assertTrue(
        loadCatalog(
                catalog.replace(
                    "modelId: amazon.titan-embed-text-v2:0", "modelId: amazon.titan-embed-text-v1"))
            .isEmpty());
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockOtherModelNameWithoutModelId_failsClosed()
      throws Exception {
    // modelId defaults to modelName, so this would invoke Titan G1 on every text
    String catalog =
        """
        configs:
          - modelName: amazon.titan-embed-text-v1
            embeddingProvider: AWS_BEDROCK
            config:
              modelConfig:
                region: us-east-1
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 500
                maxRetryWaitMs: 30000
                jitter: 0.1
        """;

    assertTrue(loadCatalog(catalog).isEmpty());
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockOtherModelNameWithoutTierModelId_failsClosed()
      throws Exception {
    // only the query tier sets modelId, so changeStream and collectionScan would send the name
    String catalog =
        """
        configs:
          - modelName: cohere.embed-english-v3
            embeddingProvider: AWS_BEDROCK
            config:
              modelConfig:
                region: us-east-1
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 500
                maxRetryWaitMs: 30000
                jitter: 0.1
              query:
                modelConfig:
                  modelId: amazon.titan-embed-text-v2:0
        """;

    assertTrue(loadCatalog(catalog).isEmpty());
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockOtherModelNameWithModelId_parses()
      throws Exception {
    // with modelId set, modelName is only the label indexes reference
    String catalog =
        """
        configs:
          - modelName: amazon.titan-embed-text-v1
            embeddingProvider: AWS_BEDROCK
            config:
              modelConfig:
                modelId: amazon.titan-embed-text-v2:0
                region: us-east-1
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 500
                maxRetryWaitMs: 30000
                jitter: 0.1
        """;

    assertTrue(loadCatalog(catalog).isPresent());
  }

  @Test
  public void loadEmbeddingServiceConfig_bedrockTitanV2ModelNameWithoutModelId_parses()
      throws Exception {
    // the model's own id works as the catalog name
    String catalog =
        """
        configs:
          - modelName: amazon.titan-embed-text-v2:0
            embeddingProvider: AWS_BEDROCK
            config:
              modelConfig:
                region: us-east-1
              errorHandlingConfig:
                maxRetries: 10
                initialRetryWaitMs: 500
                maxRetryWaitMs: 30000
                jitter: 0.1
        """;

    assertTrue(loadCatalog(catalog).isPresent());
  }
}
