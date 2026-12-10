package com.xgen.mongot.embedding.providers.configs;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.hash.Hashing;
import com.xgen.mongot.index.definition.quantization.VectorAutoEmbedQuantization;
import com.xgen.mongot.util.Check;
import com.xgen.mongot.util.bson.parser.BsonDocumentBuilder;
import com.xgen.mongot.util.bson.parser.BsonParseException;
import com.xgen.mongot.util.bson.parser.DocumentEncodable;
import com.xgen.mongot.util.bson.parser.DocumentParser;
import com.xgen.mongot.util.bson.parser.Field;
import com.xgen.mongot.util.bson.parser.Value;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.bson.BsonDocument;

public class EmbeddingServiceConfig implements DocumentEncodable {
  public static final int MAX_RPS_PER_PROVIDER = 100;
  public static final ErrorHandlingConfig DEFAULT_ERROR_HANDLING_CONFIG =
      new ErrorHandlingConfig(50, 200L, 10000L, 0.1 /* 10% jitter */);

  public static class Fields {
    static final Field.Required<EmbeddingProvider> EMBEDDING_PROVIDER =
        Field.builder("embeddingProvider")
            .enumField(EmbeddingProvider.class)
            .asUpperUnderscore()
            .required();
    static final Field.Required<String> MODEL_NAME =
        Field.builder("modelName").stringField().required();

    static final Field.Required<EmbeddingConfig> EMBEDDING_CONFIG =
        Field.builder("config")
            .classField(EmbeddingConfig::fromBson)
            .allowUnknownFields()
            .required();

    static final Field.WithDefault<List<String>> COMPATIBLE_MODELS =
        Field.builder("compatibleModels").stringField().asList().optional().withDefault(List.of());

    static final Field.Optional<Integer> RPS_PER_PROVIDER =
        Field.builder("rpsPerProvider").intField().mustBePositive().optional().noDefault();
  }

  public static EmbeddingServiceConfig fromBson(DocumentParser parser) throws BsonParseException {
    EmbeddingServiceConfig config =
        new EmbeddingServiceConfig(
            parser.getField(Fields.EMBEDDING_PROVIDER).unwrap(),
            parser.getField(Fields.MODEL_NAME).unwrap(),
            parser.getField(Fields.RPS_PER_PROVIDER).unwrap(),
            parser.getField(Fields.EMBEDDING_CONFIG).unwrap(),
            Set.copyOf(parser.getField(Fields.COMPATIBLE_MODELS).unwrap()));
    // Bedrock's modelId defaults to modelName, so a name that is another model's id would be
    // invoked on every tier that leaves modelId out
    if (config.embeddingProvider == EmbeddingProvider.AWS_BEDROCK
        && BedrockApiSchema.namesOtherModel(config.modelName.trim())
        && BedrockModelConfig.someTierDefaultsModelId(config.embeddingConfig)) {
      return parser
          .getContext()
          .handleSemanticError(
              "modelName "
                  + config.modelName
                  + " is used as the Bedrock model id because modelId is not set, and only"
                  + " Amazon Titan Text Embeddings V2 (amazon.titan-embed-text-v2:0) is"
                  + " supported: set modelId");
    }
    return config;
  }

  public final EmbeddingProvider embeddingProvider;
  public final String modelName;
  public final EmbeddingConfig embeddingConfig;

  /**
   * Set of model names that are compatible with this model for query-time model override. When a
   * user specifies a model in the query, it must be in this set if the index was created with this
   * model.
   */
  public final Set<String> compatibleModels;

  public final Optional<Integer> rpsPerProvider;

  @Override
  public BsonDocument toBson() {
    // Only include compatibleModels if non-empty
    BsonDocumentBuilder builder =
        BsonDocumentBuilder.builder()
            .field(Fields.EMBEDDING_PROVIDER, this.embeddingProvider)
            .field(Fields.MODEL_NAME, this.modelName)
            .field(Fields.RPS_PER_PROVIDER, this.rpsPerProvider)
            .field(Fields.EMBEDDING_CONFIG, this.embeddingConfig);
    return this.compatibleModels.isEmpty()
        ? builder.build()
        : builder.field(Fields.COMPATIBLE_MODELS, List.copyOf(this.compatibleModels)).build();
  }

  public EmbeddingServiceConfig(
      EmbeddingProvider embeddingProvider,
      String modelName,
      Optional<Integer> rpsPerProvider,
      EmbeddingConfig embeddingConfig) {
    this(embeddingProvider, modelName, rpsPerProvider, embeddingConfig, Set.of());
  }

  public EmbeddingServiceConfig(
      EmbeddingProvider embeddingProvider,
      String modelName,
      Optional<Integer> rpsPerProvider,
      EmbeddingConfig embeddingConfig,
      Set<String> compatibleModels) {
    rpsPerProvider.ifPresent(
        rps ->
            Check.checkArg(
                rps <= MAX_RPS_PER_PROVIDER,
                "rpsPerProvider must be at most %s, got %s",
                MAX_RPS_PER_PROVIDER,
                rps));
    this.embeddingProvider = embeddingProvider;
    this.modelName = modelName;
    this.embeddingConfig = embeddingConfig;
    this.rpsPerProvider = rpsPerProvider;
    this.compatibleModels = compatibleModels;
  }

  public enum EmbeddingProvider {
    // Amazon Bedrock InvokeModel (Titan Text Embeddings V2); SigV4 or a Bedrock API key
    AWS_BEDROCK,
    COHERE,
    VOYAGE,
    // any server speaking the OpenAI /v1/embeddings protocol (OpenAI, Ollama, vLLM, HF TEI, ...);
    // endpoint via providerEndpoint, API key optional
    OPENAI_COMPATIBLE,
    // Hugging Face Inference Providers, hf-inference feature-extraction pipeline (also self-hosted
    // TEI /embed via providerEndpoint); HF access token as Bearer
    HUGGINGFACE_INFERENCE
  }

  public enum ServiceTier {
    COLLECTION_SCAN,
    CHANGE_STREAM,
    QUERY;

    /** Coarse index/query phase for AutoEmbedding metrics: QUERY -&gt; "query", else "index". */
    public String phase() {
      return this == QUERY ? "query" : "index";
    }
  }

  public static class TenantWorkloadCredentials implements DocumentEncodable {
    public final Optional<EmbeddingCredentials> queryCredentials;
    public final Optional<EmbeddingCredentials> changeStreamCredentials;
    public final Optional<EmbeddingCredentials> collectionScanCredentials;

    public TenantWorkloadCredentials(
        Optional<EmbeddingCredentials> queryCredentials,
        Optional<EmbeddingCredentials> changeStreamCredentials,
        Optional<EmbeddingCredentials> collectionScanCredentials) {
      this.queryCredentials = queryCredentials;
      this.changeStreamCredentials = changeStreamCredentials;
      this.collectionScanCredentials = collectionScanCredentials;
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.QUERY_CREDENTIALS, this.queryCredentials)
          .field(Fields.CHANGE_STREAM_CREDENTIALS, this.changeStreamCredentials)
          .field(Fields.COLLECTION_SCAN_CREDENTIALS, this.collectionScanCredentials)
          .build();
    }

    public static TenantWorkloadCredentials fromBson(DocumentParser parser)
        throws BsonParseException {
      return new TenantWorkloadCredentials(
          parser.getField(Fields.QUERY_CREDENTIALS).unwrap(),
          parser.getField(Fields.CHANGE_STREAM_CREDENTIALS).unwrap(),
          parser.getField(Fields.COLLECTION_SCAN_CREDENTIALS).unwrap());
    }

    public TenantWorkloadCredentials copySanitized(String placeholder) {
      return new TenantWorkloadCredentials(
          this.queryCredentials.map(creds -> creds.copySanitized(placeholder)),
          this.changeStreamCredentials.map(creds -> creds.copySanitized(placeholder)),
          this.collectionScanCredentials.map(creds -> creds.copySanitized(placeholder)));
    }

    static class Fields {
      static final Field.Optional<EmbeddingCredentials> QUERY_CREDENTIALS =
          Field.builder("query")
              .classField(EmbeddingConfigFactory::getCredentials)
              .allowUnknownFields()
              .optional()
              .noDefault();
      static final Field.Optional<EmbeddingCredentials> CHANGE_STREAM_CREDENTIALS =
          Field.builder("changeStream")
              .classField(EmbeddingConfigFactory::getCredentials)
              .allowUnknownFields()
              .optional()
              .noDefault();
      static final Field.Optional<EmbeddingCredentials> COLLECTION_SCAN_CREDENTIALS =
          Field.builder("collectionScan")
              .classField(EmbeddingConfigFactory::getCredentials)
              .allowUnknownFields()
              .optional()
              .noDefault();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      TenantWorkloadCredentials that = (TenantWorkloadCredentials) o;
      return Objects.equals(this.queryCredentials.orElse(null), that.queryCredentials.orElse(null))
          && Objects.equals(
              this.changeStreamCredentials.orElse(null), that.changeStreamCredentials.orElse(null))
          && Objects.equals(
              this.collectionScanCredentials.orElse(null),
              that.collectionScanCredentials.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.queryCredentials.orElse(null),
          this.changeStreamCredentials.orElse(null),
          this.collectionScanCredentials.orElse(null));
    }
  }

  /**
   * Cloud and geography of the provider endpoint, as reported by conf-call. Values are kept as
   * strings so new clouds or geographies parse without a mongot change; a missing field is {@link
   * #UNKNOWN}.
   */
  public record InferenceScope(String cloud, String geography) implements DocumentEncodable {
    private static final String UNKNOWN_VALUE = "UNKNOWN";
    public static final InferenceScope UNKNOWN = new InferenceScope(UNKNOWN_VALUE, UNKNOWN_VALUE);

    public InferenceScope {
      Check.argNotNull(cloud, "cloud");
      Check.argNotNull(geography, "geography");
    }

    static class Fields {
      static final Field.WithDefault<String> CLOUD =
          Field.builder("cloud").stringField().optional().withDefault(UNKNOWN_VALUE);
      static final Field.WithDefault<String> GEOGRAPHY =
          Field.builder("geography").stringField().optional().withDefault(UNKNOWN_VALUE);
    }

    public static InferenceScope fromBson(DocumentParser parser) throws BsonParseException {
      return new InferenceScope(
          parser.getField(Fields.CLOUD).unwrap(), parser.getField(Fields.GEOGRAPHY).unwrap());
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.CLOUD, this.cloud)
          .field(Fields.GEOGRAPHY, this.geography)
          .build();
    }
  }

  // TODO(CLOUDP-370950): Update TruncationOption to match Voyage API
  public enum TruncationOption {
    NONE,
    START,
    END
  }

  public EmbeddingServiceConfig copySanitized(String sanitizedPlaceholder) {
    return new EmbeddingServiceConfig(
        this.embeddingProvider,
        this.modelName,
        this.rpsPerProvider,
        this.embeddingConfig.copySanitized(sanitizedPlaceholder),
        this.compatibleModels);
  }

  public static class EmbeddingConfig implements DocumentEncodable {
    /**
     * Default for {@link #useFlexTier} when absent from BSON or when using the constructor without
     * an explicit {@code useFlexTier} argument.
     */
    public static final boolean DEFAULT_USE_FLEX_TIER = true;

    public static class Fields {
      static final Field.Optional<String> REGION =
          Field.builder("region").stringField().optional().noDefault();
      static final Field.Required<ModelConfig> MODEL_CONFIG =
          Field.builder("modelConfig")
              .classField(EmbeddingConfigFactory::getModelConfig)
              .allowUnknownFields()
              .required();
      static final Field.Required<ErrorHandlingConfig> ERROR_HANDLING_CONFIG =
          Field.builder("errorHandlingConfig")
              .classField(ErrorHandlingConfig::fromBson)
              .allowUnknownFields()
              .required();
      static final Field.Required<EmbeddingCredentials> CREDENTIALS =
          Field.builder("credentials")
              .classField(EmbeddingConfigFactory::getCredentials)
              .allowUnknownFields()
              .required();
      static final Field.Optional<WorkloadParams> QUERY_PARAMS =
          Field.builder("query")
              .classField(WorkloadParams::fromBson)
              .allowUnknownFields()
              .optional()
              .noDefault();
      static final Field.Optional<WorkloadParams> CHANGE_STREAM_PARAMS =
          Field.builder("changeStream")
              .classField(WorkloadParams::fromBson)
              .allowUnknownFields()
              .optional()
              .noDefault();
      static final Field.Optional<WorkloadParams> COLLECTION_SCAN_PARAMS =
          Field.builder("collectionScan")
              .classField(WorkloadParams::fromBson)
              .allowUnknownFields()
              .optional()
              .noDefault();
      static final Field.Optional<Map<String, TenantWorkloadCredentials>> TENANT_CREDENTIALS =
          Field.builder("tenantCredentials")
              .mapOf(
                  Value.builder()
                      .classValue(TenantWorkloadCredentials::fromBson)
                      .allowUnknownFields()
                      .required())
              .optional()
              .noDefault();
      // TODO(CLOUDP-410946): Deprecate this per-service field in favor of the
      // cluster-topology value at autoEmbedding.isDedicatedCluster in the mongot
      // startup YAML (read in MmsMongotBootstrapper). This field still drives
      // VoyageClient credential-routing, so removal requires either inferring
      // cluster mode from credential shape or threading the YAML value through here.
      static final Field.WithDefault<Boolean> IS_DEDICATED_CLUSTER =
          Field.builder("isDedicatedCluster").booleanField().optional().withDefault(true);
      static final Field.Optional<String> PROVIDER_ENDPOINT =
          Field.builder("providerEndpoint").stringField().optional().noDefault();
      static final Field.WithDefault<Boolean> USE_FLEX_TIER =
          Field.builder("useFlexTier").booleanField().optional().withDefault(DEFAULT_USE_FLEX_TIER);
      static final Field.Optional<Integer> RPS_PER_PROVIDER =
          Field.builder("rpsPerProvider").intField().mustBePositive().optional().noDefault();
      static final Field.WithDefault<InferenceScope> INFERENCE_SCOPE =
          Field.builder("inferenceScope")
              .classField(InferenceScope::fromBson)
              .allowUnknownFields()
              .optional()
              .withDefault(InferenceScope.UNKNOWN);
    }

    public static EmbeddingConfig fromBson(DocumentParser parser) throws BsonParseException {
      return new EmbeddingConfig(
          parser.getField(Fields.REGION).unwrap(),
          parser.getField(Fields.MODEL_CONFIG).unwrap(),
          parser.getField(Fields.ERROR_HANDLING_CONFIG).unwrap(),
          parser.getField(Fields.CREDENTIALS).unwrap(),
          parser.getField(Fields.QUERY_PARAMS).unwrap(),
          parser.getField(Fields.COLLECTION_SCAN_PARAMS).unwrap(),
          parser.getField(Fields.CHANGE_STREAM_PARAMS).unwrap(),
          parser.getField(Fields.TENANT_CREDENTIALS).unwrap(),
          parser.getField(Fields.IS_DEDICATED_CLUSTER).unwrap(),
          parser.getField(Fields.PROVIDER_ENDPOINT).unwrap(),
          parser.getField(Fields.USE_FLEX_TIER).unwrap(),
          parser.getField(Fields.RPS_PER_PROVIDER).unwrap(),
          parser.getField(Fields.INFERENCE_SCOPE).unwrap());
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.REGION, this.region)
          .field(Fields.MODEL_CONFIG, this.modelConfigBase)
          .field(Fields.ERROR_HANDLING_CONFIG, this.errorHandlingConfigBase)
          .field(Fields.CREDENTIALS, this.credentialsBase)
          .field(Fields.QUERY_PARAMS, this.queryParams)
          .field(Fields.COLLECTION_SCAN_PARAMS, this.collectionScanParams)
          .field(Fields.CHANGE_STREAM_PARAMS, this.changeStreamParams)
          .field(Fields.TENANT_CREDENTIALS, this.tenantCredentials)
          .field(Fields.IS_DEDICATED_CLUSTER, this.isDedicatedCluster)
          .field(Fields.PROVIDER_ENDPOINT, this.providerEndpoint)
          .fieldOmitDefaultValue(Fields.USE_FLEX_TIER, this.useFlexTier)
          .field(Fields.RPS_PER_PROVIDER, this.rpsPerProvider)
          .fieldOmitDefaultValue(Fields.INFERENCE_SCOPE, this.inferenceScope)
          .build();
    }

    public final Optional<String> region;
    public final ModelConfig modelConfigBase;
    public final ErrorHandlingConfig errorHandlingConfigBase;
    public final EmbeddingCredentials credentialsBase;
    public final Optional<WorkloadParams> queryParams;
    public final Optional<WorkloadParams> collectionScanParams;
    public final Optional<WorkloadParams> changeStreamParams;
    public final Optional<Map<String, TenantWorkloadCredentials>> tenantCredentials;
    public final Boolean isDedicatedCluster;
    public final Optional<String> providerEndpoint;

    /**
     * When true ({@link #DEFAULT_USE_FLEX_TIER}), Voyage flex tier may be used on Atlas for
     * workloads in the deployment flex-tier set. When false, flex tier is never used for this
     * model.
     */
    public final boolean useFlexTier;

    public final Optional<Integer> rpsPerProvider;
    public final InferenceScope inferenceScope;

    public EmbeddingConfig(
        Optional<String> region,
        ModelConfig modelConfig,
        ErrorHandlingConfig errorHandlingConfig,
        EmbeddingCredentials credentials,
        Optional<WorkloadParams> queryParams,
        Optional<WorkloadParams> collectionScanParams,
        Optional<WorkloadParams> changeStreamParams,
        Optional<Map<String, TenantWorkloadCredentials>> tenantCredentials,
        Boolean isDedicatedCluster,
        Optional<String> providerEndpoint) {
      this(
          region,
          modelConfig,
          errorHandlingConfig,
          credentials,
          queryParams,
          collectionScanParams,
          changeStreamParams,
          tenantCredentials,
          isDedicatedCluster,
          providerEndpoint,
          DEFAULT_USE_FLEX_TIER,
          Optional.empty());
    }

    public EmbeddingConfig(
        Optional<String> region,
        ModelConfig modelConfig,
        ErrorHandlingConfig errorHandlingConfig,
        EmbeddingCredentials credentials,
        Optional<WorkloadParams> queryParams,
        Optional<WorkloadParams> collectionScanParams,
        Optional<WorkloadParams> changeStreamParams,
        Optional<Map<String, TenantWorkloadCredentials>> tenantCredentials,
        Boolean isDedicatedCluster,
        Optional<String> providerEndpoint,
        boolean useFlexTier,
        Optional<Integer> rpsPerProvider) {
      this(
          region,
          modelConfig,
          errorHandlingConfig,
          credentials,
          queryParams,
          collectionScanParams,
          changeStreamParams,
          tenantCredentials,
          isDedicatedCluster,
          providerEndpoint,
          useFlexTier,
          rpsPerProvider,
          InferenceScope.UNKNOWN);
    }

    public EmbeddingConfig(
        Optional<String> region,
        ModelConfig modelConfig,
        ErrorHandlingConfig errorHandlingConfig,
        EmbeddingCredentials credentials,
        Optional<WorkloadParams> queryParams,
        Optional<WorkloadParams> collectionScanParams,
        Optional<WorkloadParams> changeStreamParams,
        Optional<Map<String, TenantWorkloadCredentials>> tenantCredentials,
        Boolean isDedicatedCluster,
        Optional<String> providerEndpoint,
        boolean useFlexTier,
        Optional<Integer> rpsPerProvider,
        InferenceScope inferenceScope) {
      this.region = region;
      this.modelConfigBase = modelConfig;
      this.errorHandlingConfigBase = errorHandlingConfig;
      this.credentialsBase = credentials;
      this.queryParams = queryParams;
      this.collectionScanParams = collectionScanParams;
      this.changeStreamParams = changeStreamParams;
      this.tenantCredentials = tenantCredentials;
      this.isDedicatedCluster = isDedicatedCluster;
      this.providerEndpoint = providerEndpoint;
      this.useFlexTier = useFlexTier;
      this.rpsPerProvider = rpsPerProvider;
      this.inferenceScope = Check.argNotNull(inferenceScope, "inferenceScope");
    }

    public ModelConfig getModelConfigBase() {
      return this.modelConfigBase;
    }

    public ErrorHandlingConfig getErrorHandlingConfigBase() {
      return this.errorHandlingConfigBase;
    }

    public EmbeddingCredentials getCredentialsBase() {
      return this.credentialsBase;
    }

    public Optional<WorkloadParams> getQueryParams() {
      return this.queryParams;
    }

    public Optional<WorkloadParams> getCollectionScanParams() {
      return this.collectionScanParams;
    }

    public Optional<WorkloadParams> getChangeStreamParams() {
      return this.changeStreamParams;
    }

    public Optional<Map<String, TenantWorkloadCredentials>> getTenantCredentials() {
      return this.tenantCredentials;
    }

    public Optional<String> getProviderEndpoint() {
      return this.providerEndpoint;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      EmbeddingConfig that = (EmbeddingConfig) o;
      return Objects.equals(this.region.orElse(null), that.region.orElse(null))
          && Objects.equals(this.modelConfigBase, that.modelConfigBase)
          && Objects.equals(this.errorHandlingConfigBase, that.errorHandlingConfigBase)
          && Objects.equals(this.credentialsBase, that.credentialsBase)
          && Objects.equals(this.queryParams.orElse(null), that.queryParams.orElse(null))
          && Objects.equals(
              this.collectionScanParams.orElse(null), that.collectionScanParams.orElse(null))
          && Objects.equals(
              this.changeStreamParams.orElse(null), that.changeStreamParams.orElse(null))
          && Objects.equals(
              this.tenantCredentials.orElse(null), that.tenantCredentials.orElse(null))
          && Objects.equals(this.isDedicatedCluster, that.isDedicatedCluster)
          && Objects.equals(this.providerEndpoint.orElse(null), that.providerEndpoint.orElse(null))
          && this.useFlexTier == that.useFlexTier
          && Objects.equals(this.inferenceScope, that.inferenceScope);
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.region.orElse(null),
          this.modelConfigBase,
          this.errorHandlingConfigBase,
          this.credentialsBase,
          this.queryParams.orElse(null),
          this.collectionScanParams.orElse(null),
          this.changeStreamParams.orElse(null),
          this.tenantCredentials.orElse(null),
          this.isDedicatedCluster,
          this.providerEndpoint.orElse(null),
          this.useFlexTier,
          this.inferenceScope);
    }

    /**
     * Get the sanitized version of the embedding config with scrubbed credentials
     *
     * @param placeholder placeholder string for the credentials
     */
    public EmbeddingConfig copySanitized(String placeholder) {
      return new EmbeddingConfig(
          this.region,
          this.modelConfigBase,
          this.errorHandlingConfigBase,
          this.credentialsBase.copySanitized(placeholder),
          this.queryParams.isPresent()
              ? this.queryParams.get().copySanitized(placeholder)
              : Optional.empty(),
          this.collectionScanParams.isPresent()
              ? this.collectionScanParams.get().copySanitized(placeholder)
              : Optional.empty(),
          this.changeStreamParams.isPresent()
              ? this.changeStreamParams.get().copySanitized(placeholder)
              : Optional.empty(),
          this.tenantCredentials.map(
              map -> {
                Map<String, TenantWorkloadCredentials> sanitizedMap = new HashMap<>();
                map.forEach(
                    (key, value) -> sanitizedMap.put(key, value.copySanitized(placeholder)));
                return sanitizedMap;
              }),
          this.isDedicatedCluster,
          this.providerEndpoint,
          this.useFlexTier,
          this.rpsPerProvider,
          this.inferenceScope);
    }
  }

  public interface ModelConfig extends DocumentEncodable {
    EmbeddingProvider getModelProvider();

    int getBatchSize();

    int getBatchTokenLimit();

    int getOutputDimensions();

    /**
     * Output dimension an index on this model gets when it sets no {@code numDimensions}, if the
     * model has one: the configured value, or a default the provider itself fixes (Bedrock's Titan
     * default). Unlike {@link #getOutputDimensions()} it never falls back to a generic size, so
     * callers can tell when there is none and fail instead of guessing.
     */
    Optional<Integer> getConfiguredOutputDimensions();

    /**
     * Provider-side quantization an index on this model gets by default, if any: the configured
     * one, or the only one the provider supports (Bedrock: float).
     */
    Optional<VectorAutoEmbedQuantization> getConfiguredQuantization();

    /**
     * Per-quantization default similarity from the model config, if any. An MMS conf-call concept
     * (Voyage); providers without it (e.g. OPENAI_COMPATIBLE) return empty and fall back to the
     * static quantization-based default.
     */
    Optional<Map<String, String>> getConfiguredSimilarityByQuantization();
  }

  public static class VoyageModelConfig implements ModelConfig {
    public final Optional<Integer> batchSize;
    public final Optional<Integer> batchTokenLimit;
    public final Optional<Integer> outputDimensions;
    public final Optional<TruncationOption> truncation;
    public final Optional<String> modality;
    public final Optional<VectorAutoEmbedQuantization> quantization;

    /**
     * Per-quantization default similarity sent by MMS in the conf call, keyed by quantization name
     * with the similarity name as the value.
     *
     * <p>Stored as raw strings so this config layer stays free of the index-definition enums.
     * Conversion to a VectorSimilarity happens in VectorAutoEmbedFieldSpecification when resolving
     * an auto-embed field with no similarity set.
     */
    public final Optional<Map<String, String>> similarityByQuantization;

    /**
     * Output dimensions the model accepts. When absent, index validation accepts any {@code
     * numDimensions} for the model.
     */
    public final Optional<List<Integer>> supportedDimensions;

    public VoyageModelConfig(
        Optional<Integer> outputDimensions,
        Optional<TruncationOption> truncation,
        Optional<Integer> batchSize,
        Optional<Integer> batchTokenLimit) {
      this(
          outputDimensions,
          truncation,
          batchSize,
          batchTokenLimit,
          Optional.empty(),
          Optional.empty(),
          Optional.empty());
    }

    public VoyageModelConfig(
        Optional<Integer> outputDimensions,
        Optional<TruncationOption> truncation,
        Optional<Integer> batchSize,
        Optional<Integer> batchTokenLimit,
        Optional<String> modality,
        Optional<VectorAutoEmbedQuantization> quantization,
        Optional<Map<String, String>> similarityByQuantization) {
      this(
          outputDimensions,
          truncation,
          batchSize,
          batchTokenLimit,
          modality,
          quantization,
          similarityByQuantization,
          Optional.empty());
    }

    public VoyageModelConfig(
        Optional<Integer> outputDimensions,
        Optional<TruncationOption> truncation,
        Optional<Integer> batchSize,
        Optional<Integer> batchTokenLimit,
        Optional<String> modality,
        Optional<VectorAutoEmbedQuantization> quantization,
        Optional<Map<String, String>> similarityByQuantization,
        Optional<List<Integer>> supportedDimensions) {
      this.outputDimensions = outputDimensions;
      this.truncation = truncation;
      this.batchSize = batchSize;
      this.batchTokenLimit = batchTokenLimit;
      this.modality = modality;
      this.quantization = quantization;
      this.similarityByQuantization = similarityByQuantization;
      this.supportedDimensions = supportedDimensions;
    }

    @Override
    public EmbeddingProvider getModelProvider() {
      return EmbeddingProvider.VOYAGE;
    }

    @Override
    public int getBatchSize() {
      return this.batchSize.orElse(1000); // Default batch size
    }

    @Override
    public int getBatchTokenLimit() {
      return this.batchTokenLimit.orElse(120_000);
    }

    @Override
    public int getOutputDimensions() {
      return this.outputDimensions.orElse(1024);
    }

    @Override
    public Optional<Integer> getConfiguredOutputDimensions() {
      return this.outputDimensions;
    }

    @Override
    public Optional<VectorAutoEmbedQuantization> getConfiguredQuantization() {
      return this.quantization;
    }

    @Override
    public Optional<Map<String, String>> getConfiguredSimilarityByQuantization() {
      return this.similarityByQuantization;
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.BATCH_SIZE, this.batchSize)
          .field(Fields.BATCH_TOKEN_LIMIT, this.batchTokenLimit)
          .field(Fields.OUTPUT_DIMENSIONS, this.outputDimensions)
          .field(Fields.TRUNCATION, this.truncation)
          .field(Fields.MODALITY, this.modality)
          .field(Fields.QUANTIZATION, this.quantization.map(VectorAutoEmbedQuantization::getName))
          .field(Fields.SIMILARITY, this.similarityByQuantization)
          .field(Fields.SUPPORTED_DIMENSIONS, this.supportedDimensions)
          .build();
    }

    public static VoyageModelConfig fromBson(DocumentParser parser) throws BsonParseException {
      return new VoyageModelConfig(
          parser.getField(Fields.OUTPUT_DIMENSIONS).unwrap(),
          parser.getField(Fields.TRUNCATION).unwrap(),
          parser.getField(Fields.BATCH_SIZE).unwrap(),
          parser.getField(Fields.BATCH_TOKEN_LIMIT).unwrap(),
          parser.getField(Fields.MODALITY).unwrap(),
          parseQuantization(parser),
          parser.getField(Fields.SIMILARITY).unwrap(),
          parser.getField(Fields.SUPPORTED_DIMENSIONS).unwrap());
    }

    private static Optional<VectorAutoEmbedQuantization> parseQuantization(DocumentParser parser)
        throws BsonParseException {
      Optional<String> quantization = parser.getField(Fields.QUANTIZATION).unwrap();
      if (quantization.isEmpty()) {
        return Optional.empty();
      }
      Optional<VectorAutoEmbedQuantization> vectorAutoEmbedQuantization =
          VectorAutoEmbedQuantization.fromName(quantization.get());

      return vectorAutoEmbedQuantization.isPresent()
          ? vectorAutoEmbedQuantization
          : parser.getContext().handleSemanticError("invalid quantization value");
    }

    public static class Fields {
      static final Field.Optional<Integer> BATCH_SIZE =
          Field.builder("batchSize").intField().optional().noDefault();
      static final Field.Optional<Integer> BATCH_TOKEN_LIMIT =
          Field.builder("batchTokenLimit").intField().optional().noDefault();
      static final Field.Optional<Integer> OUTPUT_DIMENSIONS =
          Field.builder("outputDimensions").intField().optional().noDefault();
      static final Field.Optional<TruncationOption> TRUNCATION =
          Field.builder("truncation")
              .enumField(TruncationOption.class)
              .asUpperUnderscore()
              .optional()
              .noDefault();
      static final Field.Optional<String> MODALITY =
          Field.builder("modality").stringField().optional().noDefault();
      static final Field.Optional<String> QUANTIZATION =
          Field.builder("quantization").stringField().optional().noDefault();
      static final Field.Optional<Map<String, String>> SIMILARITY =
          Field.builder("similarity")
              .mapOf(Value.builder().stringValue().required())
              .optional()
              .noDefault();
      static final Field.Optional<List<Integer>> SUPPORTED_DIMENSIONS =
          Field.builder("supportedDimensions")
              .listOf(Value.builder().intValue().required())
              .optional()
              .noDefault();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      VoyageModelConfig that = (VoyageModelConfig) o;
      return Objects.equals(this.batchSize.orElse(null), that.batchSize.orElse(null))
          && Objects.equals(this.batchTokenLimit.orElse(null), that.batchTokenLimit.orElse(null))
          && Objects.equals(this.outputDimensions.orElse(null), that.outputDimensions.orElse(null))
          && Objects.equals(this.truncation.orElse(null), that.truncation.orElse(null))
          && Objects.equals(this.modality.orElse(null), that.modality.orElse(null))
          && Objects.equals(this.quantization.orElse(null), that.quantization.orElse(null))
          && Objects.equals(
              this.similarityByQuantization.orElse(null),
              that.similarityByQuantization.orElse(null))
          && Objects.equals(
              this.supportedDimensions.orElse(null), that.supportedDimensions.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.batchSize.orElse(null),
          this.batchTokenLimit.orElse(null),
          this.outputDimensions.orElse(null),
          this.truncation.orElse(null),
          this.modality.orElse(null),
          this.quantization.orElse(null),
          this.similarityByQuantization.orElse(null),
          this.supportedDimensions.orElse(null));
    }
  }

  /**
   * Model config for {@link EmbeddingProvider#OPENAI_COMPATIBLE}. Like {@link VoyageModelConfig}
   * without the Voyage-only knobs (truncation, modality).
   */
  public static class OpenAiModelConfig implements ModelConfig {
    public final Optional<Integer> outputDimensions;
    public final Optional<Integer> batchSize;
    public final Optional<Integer> batchTokenLimit;
    public final Optional<VectorAutoEmbedQuantization> quantization;
    // when true, send outputDimensions as the OpenAI `dimensions` field (Matryoshka shrink on
    // OpenAI/Azure text-embedding-3). default false: local engines reject the field.
    public final Optional<Boolean> forwardDimensions;
    // prefixes for query vs document inputs. some models need them (nomic-embed-text:
    // "search_query: " / "search_document: "; e5: "query: " / "passage: "). empty = no prefix.
    // separator is part of the value.
    public final Optional<String> queryPrefix;
    public final Optional<String> documentPrefix;

    public OpenAiModelConfig(
        Optional<Integer> outputDimensions,
        Optional<Integer> batchSize,
        Optional<Integer> batchTokenLimit,
        Optional<VectorAutoEmbedQuantization> quantization) {
      this(outputDimensions, batchSize, batchTokenLimit, quantization, Optional.empty());
    }

    public OpenAiModelConfig(
        Optional<Integer> outputDimensions,
        Optional<Integer> batchSize,
        Optional<Integer> batchTokenLimit,
        Optional<VectorAutoEmbedQuantization> quantization,
        Optional<Boolean> forwardDimensions) {
      this(
          outputDimensions,
          batchSize,
          batchTokenLimit,
          quantization,
          forwardDimensions,
          Optional.empty(),
          Optional.empty());
    }

    public OpenAiModelConfig(
        Optional<Integer> outputDimensions,
        Optional<Integer> batchSize,
        Optional<Integer> batchTokenLimit,
        Optional<VectorAutoEmbedQuantization> quantization,
        Optional<Boolean> forwardDimensions,
        Optional<String> queryPrefix,
        Optional<String> documentPrefix) {
      this.outputDimensions = outputDimensions;
      this.batchSize = batchSize;
      this.batchTokenLimit = batchTokenLimit;
      this.quantization = quantization;
      this.forwardDimensions = forwardDimensions;
      this.queryPrefix = queryPrefix;
      this.documentPrefix = documentPrefix;
    }

    @Override
    public EmbeddingProvider getModelProvider() {
      return EmbeddingProvider.OPENAI_COMPATIBLE;
    }

    /**
     * Whether to forward {@code outputDimensions} as the OpenAI {@code dimensions} request field.
     */
    public boolean shouldForwardDimensions() {
      return this.forwardDimensions.orElse(false);
    }

    /**
     * queryPrefix for the query tier, documentPrefix for the indexing tiers; empty string if unset.
     */
    public String inputPrefixForTier(ServiceTier tier) {
      Optional<String> prefix = tier == ServiceTier.QUERY ? this.queryPrefix : this.documentPrefix;
      return prefix.orElse("");
    }

    @Override
    public int getBatchSize() {
      // OpenAI allows up to 2048 per request, but local engines are usually much smaller —
      // default low
      return this.batchSize.orElse(96);
    }

    @Override
    public int getBatchTokenLimit() {
      return this.batchTokenLimit.orElse(120_000);
    }

    @Override
    public int getOutputDimensions() {
      return this.outputDimensions.orElse(1024);
    }

    @Override
    public Optional<Integer> getConfiguredOutputDimensions() {
      return this.outputDimensions;
    }

    @Override
    public Optional<VectorAutoEmbedQuantization> getConfiguredQuantization() {
      // float is the only quantization the client supports, so it is the default
      return this.quantization.or(() -> Optional.of(VectorAutoEmbedQuantization.FLOAT));
    }

    @Override
    public Optional<Map<String, String>> getConfiguredSimilarityByQuantization() {
      // OPENAI_COMPATIBLE has no MMS conf-call, so no per-quantization similarity defaults.
      return Optional.empty();
    }

    public static class Fields {
      static final Field.Optional<Boolean> FORWARD_DIMENSIONS =
          Field.builder("forwardDimensions").booleanField().optional().noDefault();
      static final Field.Optional<String> QUERY_PREFIX =
          Field.builder("queryPrefix").stringField().optional().noDefault();
      static final Field.Optional<String> DOCUMENT_PREFIX =
          Field.builder("documentPrefix").stringField().optional().noDefault();
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(VoyageModelConfig.Fields.OUTPUT_DIMENSIONS, this.outputDimensions)
          .field(VoyageModelConfig.Fields.BATCH_SIZE, this.batchSize)
          .field(VoyageModelConfig.Fields.BATCH_TOKEN_LIMIT, this.batchTokenLimit)
          .field(
              VoyageModelConfig.Fields.QUANTIZATION,
              this.quantization.map(VectorAutoEmbedQuantization::getName))
          .field(Fields.FORWARD_DIMENSIONS, this.forwardDimensions)
          .field(Fields.QUERY_PREFIX, this.queryPrefix)
          .field(Fields.DOCUMENT_PREFIX, this.documentPrefix)
          .build();
    }

    public static OpenAiModelConfig fromBson(DocumentParser parser) throws BsonParseException {
      return new OpenAiModelConfig(
          parser.getField(VoyageModelConfig.Fields.OUTPUT_DIMENSIONS).unwrap(),
          parser.getField(VoyageModelConfig.Fields.BATCH_SIZE).unwrap(),
          parser.getField(VoyageModelConfig.Fields.BATCH_TOKEN_LIMIT).unwrap(),
          parseQuantization(parser),
          parser.getField(Fields.FORWARD_DIMENSIONS).unwrap(),
          parser.getField(Fields.QUERY_PREFIX).unwrap(),
          parser.getField(Fields.DOCUMENT_PREFIX).unwrap());
    }

    static Optional<VectorAutoEmbedQuantization> parseQuantization(DocumentParser parser)
        throws BsonParseException {
      Optional<String> quantization =
          parser.getField(VoyageModelConfig.Fields.QUANTIZATION).unwrap();
      if (quantization.isEmpty()) {
        return Optional.empty();
      }
      Optional<VectorAutoEmbedQuantization> parsed =
          VectorAutoEmbedQuantization.fromName(quantization.get());
      return parsed.isPresent()
          ? parsed
          : parser.getContext().handleSemanticError("invalid quantization value");
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      OpenAiModelConfig that = (OpenAiModelConfig) o;
      return Objects.equals(this.outputDimensions.orElse(null), that.outputDimensions.orElse(null))
          && Objects.equals(this.batchSize.orElse(null), that.batchSize.orElse(null))
          && Objects.equals(this.batchTokenLimit.orElse(null), that.batchTokenLimit.orElse(null))
          && Objects.equals(this.quantization.orElse(null), that.quantization.orElse(null))
          && Objects.equals(
              this.forwardDimensions.orElse(null), that.forwardDimensions.orElse(null))
          && Objects.equals(this.queryPrefix.orElse(null), that.queryPrefix.orElse(null))
          && Objects.equals(this.documentPrefix.orElse(null), that.documentPrefix.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.outputDimensions.orElse(null),
          this.batchSize.orElse(null),
          this.batchTokenLimit.orElse(null),
          this.quantization.orElse(null),
          this.forwardDimensions.orElse(null),
          this.queryPrefix.orElse(null),
          this.documentPrefix.orElse(null));
    }
  }

  /**
   * Model config for {@link EmbeddingProvider#HUGGINGFACE_INFERENCE}.
   *
   * <p>{@code modelId} is the exact Hub repo id (e.g. {@code BAAI/bge-small-en-v1.5}). Hub ids are
   * case-sensitive in API paths, while catalog model names are lowercased, so the id is kept
   * separately; it defaults to the catalog model name.
   */
  public static class HuggingFaceModelConfig implements ModelConfig {
    public final Optional<String> modelId;
    public final Optional<Integer> outputDimensions;
    public final Optional<Integer> batchSize;
    public final Optional<Integer> batchTokenLimit;
    public final Optional<VectorAutoEmbedQuantization> quantization;
    // sent as `normalize` only when set; the server default applies otherwise
    public final Optional<Boolean> normalize;
    // sent as `truncate`; default true so over-long documents are cut to the model's max length
    // instead of failing the whole batch
    public final Optional<Boolean> truncate;
    // same semantics as OpenAiModelConfig: prepended to query vs document inputs
    public final Optional<String> queryPrefix;
    public final Optional<String> documentPrefix;

    public HuggingFaceModelConfig(
        Optional<String> modelId,
        Optional<Integer> outputDimensions,
        Optional<Integer> batchSize,
        Optional<Integer> batchTokenLimit,
        Optional<VectorAutoEmbedQuantization> quantization,
        Optional<Boolean> normalize,
        Optional<Boolean> truncate,
        Optional<String> queryPrefix,
        Optional<String> documentPrefix) {
      this.modelId = modelId;
      this.outputDimensions = outputDimensions;
      this.batchSize = batchSize;
      this.batchTokenLimit = batchTokenLimit;
      this.quantization = quantization;
      this.normalize = normalize;
      this.truncate = truncate;
      this.queryPrefix = queryPrefix;
      this.documentPrefix = documentPrefix;
    }

    @Override
    public EmbeddingProvider getModelProvider() {
      return EmbeddingProvider.HUGGINGFACE_INFERENCE;
    }

    /** Hub repo id to call, falling back to the (lowercased) catalog model name. */
    public String modelIdOrDefault(String catalogModelName) {
      return this.modelId.filter(id -> !id.isBlank()).orElse(catalogModelName);
    }

    public boolean shouldTruncate() {
      return this.truncate.orElse(true);
    }

    /**
     * queryPrefix for the query tier, documentPrefix for the indexing tiers; empty string if unset.
     */
    public String inputPrefixForTier(ServiceTier tier) {
      Optional<String> prefix = tier == ServiceTier.QUERY ? this.queryPrefix : this.documentPrefix;
      return prefix.orElse("");
    }

    @Override
    public int getBatchSize() {
      // TEI's default max client batch size; hf-inference serves CPU models, keep batches small
      return this.batchSize.orElse(32);
    }

    @Override
    public int getBatchTokenLimit() {
      return this.batchTokenLimit.orElse(120_000);
    }

    @Override
    public int getOutputDimensions() {
      return this.outputDimensions.orElse(1024);
    }

    @Override
    public Optional<Integer> getConfiguredOutputDimensions() {
      return this.outputDimensions;
    }

    @Override
    public Optional<VectorAutoEmbedQuantization> getConfiguredQuantization() {
      // float is the only quantization the client supports, so it is the default
      return this.quantization.or(() -> Optional.of(VectorAutoEmbedQuantization.FLOAT));
    }

    @Override
    public Optional<Map<String, String>> getConfiguredSimilarityByQuantization() {
      // no MMS conf-call, so no per-quantization similarity defaults
      return Optional.empty();
    }

    public static class Fields {
      static final Field.Optional<String> MODEL_ID =
          Field.builder("modelId").stringField().optional().noDefault();
      static final Field.Optional<Boolean> NORMALIZE =
          Field.builder("normalize").booleanField().optional().noDefault();
      static final Field.Optional<Boolean> TRUNCATE =
          Field.builder("truncate").booleanField().optional().noDefault();
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.MODEL_ID, this.modelId)
          .field(VoyageModelConfig.Fields.OUTPUT_DIMENSIONS, this.outputDimensions)
          .field(VoyageModelConfig.Fields.BATCH_SIZE, this.batchSize)
          .field(VoyageModelConfig.Fields.BATCH_TOKEN_LIMIT, this.batchTokenLimit)
          .field(
              VoyageModelConfig.Fields.QUANTIZATION,
              this.quantization.map(VectorAutoEmbedQuantization::getName))
          .field(Fields.NORMALIZE, this.normalize)
          .field(Fields.TRUNCATE, this.truncate)
          .field(OpenAiModelConfig.Fields.QUERY_PREFIX, this.queryPrefix)
          .field(OpenAiModelConfig.Fields.DOCUMENT_PREFIX, this.documentPrefix)
          .build();
    }

    public static HuggingFaceModelConfig fromBson(DocumentParser parser) throws BsonParseException {
      return new HuggingFaceModelConfig(
          parser.getField(Fields.MODEL_ID).unwrap(),
          parser.getField(VoyageModelConfig.Fields.OUTPUT_DIMENSIONS).unwrap(),
          parser.getField(VoyageModelConfig.Fields.BATCH_SIZE).unwrap(),
          parser.getField(VoyageModelConfig.Fields.BATCH_TOKEN_LIMIT).unwrap(),
          OpenAiModelConfig.parseQuantization(parser),
          parser.getField(Fields.NORMALIZE).unwrap(),
          parser.getField(Fields.TRUNCATE).unwrap(),
          parser.getField(OpenAiModelConfig.Fields.QUERY_PREFIX).unwrap(),
          parser.getField(OpenAiModelConfig.Fields.DOCUMENT_PREFIX).unwrap());
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      HuggingFaceModelConfig that = (HuggingFaceModelConfig) o;
      return Objects.equals(this.modelId.orElse(null), that.modelId.orElse(null))
          && Objects.equals(this.outputDimensions.orElse(null), that.outputDimensions.orElse(null))
          && Objects.equals(this.batchSize.orElse(null), that.batchSize.orElse(null))
          && Objects.equals(this.batchTokenLimit.orElse(null), that.batchTokenLimit.orElse(null))
          && Objects.equals(this.quantization.orElse(null), that.quantization.orElse(null))
          && Objects.equals(this.normalize.orElse(null), that.normalize.orElse(null))
          && Objects.equals(this.truncate.orElse(null), that.truncate.orElse(null))
          && Objects.equals(this.queryPrefix.orElse(null), that.queryPrefix.orElse(null))
          && Objects.equals(this.documentPrefix.orElse(null), that.documentPrefix.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.modelId.orElse(null),
          this.outputDimensions.orElse(null),
          this.batchSize.orElse(null),
          this.batchTokenLimit.orElse(null),
          this.quantization.orElse(null),
          this.normalize.orElse(null),
          this.truncate.orElse(null),
          this.queryPrefix.orElse(null),
          this.documentPrefix.orElse(null));
    }
  }

  /**
   * Model config for {@link EmbeddingProvider#AWS_BEDROCK} (Amazon Titan Text Embeddings V2 via
   * {@code InvokeModel}).
   *
   * <p>{@code modelId} is the Bedrock model id or its ARN (e.g. {@code
   * amazon.titan-embed-text-v2:0}); it defaults to the catalog model name. {@code region} picks the
   * {@code bedrock-runtime} endpoint and the SigV4 signing scope; when unset it comes from the AWS
   * default region chain ({@code AWS_REGION}, {@code ~/.aws/config}, instance metadata).
   */
  public static class BedrockModelConfig implements ModelConfig {
    public final Optional<String> modelId;
    public final Optional<String> region;
    public final Optional<Integer> outputDimensions;
    public final Optional<Integer> batchSize;
    public final Optional<Integer> batchTokenLimit;
    public final Optional<VectorAutoEmbedQuantization> quantization;
    // sent as `normalize` only when set; Titan normalizes by default
    public final Optional<Boolean> normalize;

    public BedrockModelConfig(
        Optional<String> modelId,
        Optional<String> region,
        Optional<Integer> outputDimensions,
        Optional<Integer> batchSize,
        Optional<Integer> batchTokenLimit,
        Optional<VectorAutoEmbedQuantization> quantization,
        Optional<Boolean> normalize) {
      // blank reads as unset everywhere, so a blank workload override inherits the base value
      // instead of clearing it (unlike credentials, where blank is an error, a blank model id or
      // region only falls back to a default the operator can see)
      this.modelId = modelId.filter(id -> !id.isBlank());
      this.region = region.filter(name -> !name.isBlank());
      this.outputDimensions = outputDimensions;
      this.batchSize = batchSize;
      this.batchTokenLimit = batchTokenLimit;
      this.quantization = quantization;
      this.normalize = normalize;
    }

    @Override
    public EmbeddingProvider getModelProvider() {
      return EmbeddingProvider.AWS_BEDROCK;
    }

    /** Bedrock model id to invoke, falling back to the (lowercased) catalog model name. */
    public String modelIdOrDefault(String catalogModelName) {
      return this.modelId.map(String::trim).filter(id -> !id.isEmpty()).orElse(catalogModelName);
    }

    /** Configured model id, if a non-blank one is set. */
    public Optional<String> configuredModelId() {
      return this.modelId.map(String::trim).filter(id -> !id.isEmpty());
    }

    /**
     * Whether a workload tier of {@code config} ends up with no model id, so the client sends the
     * catalog model name instead (see {@link #modelIdOrDefault}).
     */
    static boolean someTierDefaultsModelId(EmbeddingConfig config) {
      Optional<String> base =
          config.getModelConfigBase() instanceof BedrockModelConfig bedrock
              ? bedrock.configuredModelId()
              : Optional.empty();
      return Stream.of(
              config.getQueryParams(),
              config.getChangeStreamParams(),
              config.getCollectionScanParams())
          .map(
              params ->
                  params
                      .flatMap(workload -> workload.modelConfigOverride)
                      .flatMap(
                          override ->
                              override instanceof BedrockModelConfig bedrock
                                  ? bedrock.configuredModelId()
                                  : Optional.empty()))
          .anyMatch(override -> override.or(() -> base).isEmpty());
    }

    /** Configured region, if a non-blank one is set. */
    public Optional<String> configuredRegion() {
      return this.region.map(String::trim).filter(region -> !region.isEmpty());
    }

    @Override
    public int getBatchSize() {
      // Titan takes one text per InvokeModel call, so a batch is sent as this many concurrent
      // requests
      return this.batchSize.orElse(8);
    }

    @Override
    public int getBatchTokenLimit() {
      // 8 inputs at Titan v2's 8192-token per-input limit
      return this.batchTokenLimit.orElse(65_536);
    }

    @Override
    public int getOutputDimensions() {
      return this.outputDimensions.orElse(BedrockApiSchema.TITAN_DEFAULT_DIMENSIONS);
    }

    @Override
    public Optional<Integer> getConfiguredOutputDimensions() {
      // Titan's own default, so an index without numDimensions still resolves
      return Optional.of(getOutputDimensions());
    }

    @Override
    public Optional<VectorAutoEmbedQuantization> getConfiguredQuantization() {
      // float is the only quantization the client supports, so it is the default
      return this.quantization.or(() -> Optional.of(VectorAutoEmbedQuantization.FLOAT));
    }

    @Override
    public Optional<Map<String, String>> getConfiguredSimilarityByQuantization() {
      // no MMS conf-call, so no per-quantization similarity defaults
      return Optional.empty();
    }

    public static class Fields {
      static final Field.Optional<String> REGION =
          Field.builder("region").stringField().optional().noDefault();
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(HuggingFaceModelConfig.Fields.MODEL_ID, this.modelId)
          .field(Fields.REGION, this.region)
          .field(VoyageModelConfig.Fields.OUTPUT_DIMENSIONS, this.outputDimensions)
          .field(VoyageModelConfig.Fields.BATCH_SIZE, this.batchSize)
          .field(VoyageModelConfig.Fields.BATCH_TOKEN_LIMIT, this.batchTokenLimit)
          .field(
              VoyageModelConfig.Fields.QUANTIZATION,
              this.quantization.map(VectorAutoEmbedQuantization::getName))
          .field(HuggingFaceModelConfig.Fields.NORMALIZE, this.normalize)
          .build();
    }

    public static BedrockModelConfig fromBson(DocumentParser parser) throws BsonParseException {
      BedrockModelConfig config =
          new BedrockModelConfig(
              parser.getField(HuggingFaceModelConfig.Fields.MODEL_ID).unwrap(),
              parser.getField(Fields.REGION).unwrap(),
              parser.getField(VoyageModelConfig.Fields.OUTPUT_DIMENSIONS).unwrap(),
              parser.getField(VoyageModelConfig.Fields.BATCH_SIZE).unwrap(),
              parser.getField(VoyageModelConfig.Fields.BATCH_TOKEN_LIMIT).unwrap(),
              OpenAiModelConfig.parseQuantization(parser),
              parser.getField(HuggingFaceModelConfig.Fields.NORMALIZE).unwrap());
      if (config.outputDimensions.isPresent()
          && !BedrockApiSchema.TITAN_DIMENSIONS.contains(config.outputDimensions.get())) {
        return parser
            .getContext()
            .handleSemanticError("outputDimensions must be 256, 512 or 1024");
      }
      // it becomes the default of every index on this model, and the client only does float
      if (config.quantization.isPresent()
          && config.quantization.get() != VectorAutoEmbedQuantization.FLOAT) {
        return parser.getContext().handleSemanticError("quantization must be float");
      }
      // it becomes the endpoint host name
      if (config.configuredRegion().isPresent()
          && !BedrockApiSchema.isRegionName(config.configuredRegion().get())) {
        return parser
            .getContext()
            .handleSemanticError(
                "region must be an AWS region name such as us-east-1, got "
                    + config.configuredRegion().get());
      }
      // every text would come back as a 400, so refuse it here
      Optional<String> otherModel =
          config.modelId.map(String::trim).filter(BedrockApiSchema::namesOtherModel);
      if (otherModel.isPresent()) {
        return parser
            .getContext()
            .handleSemanticError(
                "modelId "
                    + otherModel.get()
                    + " is not supported: only Amazon Titan Text Embeddings V2"
                    + " (amazon.titan-embed-text-v2:0) is");
      }
      // batches are only split once they reach batchSize, so 0 would never split
      if (config.batchSize.isPresent() && config.batchSize.get() <= 0) {
        return parser.getContext().handleSemanticError("batchSize must be positive");
      }
      if (config.batchTokenLimit.isPresent() && config.batchTokenLimit.get() <= 0) {
        return parser.getContext().handleSemanticError("batchTokenLimit must be positive");
      }
      return config;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      BedrockModelConfig that = (BedrockModelConfig) o;
      return Objects.equals(this.modelId.orElse(null), that.modelId.orElse(null))
          && Objects.equals(this.region.orElse(null), that.region.orElse(null))
          && Objects.equals(this.outputDimensions.orElse(null), that.outputDimensions.orElse(null))
          && Objects.equals(this.batchSize.orElse(null), that.batchSize.orElse(null))
          && Objects.equals(this.batchTokenLimit.orElse(null), that.batchTokenLimit.orElse(null))
          && Objects.equals(this.quantization.orElse(null), that.quantization.orElse(null))
          && Objects.equals(this.normalize.orElse(null), that.normalize.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.modelId.orElse(null),
          this.region.orElse(null),
          this.outputDimensions.orElse(null),
          this.batchSize.orElse(null),
          this.batchTokenLimit.orElse(null),
          this.quantization.orElse(null),
          this.normalize.orElse(null));
    }
  }

  public interface EmbeddingCredentials extends DocumentEncodable {
    EmbeddingProvider getCredentialProvider();

    EmbeddingCredentials copySanitized(String placeholder);

    // Used for client side rate limiting
    String getCredentialsUuID();
  }

  public static class VoyageEmbeddingCredentials implements EmbeddingCredentials {
    public final String apiToken;
    public final String expirationDate;
    public final EmbeddingProvider provider;

    public VoyageEmbeddingCredentials(String apiToken, String expirationDate) {
      this.apiToken = apiToken;
      this.expirationDate = expirationDate;
      this.provider = EmbeddingProvider.VOYAGE;
    }

    @VisibleForTesting
    public VoyageEmbeddingCredentials(String apiToken) {
      this(apiToken, "");
    }

    // TODO(CLOUDP-310761): Skips deserializing expiration date for now to avoid logging too
    // frequently.
    public static VoyageEmbeddingCredentials fromBson(DocumentParser parser)
        throws BsonParseException {
      return new VoyageEmbeddingCredentials(parser.getField(Fields.API_TOKEN).unwrap());
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.API_TOKEN, this.apiToken)
          .field(Fields.EXPIRATION, this.expirationDate)
          .build();
    }

    @Override
    public EmbeddingProvider getCredentialProvider() {
      return this.provider;
    }

    @Override
    public EmbeddingCredentials copySanitized(String placeholder) {
      return new VoyageEmbeddingCredentials(placeholder, this.expirationDate);
    }

    @Override
    public String getCredentialsUuID() {
      return UUID.nameUUIDFromBytes(
              Hashing.sha256().hashString(this.apiToken, StandardCharsets.UTF_8).asBytes())
          .toString();
    }

    public static class Fields {
      static final Field.Required<String> API_TOKEN =
          Field.builder("apiToken").stringField().required();
      static final Field.Required<String> EXPIRATION =
          Field.builder("expirationDate").stringField().required();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      VoyageEmbeddingCredentials that = (VoyageEmbeddingCredentials) o;
      // For VoyageEmbeddingCredentials, expiration date isn't an actionable field so we don't need
      // to consider it for comparing two of these objects
      return Objects.equals(this.apiToken, that.apiToken) && this.provider == that.provider;
    }

    @Override
    public int hashCode() {
      return Objects.hash(this.apiToken, this.provider);
    }
  }

  /**
   * Credentials for {@link EmbeddingProvider#OPENAI_COMPATIBLE}. API key is optional: local engines
   * (Ollama, vLLM, TEI) need none; cloud endpoints send it as {@code Authorization: Bearer <key>}.
   *
   * <p>{@code authHeaderName} defaults to {@code Authorization}; set it to {@code api-key} for
   * Azure OpenAI, which wants the raw key in an {@code api-key} header.
   */
  public static class OpenAiEmbeddingCredentials implements EmbeddingCredentials {
    public final Optional<String> apiKey;
    public final Optional<String> authHeaderName;

    public OpenAiEmbeddingCredentials(Optional<String> apiKey) {
      this(apiKey, Optional.empty());
    }

    public OpenAiEmbeddingCredentials(Optional<String> apiKey, Optional<String> authHeaderName) {
      this.apiKey = apiKey;
      this.authHeaderName = authHeaderName;
    }

    public static OpenAiEmbeddingCredentials fromBson(DocumentParser parser)
        throws BsonParseException {
      return new OpenAiEmbeddingCredentials(
          parser.getField(Fields.API_KEY).unwrap(),
          parser.getField(Fields.AUTH_HEADER_NAME).unwrap());
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.API_KEY, this.apiKey)
          .field(Fields.AUTH_HEADER_NAME, this.authHeaderName)
          .build();
    }

    @Override
    public EmbeddingProvider getCredentialProvider() {
      return EmbeddingProvider.OPENAI_COMPATIBLE;
    }

    @Override
    public EmbeddingCredentials copySanitized(String placeholder) {
      return new OpenAiEmbeddingCredentials(
          this.apiKey.map(ignored -> placeholder), this.authHeaderName);
    }

    @Override
    public String getCredentialsUuID() {
      // id for client-side rate limiting. the limiter map is per-model, so this never shares a
      // limiter across models. keyless engines get a fixed id, so that one model's tiers share a
      // bucket — fine, a local engine has one capacity.
      return UUID.nameUUIDFromBytes(
              Hashing.sha256()
                  .hashString(this.apiKey.orElse("openai-compat-no-key"), StandardCharsets.UTF_8)
                  .asBytes())
          .toString();
    }

    public static class Fields {
      static final Field.Optional<String> API_KEY =
          Field.builder("apiKey").stringField().optional().noDefault();
      // default "Authorization" at the client; set "api-key" for Azure OpenAI
      static final Field.Optional<String> AUTH_HEADER_NAME =
          Field.builder("authHeaderName").stringField().optional().noDefault();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      OpenAiEmbeddingCredentials that = (OpenAiEmbeddingCredentials) o;
      return Objects.equals(this.apiKey.orElse(null), that.apiKey.orElse(null))
          && Objects.equals(this.authHeaderName.orElse(null), that.authHeaderName.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hash(this.apiKey.orElse(null), this.authHeaderName.orElse(null));
    }
  }

  /**
   * Credentials for {@link EmbeddingProvider#HUGGINGFACE_INFERENCE}: a Hugging Face user access
   * token ({@code hf_...}) with the "Make calls to Inference Providers" permission, sent as {@code
   * Authorization: Bearer <token>}. Optional at parse time so a self-hosted TEI endpoint can run
   * keyless; the hosted router rejects requests without one (HTTP 401).
   */
  public static class HuggingFaceEmbeddingCredentials implements EmbeddingCredentials {
    public final Optional<String> apiToken;

    public HuggingFaceEmbeddingCredentials(Optional<String> apiToken) {
      this.apiToken = apiToken;
    }

    public static HuggingFaceEmbeddingCredentials fromBson(DocumentParser parser)
        throws BsonParseException {
      return new HuggingFaceEmbeddingCredentials(parser.getField(Fields.API_TOKEN).unwrap());
    }

    /** True when a non-blank token is configured. */
    public boolean hasToken() {
      return this.apiToken.filter(token -> !token.isBlank()).isPresent();
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder().field(Fields.API_TOKEN, this.apiToken).build();
    }

    @Override
    public EmbeddingProvider getCredentialProvider() {
      return EmbeddingProvider.HUGGINGFACE_INFERENCE;
    }

    @Override
    public EmbeddingCredentials copySanitized(String placeholder) {
      return new HuggingFaceEmbeddingCredentials(this.apiToken.map(ignored -> placeholder));
    }

    @Override
    public String getCredentialsUuID() {
      return UUID.nameUUIDFromBytes(
              Hashing.sha256()
                  .hashString(this.apiToken.orElse("huggingface-no-token"), StandardCharsets.UTF_8)
                  .asBytes())
          .toString();
    }

    public static class Fields {
      static final Field.Optional<String> API_TOKEN =
          Field.builder("apiToken").stringField().optional().noDefault();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      HuggingFaceEmbeddingCredentials that = (HuggingFaceEmbeddingCredentials) o;
      return Objects.equals(this.apiToken.orElse(null), that.apiToken.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hashCode(this.apiToken.orElse(null));
    }
  }

  /**
   * Credentials for {@link EmbeddingProvider#AWS_BEDROCK}. Three modes, picked by which fields are
   * set:
   *
   * <ul>
   *   <li>{@code accessKeyId} + {@code secretAccessKey} (+ {@code sessionToken} for temporary
   *       credentials): requests are SigV4-signed with these keys;
   *   <li>{@code apiKey}: an Amazon Bedrock API key, sent as {@code Authorization: Bearer <key>};
   *   <li>nothing: requests are SigV4-signed with whatever the AWS default credential chain finds
   *       (environment, {@code ~/.aws} profile, ECS task role, EKS Pod Identity, EC2 instance
   *       profile). Sources that need STS (IRSA, assumed-role profiles) are not available: the
   *       {@code sts} SDK module isn't shipped.
   * </ul>
   */
  public static class BedrockEmbeddingCredentials implements EmbeddingCredentials {
    public final Optional<String> accessKeyId;
    public final Optional<String> secretAccessKey;
    public final Optional<String> sessionToken;
    public final Optional<String> apiKey;

    public BedrockEmbeddingCredentials(
        Optional<String> accessKeyId,
        Optional<String> secretAccessKey,
        Optional<String> sessionToken,
        Optional<String> apiKey) {
      this.accessKeyId = accessKeyId;
      this.secretAccessKey = secretAccessKey;
      this.sessionToken = sessionToken;
      this.apiKey = apiKey;
    }

    /** Credentials resolved by the AWS default credential chain. */
    public static BedrockEmbeddingCredentials defaultChain() {
      return new BedrockEmbeddingCredentials(
          Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
    }

    public static BedrockEmbeddingCredentials fromBson(DocumentParser parser)
        throws BsonParseException {
      BedrockEmbeddingCredentials credentials =
          new BedrockEmbeddingCredentials(
              parser.getField(Fields.ACCESS_KEY_ID).unwrap(),
              parser.getField(Fields.SECRET_ACCESS_KEY).unwrap(),
              parser.getField(Fields.SESSION_TOKEN).unwrap(),
              parser.getField(Fields.API_KEY).unwrap());
      // a blank field (e.g. an unset template variable) would read as unset and silently sign
      // with the host's default-chain identity: leaving the fields out is the only way to ask
      // for the default chain
      Optional<String> blankField =
          Stream.of(
                  Map.entry(Fields.ACCESS_KEY_ID.getName(), credentials.accessKeyId),
                  Map.entry(Fields.SECRET_ACCESS_KEY.getName(), credentials.secretAccessKey),
                  Map.entry(Fields.SESSION_TOKEN.getName(), credentials.sessionToken),
                  Map.entry(Fields.API_KEY.getName(), credentials.apiKey))
              .filter(field -> field.getValue().filter(String::isBlank).isPresent())
              .map(Map.Entry::getKey)
              .findFirst();
      if (blankField.isPresent()) {
        return parser
            .getContext()
            .handleSemanticError(
                blankField.get()
                    + " is blank; leave the credential fields out to use the AWS default"
                    + " credential chain");
      }
      // half a key pair would silently fall back to the default chain and sign as someone else
      if (isSet(credentials.accessKeyId) != isSet(credentials.secretAccessKey)) {
        return parser
            .getContext()
            .handleSemanticError("accessKeyId and secretAccessKey must be set together");
      }
      if (isSet(credentials.sessionToken) && !credentials.hasStaticKeys()) {
        return parser
            .getContext()
            .handleSemanticError("sessionToken requires accessKeyId and secretAccessKey");
      }
      if (credentials.hasApiKey() && credentials.hasStaticKeys()) {
        return parser
            .getContext()
            .handleSemanticError("set either apiKey or accessKeyId/secretAccessKey, not both");
      }
      return credentials;
    }

    private static boolean isSet(Optional<String> value) {
      return value.filter(text -> !text.isBlank()).isPresent();
    }

    /** True when a non-blank Bedrock API key is configured. */
    public boolean hasApiKey() {
      return isSet(this.apiKey);
    }

    /** True when a non-blank access key pair is configured. */
    public boolean hasStaticKeys() {
      return isSet(this.accessKeyId) && isSet(this.secretAccessKey);
    }

    /** The session token, if a non-blank one is configured. */
    public Optional<String> configuredSessionToken() {
      return this.sessionToken.filter(token -> !token.isBlank());
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.ACCESS_KEY_ID, this.accessKeyId)
          .field(Fields.SECRET_ACCESS_KEY, this.secretAccessKey)
          .field(Fields.SESSION_TOKEN, this.sessionToken)
          .field(Fields.API_KEY, this.apiKey)
          .build();
    }

    @Override
    public EmbeddingProvider getCredentialProvider() {
      return EmbeddingProvider.AWS_BEDROCK;
    }

    @Override
    public EmbeddingCredentials copySanitized(String placeholder) {
      return new BedrockEmbeddingCredentials(
          this.accessKeyId.map(ignored -> placeholder),
          this.secretAccessKey.map(ignored -> placeholder),
          this.sessionToken.map(ignored -> placeholder),
          this.apiKey.map(ignored -> placeholder));
    }

    @Override
    public String getCredentialsUuID() {
      // id for client-side rate limiting: the key id is enough to tell key pairs apart, so their
      // secret is not used; an API key has no separate id, so it is hashed itself; default-chain
      // credentials share one bucket per model
      String identity =
          hasApiKey()
              ? this.apiKey.orElseThrow()
              : this.accessKeyId.filter(id -> !id.isBlank()).orElse("aws-bedrock-default-chain");
      return UUID.nameUUIDFromBytes(
              Hashing.sha256().hashString(identity, StandardCharsets.UTF_8).asBytes())
          .toString();
    }

    public static class Fields {
      static final Field.Optional<String> ACCESS_KEY_ID =
          Field.builder("accessKeyId").stringField().optional().noDefault();
      static final Field.Optional<String> SECRET_ACCESS_KEY =
          Field.builder("secretAccessKey").stringField().optional().noDefault();
      static final Field.Optional<String> SESSION_TOKEN =
          Field.builder("sessionToken").stringField().optional().noDefault();
      static final Field.Optional<String> API_KEY =
          Field.builder("apiKey").stringField().optional().noDefault();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      BedrockEmbeddingCredentials that = (BedrockEmbeddingCredentials) o;
      return Objects.equals(this.accessKeyId.orElse(null), that.accessKeyId.orElse(null))
          && Objects.equals(this.secretAccessKey.orElse(null), that.secretAccessKey.orElse(null))
          && Objects.equals(this.sessionToken.orElse(null), that.sessionToken.orElse(null))
          && Objects.equals(this.apiKey.orElse(null), that.apiKey.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.accessKeyId.orElse(null),
          this.secretAccessKey.orElse(null),
          this.sessionToken.orElse(null),
          this.apiKey.orElse(null));
    }
  }

  public static class WorkloadParams implements DocumentEncodable {
    public final Optional<ModelConfig> modelConfigOverride;
    public final Optional<ErrorHandlingConfig> errorHandlingConfigOverride;
    public final Optional<EmbeddingCredentials> credentialsOverride;
    public final Optional<EmbeddingCredentials> tenantCredentials;

    public WorkloadParams(
        Optional<ModelConfig> workloadModelConfig,
        Optional<ErrorHandlingConfig> workloadErrorHandlingConfig,
        Optional<EmbeddingCredentials> workloadCredentials,
        Optional<EmbeddingCredentials> tenantCredentials) {
      this.modelConfigOverride = workloadModelConfig;
      this.errorHandlingConfigOverride = workloadErrorHandlingConfig;
      this.credentialsOverride = workloadCredentials;
      this.tenantCredentials = tenantCredentials;
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.MODEL_CONFIG_OVERRIDE, this.modelConfigOverride)
          .field(Fields.ERROR_HANDLING_CONFIG_OVERRIDE, this.errorHandlingConfigOverride)
          .field(Fields.CREDENTIALS_OVERRIDE, this.credentialsOverride)
          .field(Fields.TENANT_CREDENTIALS, this.tenantCredentials)
          .build();
    }

    public static WorkloadParams fromBson(DocumentParser parser) throws BsonParseException {
      return new WorkloadParams(
          parser.getField(Fields.MODEL_CONFIG_OVERRIDE).unwrap(),
          parser.getField(Fields.ERROR_HANDLING_CONFIG_OVERRIDE).unwrap(),
          parser.getField(Fields.CREDENTIALS_OVERRIDE).unwrap(),
          parser.getField(Fields.TENANT_CREDENTIALS).unwrap());
    }

    public Optional<WorkloadParams> copySanitized(String placeholder) {
      return Optional.of(
          new WorkloadParams(
              this.modelConfigOverride,
              this.errorHandlingConfigOverride,
              this.credentialsOverride.map(
                  embeddingCredentials -> embeddingCredentials.copySanitized(placeholder)),
              this.tenantCredentials.map(
                  embeddingCredentials -> embeddingCredentials.copySanitized(placeholder))));
    }

    static class Fields {
      static final Field.Optional<ModelConfig> MODEL_CONFIG_OVERRIDE =
          Field.builder("modelConfig")
              .classField(EmbeddingConfigFactory::getModelConfig)
              .allowUnknownFields()
              .optional()
              .noDefault();
      static final Field.Optional<ErrorHandlingConfig> ERROR_HANDLING_CONFIG_OVERRIDE =
          Field.builder("errorHandlingConfig")
              .classField(ErrorHandlingConfig::fromBson)
              .allowUnknownFields()
              .optional()
              .noDefault();
      static final Field.Optional<EmbeddingCredentials> CREDENTIALS_OVERRIDE =
          Field.builder("credentials")
              .classField(EmbeddingConfigFactory::getCredentials)
              .allowUnknownFields()
              .optional()
              .noDefault();
      static final Field.Optional<EmbeddingCredentials> TENANT_CREDENTIALS =
          Field.builder("tenantCredentials")
              .classField(EmbeddingConfigFactory::getCredentials)
              .allowUnknownFields()
              .optional()
              .noDefault();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      WorkloadParams that = (WorkloadParams) o;
      return Objects.equals(
              this.modelConfigOverride.orElse(null), that.modelConfigOverride.orElse(null))
          && Objects.equals(
              this.errorHandlingConfigOverride.orElse(null),
              that.errorHandlingConfigOverride.orElse(null))
          && Objects.equals(
              this.credentialsOverride.orElse(null), that.credentialsOverride.orElse(null))
          && Objects.equals(
              this.tenantCredentials.orElse(null), that.tenantCredentials.orElse(null));
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.modelConfigOverride.orElse(null),
          this.errorHandlingConfigOverride.orElse(null),
          this.credentialsOverride.orElse(null),
          this.tenantCredentials.orElse(null));
    }
  }

  public static class ErrorHandlingConfig implements DocumentEncodable {
    public final Long initialRetryWaitMs;
    public final Integer maxRetries;
    public final Long maxRetryWaitMs;
    public final Double jitter;

    public ErrorHandlingConfig(
        Integer maxRetries, Long initialRetrayWaitMs, Long maxRetryWaitMs, Double jitter) {
      this.maxRetries = maxRetries;
      this.initialRetryWaitMs = initialRetrayWaitMs;
      this.maxRetryWaitMs = maxRetryWaitMs;
      this.jitter = jitter;
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.MAX_RETRIES, this.maxRetries)
          .field(Fields.INITIAL_RETRY_WAIT_MS, this.initialRetryWaitMs)
          .field(Fields.MAX_RETRY_WAIT_MS, this.maxRetryWaitMs)
          .field(Fields.JITTER, this.jitter)
          .build();
    }

    public static ErrorHandlingConfig fromBson(DocumentParser parser) throws BsonParseException {
      return new ErrorHandlingConfig(
          parser.getField(Fields.MAX_RETRIES).unwrap(),
          parser.getField(Fields.INITIAL_RETRY_WAIT_MS).unwrap(),
          parser.getField(Fields.MAX_RETRY_WAIT_MS).unwrap(),
          parser.getField(Fields.JITTER).unwrap());
    }

    public static class Fields {
      static final Field.Required<Integer> MAX_RETRIES =
          Field.builder("maxRetries").intField().required();
      static final Field.Required<Long> INITIAL_RETRY_WAIT_MS =
          Field.builder("initialRetryWaitMs").longField().required();
      static final Field.Required<Long> MAX_RETRY_WAIT_MS =
          Field.builder("maxRetryWaitMs").longField().required();
      static final Field.Required<Double> JITTER = Field.builder("jitter").doubleField().required();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      ErrorHandlingConfig that = (ErrorHandlingConfig) o;
      return Objects.equals(this.initialRetryWaitMs, that.initialRetryWaitMs)
          && Objects.equals(this.maxRetries, that.maxRetries)
          && Objects.equals(this.maxRetryWaitMs, that.maxRetryWaitMs)
          && Objects.equals(this.jitter, that.jitter);
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          this.initialRetryWaitMs, this.maxRetries, this.maxRetryWaitMs, this.jitter);
    }
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    EmbeddingServiceConfig that = (EmbeddingServiceConfig) o;
    return this.embeddingProvider == that.embeddingProvider
        && Objects.equals(this.modelName, that.modelName)
        && Objects.equals(this.embeddingConfig, that.embeddingConfig)
        && Objects.equals(this.compatibleModels, that.compatibleModels);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        this.embeddingProvider, this.modelName, this.embeddingConfig, this.compatibleModels);
  }
}
