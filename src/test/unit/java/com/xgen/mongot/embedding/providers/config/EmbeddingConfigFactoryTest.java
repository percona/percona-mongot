package com.xgen.mongot.embedding.providers.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.xgen.mongot.embedding.providers.configs.EmbeddingConfigFactory;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EmbeddingProvider;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EntraIdCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.HuggingFaceEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.HuggingFaceModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.ModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.OpenAiEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.OpenAiModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.ServiceTier;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.VoyageEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.VoyageModelConfig;
import com.xgen.mongot.index.definition.quantization.VectorAutoEmbedQuantization;
import com.xgen.mongot.util.bson.parser.BsonDocumentParser;
import com.xgen.mongot.util.bson.parser.BsonParseException;
import java.util.Optional;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.junit.Test;

public class EmbeddingConfigFactoryTest {

  private static BsonDocument tagged(String provider, String json) {
    BsonDocument doc = BsonDocument.parse(json);
    doc.put("_provider", new BsonString(provider));
    return doc;
  }

  private static EmbeddingCredentials credentials(BsonDocument doc) throws BsonParseException {
    return EmbeddingConfigFactory.getCredentials(BsonDocumentParser.fromRoot(doc).build());
  }

  private static ModelConfig modelConfig(BsonDocument doc) throws BsonParseException {
    return EmbeddingConfigFactory.getModelConfig(BsonDocumentParser.fromRoot(doc).build());
  }

  @Test
  public void getCredentials_voyage() throws Exception {
    EmbeddingCredentials creds =
        credentials(tagged("VOYAGE", "{apiToken: 'v-token', expirationDate: ''}"));
    assertEquals(new VoyageEmbeddingCredentials("v-token"), creds);
  }

  @Test
  public void getCredentials_openAiCompatible() throws Exception {
    EmbeddingCredentials creds = credentials(tagged("OPENAI_COMPATIBLE", "{apiKey: 'sk-1'}"));
    assertEquals(new OpenAiEmbeddingCredentials(Optional.of("sk-1")), creds);
  }

  @Test
  public void getCredentials_openAiCompatibleWithEntraIdClientSecret_defaultsScope()
      throws Exception {
    EmbeddingCredentials creds =
        credentials(
            tagged(
                "OPENAI_COMPATIBLE",
                "{entraId: {type: 'clientSecret', tenantId: 'contoso.onmicrosoft.com',"
                    + " clientId: 'app-id', clientSecretFile: '/etc/mongot/entra-secret'}}"));

    EntraIdCredentials expected =
        new EntraIdCredentials(
            EntraIdCredentials.Type.CLIENT_SECRET,
            Optional.of("contoso.onmicrosoft.com"),
            Optional.of("app-id"),
            Optional.of("/etc/mongot/entra-secret"),
            Optional.empty(),
            "https://ai.azure.com/.default");
    assertEquals(
        new OpenAiEmbeddingCredentials(Optional.empty(), Optional.empty(), Optional.of(expected)),
        creds);
  }

  @Test
  public void getCredentials_openAiCompatibleWithEntraIdWorkloadIdentity_parses() throws Exception {
    OpenAiEmbeddingCredentials creds =
        (OpenAiEmbeddingCredentials)
            credentials(
                tagged(
                    "OPENAI_COMPATIBLE",
                    "{entraId: {type: 'workloadIdentity', tenantId: 't', clientId: 'c',"
                        + " federatedTokenFile: '/var/run/token', scope: 'https://x/.default'}}"));

    EntraIdCredentials entraId = creds.entraId.orElseThrow();
    assertEquals(EntraIdCredentials.Type.WORKLOAD_IDENTITY, entraId.type());
    assertEquals(Optional.of("/var/run/token"), entraId.federatedTokenFile());
    assertEquals("https://x/.default", entraId.scope());
  }

  @Test
  public void getCredentials_openAiCompatibleWithEntraIdManagedIdentity_parses() throws Exception {
    OpenAiEmbeddingCredentials creds =
        (OpenAiEmbeddingCredentials)
            credentials(tagged("OPENAI_COMPATIBLE", "{entraId: {type: 'managedIdentity'}}"));

    assertEquals(EntraIdCredentials.Type.MANAGED_IDENTITY, creds.entraId.orElseThrow().type());
  }

  @Test
  public void getCredentials_apiKeyAndEntraId_throws() {
    BsonDocument doc =
        tagged("OPENAI_COMPATIBLE", "{apiKey: 'sk-1', entraId: {type: 'managedIdentity'}}");

    assertThrows(BsonParseException.class, () -> credentials(doc));
  }

  @Test
  public void getCredentials_authHeaderNameAndEntraId_throws() {
    BsonDocument doc =
        tagged(
            "OPENAI_COMPATIBLE", "{authHeaderName: 'api-key', entraId: {type: 'managedIdentity'}}");

    assertThrows(BsonParseException.class, () -> credentials(doc));
  }

  @Test
  public void getCredentials_entraIdUnknownField_throws() {
    BsonDocument doc =
        tagged("OPENAI_COMPATIBLE", "{entraId: {type: 'managedIdentity', clientSecret: 'x'}}");

    assertThrows(BsonParseException.class, () -> credentials(doc));
  }

  @Test
  public void getCredentials_entraIdClientSecretWithoutSecretFile_throws() {
    BsonDocument doc =
        tagged(
            "OPENAI_COMPATIBLE", "{entraId: {type: 'clientSecret', tenantId: 't', clientId: 'c'}}");

    BsonParseException e = assertThrows(BsonParseException.class, () -> credentials(doc));
    assertTrue(e.getMessage(), e.getMessage().contains("clientSecretFile"));
  }

  @Test
  public void getCredentials_entraIdWorkloadIdentityWithoutTokenFile_throws() {
    BsonDocument doc =
        tagged(
            "OPENAI_COMPATIBLE",
            "{entraId: {type: 'workloadIdentity', tenantId: 't', clientId: 'c'}}");

    BsonParseException e = assertThrows(BsonParseException.class, () -> credentials(doc));
    assertTrue(e.getMessage(), e.getMessage().contains("federatedTokenFile"));
  }

  @Test
  public void getCredentials_entraIdManagedIdentityWithTenantId_throws() {
    BsonDocument doc =
        tagged("OPENAI_COMPATIBLE", "{entraId: {type: 'managedIdentity', tenantId: 't'}}");

    assertThrows(BsonParseException.class, () -> credentials(doc));
  }

  @Test
  public void getCredentials_entraIdTenantIdWithPathCharacters_throws() {
    BsonDocument doc =
        tagged(
            "OPENAI_COMPATIBLE",
            "{entraId: {type: 'clientSecret', tenantId: 'evil/../x', clientId: 'c',"
                + " clientSecretFile: '/s'}}");

    BsonParseException e = assertThrows(BsonParseException.class, () -> credentials(doc));
    assertTrue(e.getMessage(), e.getMessage().contains("tenantId"));
  }

  @Test
  public void getCredentials_entraIdUnknownType_throws() {
    BsonDocument doc = tagged("OPENAI_COMPATIBLE", "{entraId: {type: 'certificate'}}");

    assertThrows(BsonParseException.class, () -> credentials(doc));
  }

  @Test
  public void openAiCredentials_withEntraId_roundTripsSanitizesAndHashesUuid() throws Exception {
    EntraIdCredentials entraId =
        new EntraIdCredentials(
            EntraIdCredentials.Type.CLIENT_SECRET,
            Optional.of("tenant"),
            Optional.of("app-id"),
            Optional.of("/etc/mongot/entra-secret"),
            Optional.empty(),
            EntraIdCredentials.DEFAULT_SCOPE);
    OpenAiEmbeddingCredentials creds =
        new OpenAiEmbeddingCredentials(Optional.empty(), Optional.empty(), Optional.of(entraId));
    BsonDocument encoded = creds.toBson();
    encoded.put("_provider", new BsonString("OPENAI_COMPATIBLE"));

    EmbeddingCredentials decoded = credentials(encoded);
    OpenAiEmbeddingCredentials sanitized = (OpenAiEmbeddingCredentials) creds.copySanitized("xxx");
    OpenAiEmbeddingCredentials otherClient =
        new OpenAiEmbeddingCredentials(
            Optional.empty(),
            Optional.empty(),
            Optional.of(
                new EntraIdCredentials(
                    EntraIdCredentials.Type.CLIENT_SECRET,
                    Optional.of("tenant"),
                    Optional.of("other-app"),
                    Optional.of("/etc/mongot/entra-secret"),
                    Optional.empty(),
                    EntraIdCredentials.DEFAULT_SCOPE)));

    assertEquals(creds, decoded);
    assertEquals(creds.hashCode(), decoded.hashCode());
    // entraId carries no secret, so sanitizing keeps it unchanged
    assertEquals(creds.entraId, sanitized.entraId);
    assertEquals(creds.getCredentialsUuID(), decoded.getCredentialsUuID());
    assertNotEquals(creds.getCredentialsUuID(), otherClient.getCredentialsUuID());
  }

  @Test
  public void getCredentials_huggingFace() throws Exception {
    EmbeddingCredentials creds = credentials(tagged("HUGGINGFACE_INFERENCE", "{apiToken: 'hf_x'}"));
    assertEquals(new HuggingFaceEmbeddingCredentials(Optional.of("hf_x")), creds);
    assertEquals(EmbeddingProvider.HUGGINGFACE_INFERENCE, creds.getCredentialProvider());
  }

  @Test
  public void getCredentials_huggingFaceWithoutToken_parsesAsEmpty() throws Exception {
    HuggingFaceEmbeddingCredentials creds =
        (HuggingFaceEmbeddingCredentials) credentials(tagged("HUGGINGFACE_INFERENCE", "{}"));
    assertEquals(Optional.empty(), creds.apiToken);
    assertFalse(creds.hasToken());
  }

  @Test
  public void getCredentials_unsupportedProviders_throw() {
    for (String provider : new String[] {"AWS_BEDROCK", "COHERE"}) {
      assertThrows(IllegalStateException.class, () -> credentials(tagged(provider, "{}")));
    }
  }

  @Test
  public void getModelConfig_voyage() throws Exception {
    ModelConfig config = modelConfig(tagged("VOYAGE", "{outputDimensions: 1024}"));
    assertTrue(config instanceof VoyageModelConfig);
    assertEquals(1024, config.getOutputDimensions());
  }

  @Test
  public void getModelConfig_openAiCompatible() throws Exception {
    ModelConfig config = modelConfig(tagged("OPENAI_COMPATIBLE", "{outputDimensions: 768}"));
    assertTrue(config instanceof OpenAiModelConfig);
    assertEquals(768, config.getOutputDimensions());
    assertEquals(
        Optional.of(VectorAutoEmbedQuantization.FLOAT), config.getConfiguredQuantization());
  }

  @Test
  public void getModelConfig_huggingFace_allFields() throws Exception {
    ModelConfig config =
        modelConfig(
            tagged(
                "HUGGINGFACE_INFERENCE",
                "{modelId: 'BAAI/bge-small-en-v1.5', outputDimensions: 384, batchSize: 16,"
                    + " batchTokenLimit: 5000, quantization: 'float', normalize: false,"
                    + " truncate: false, queryPrefix: 'q: ', documentPrefix: 'd: '}"));
    assertEquals(
        new HuggingFaceModelConfig(
            Optional.of("BAAI/bge-small-en-v1.5"),
            Optional.of(384),
            Optional.of(16),
            Optional.of(5000),
            Optional.of(VectorAutoEmbedQuantization.FLOAT),
            Optional.of(false),
            Optional.of(false),
            Optional.of("q: "),
            Optional.of("d: ")),
        config);
    assertEquals(EmbeddingProvider.HUGGINGFACE_INFERENCE, config.getModelProvider());
  }

  @Test
  public void getModelConfig_huggingFace_defaults() throws Exception {
    HuggingFaceModelConfig config =
        (HuggingFaceModelConfig) modelConfig(tagged("HUGGINGFACE_INFERENCE", "{}"));
    assertEquals(32, config.getBatchSize());
    assertEquals(120_000, config.getBatchTokenLimit());
    assertEquals(1024, config.getOutputDimensions());
    assertEquals(Optional.empty(), config.getConfiguredOutputDimensions());
    assertEquals(
        Optional.of(VectorAutoEmbedQuantization.FLOAT), config.getConfiguredQuantization());
    assertEquals(Optional.empty(), config.getConfiguredSimilarityByQuantization());
    assertTrue(config.shouldTruncate());
    assertEquals("my-model", config.modelIdOrDefault("my-model"));
    assertEquals("", config.inputPrefixForTier(ServiceTier.QUERY));
    assertEquals("", config.inputPrefixForTier(ServiceTier.COLLECTION_SCAN));
  }

  @Test
  public void getModelConfig_huggingFace_invalidQuantization_throws() {
    assertThrows(
        BsonParseException.class,
        () -> modelConfig(tagged("HUGGINGFACE_INFERENCE", "{quantization: 'bogus'}")));
  }

  @Test
  public void getModelConfig_unsupportedProviders_throw() {
    for (String provider : new String[] {"AWS_BEDROCK", "COHERE"}) {
      assertThrows(IllegalStateException.class, () -> modelConfig(tagged(provider, "{}")));
    }
  }

  @Test
  public void getModelConfig_openAiCompatibleWithInputTypes_mapsTiers() throws Exception {
    OpenAiModelConfig config =
        (OpenAiModelConfig)
            modelConfig(
                tagged(
                    "OPENAI_COMPATIBLE",
                    "{queryInputType: 'query', documentInputType: 'document'}"));

    assertEquals(Optional.of("query"), config.inputTypeForTier(ServiceTier.QUERY));
    assertEquals(Optional.of("document"), config.inputTypeForTier(ServiceTier.CHANGE_STREAM));
    assertEquals(Optional.of("document"), config.inputTypeForTier(ServiceTier.COLLECTION_SCAN));
  }

  @Test
  public void getModelConfig_openAiCompatibleWithoutInputTypes_returnsEmpty() throws Exception {
    OpenAiModelConfig config =
        (OpenAiModelConfig) modelConfig(tagged("OPENAI_COMPATIBLE", "{outputDimensions: 768}"));

    assertEquals(Optional.empty(), config.inputTypeForTier(ServiceTier.QUERY));
    assertEquals(Optional.empty(), config.inputTypeForTier(ServiceTier.COLLECTION_SCAN));
  }

  @Test
  public void getModelConfig_openAiCompatibleBlankInputType_throws() {
    assertThrows(
        BsonParseException.class,
        () -> modelConfig(tagged("OPENAI_COMPATIBLE", "{queryInputType: ' '}")));
  }

  @Test
  public void openAiModelConfig_withInputTypes_bsonRoundTrip() throws Exception {
    OpenAiModelConfig original =
        new OpenAiModelConfig(
            Optional.of(1024),
            Optional.of(96),
            Optional.of(120_000),
            Optional.of(VectorAutoEmbedQuantization.FLOAT),
            Optional.of(true),
            Optional.empty(),
            Optional.empty(),
            Optional.of("query"),
            Optional.of("document"));
    BsonDocument encoded = original.toBson();
    encoded.put("_provider", new BsonString("OPENAI_COMPATIBLE"));

    ModelConfig decoded = modelConfig(encoded);

    assertEquals(original, decoded);
    assertEquals(original.hashCode(), decoded.hashCode());
  }

  @Test
  public void huggingFaceModelConfig_bsonRoundTrip() throws Exception {
    HuggingFaceModelConfig original =
        new HuggingFaceModelConfig(
            Optional.of("BAAI/bge-small-en-v1.5"),
            Optional.of(384),
            Optional.of(32),
            Optional.of(120_000),
            Optional.of(VectorAutoEmbedQuantization.FLOAT),
            Optional.of(true),
            Optional.of(true),
            Optional.of("query: "),
            Optional.of("passage: "));
    BsonDocument encoded = original.toBson();
    encoded.put("_provider", new BsonString("HUGGINGFACE_INFERENCE"));
    assertEquals(original, modelConfig(encoded));
    assertEquals(original.hashCode(), modelConfig(encoded).hashCode());
  }

  @Test
  public void huggingFaceModelConfig_prefixesAndModelIdHelpers() {
    HuggingFaceModelConfig config =
        new HuggingFaceModelConfig(
            Optional.of("  "),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.of(false),
            Optional.of("query: "),
            Optional.of("passage: "));
    // blank modelId falls back to the catalog name
    assertEquals("catalog-name", config.modelIdOrDefault("catalog-name"));
    assertFalse(config.shouldTruncate());
    assertEquals("query: ", config.inputPrefixForTier(ServiceTier.QUERY));
    assertEquals("passage: ", config.inputPrefixForTier(ServiceTier.CHANGE_STREAM));
    assertEquals("passage: ", config.inputPrefixForTier(ServiceTier.COLLECTION_SCAN));
  }

  @Test
  public void huggingFaceCredentials_roundTripSanitizeAndUuid() throws Exception {
    HuggingFaceEmbeddingCredentials creds =
        new HuggingFaceEmbeddingCredentials(Optional.of("hf_secret"));
    BsonDocument encoded = creds.toBson();
    encoded.put("_provider", new BsonString("HUGGINGFACE_INFERENCE"));
    assertEquals(creds, credentials(encoded));
    assertEquals(creds.hashCode(), credentials(encoded).hashCode());
    assertTrue(creds.hasToken());
    assertFalse(new HuggingFaceEmbeddingCredentials(Optional.of(" ")).hasToken());

    HuggingFaceEmbeddingCredentials sanitized =
        (HuggingFaceEmbeddingCredentials) creds.copySanitized("xxx");
    assertEquals(Optional.of("xxx"), sanitized.apiToken);
    // keyless stays keyless when sanitized
    assertEquals(
        Optional.empty(),
        ((HuggingFaceEmbeddingCredentials)
                new HuggingFaceEmbeddingCredentials(Optional.empty()).copySanitized("xxx"))
            .apiToken);

    // stable per token, different across tokens, defined when keyless
    assertEquals(
        creds.getCredentialsUuID(),
        new HuggingFaceEmbeddingCredentials(Optional.of("hf_secret")).getCredentialsUuID());
    assertFalse(
        creds
            .getCredentialsUuID()
            .equals(
                new HuggingFaceEmbeddingCredentials(Optional.of("hf_other")).getCredentialsUuID()));
    assertFalse(
        new HuggingFaceEmbeddingCredentials(Optional.empty()).getCredentialsUuID().isEmpty());
  }

  @Test
  public void fromBson_huggingFaceServiceConfig_lowercasesModelNameButKeepsModelId()
      throws Exception {
    BsonDocument doc =
        BsonDocument.parse(
            "{embeddingProvider: 'HUGGINGFACE_INFERENCE', modelName: 'BGE-Small-EN-v1.5',"
                + " config: {"
                + "  modelConfig: {_provider: 'HUGGINGFACE_INFERENCE',"
                + "    modelId: 'BAAI/bge-small-en-v1.5', outputDimensions: 384},"
                + "  errorHandlingConfig: {maxRetries: 3, initialRetryWaitMs: 10,"
                + "    maxRetryWaitMs: 10, jitter: 0.1},"
                + "  credentials: {_provider: 'HUGGINGFACE_INFERENCE', apiToken: 'hf_x'}}}");
    EmbeddingServiceConfig config =
        EmbeddingConfigFactory.fromBson(BsonDocumentParser.fromRoot(doc).build());
    assertEquals(EmbeddingProvider.HUGGINGFACE_INFERENCE, config.embeddingProvider);
    assertEquals("bge-small-en-v1.5", config.modelName);
    HuggingFaceModelConfig modelConfig =
        (HuggingFaceModelConfig) config.embeddingConfig.modelConfigBase;
    assertEquals(Optional.of("BAAI/bge-small-en-v1.5"), modelConfig.modelId);
  }
}
