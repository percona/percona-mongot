package com.xgen.mongot.embedding.providers.config;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.xgen.mongot.embedding.providers.configs.EmbeddingConfigFactory;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.BedrockEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.BedrockModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EmbeddingProvider;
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
  public void getCredentials_bedrockStaticKeys() throws Exception {
    BedrockEmbeddingCredentials creds =
        (BedrockEmbeddingCredentials)
            credentials(
                tagged(
                    "AWS_BEDROCK",
                    "{accessKeyId: 'AKID', secretAccessKey: 'secret', sessionToken: 'token'}"));
    assertEquals(
        new BedrockEmbeddingCredentials(
            Optional.of("AKID"), Optional.of("secret"), Optional.of("token"), Optional.empty()),
        creds);
    assertEquals(EmbeddingProvider.AWS_BEDROCK, creds.getCredentialProvider());
    assertTrue(creds.hasStaticKeys());
    assertFalse(creds.hasApiKey());
    assertEquals(Optional.of("token"), creds.configuredSessionToken());
  }

  @Test
  public void getCredentials_bedrockApiKey() throws Exception {
    BedrockEmbeddingCredentials creds =
        (BedrockEmbeddingCredentials) credentials(tagged("AWS_BEDROCK", "{apiKey: 'bedrock-key'}"));
    assertTrue(creds.hasApiKey());
    assertFalse(creds.hasStaticKeys());
    assertEquals(Optional.of("bedrock-key"), creds.apiKey);
  }

  @Test
  public void getCredentials_bedrockEmpty_isDefaultChain() throws Exception {
    BedrockEmbeddingCredentials creds =
        (BedrockEmbeddingCredentials) credentials(tagged("AWS_BEDROCK", "{}"));
    assertEquals(BedrockEmbeddingCredentials.defaultChain(), creds);
    assertFalse(creds.hasStaticKeys());
    assertFalse(creds.hasApiKey());
    assertEquals(Optional.empty(), creds.configuredSessionToken());
  }

  @Test
  public void getCredentials_bedrockInconsistentFields_throw() {
    for (String json :
        new String[] {
          "{accessKeyId: 'AKID'}",
          "{secretAccessKey: 'secret'}",
          "{accessKeyId: 'AKID', secretAccessKey: '  '}",
          "{sessionToken: 'token'}",
          "{apiKey: 'bedrock-key', accessKeyId: 'AKID', secretAccessKey: 'secret'}"
        }) {
      assertThrows(
          json, BsonParseException.class, () -> credentials(tagged("AWS_BEDROCK", json)));
    }
  }

  @Test
  public void getCredentials_bedrockBlankApiKey_throwsInsteadOfUsingDefaultChain() {
    BsonParseException e =
        assertThrows(
            BsonParseException.class,
            () -> credentials(tagged("AWS_BEDROCK", "{apiKey: ''}")));

    assertThat(e).hasMessageThat().contains("apiKey is blank");
  }

  @Test
  public void getCredentials_bedrockBlankKeyPair_throwsInsteadOfUsingDefaultChain() {
    BsonParseException e =
        assertThrows(
            BsonParseException.class,
            () ->
                credentials(tagged("AWS_BEDROCK", "{accessKeyId: '', secretAccessKey: ' '}")));

    assertThat(e).hasMessageThat().contains("accessKeyId is blank");
  }

  @Test
  public void getCredentials_bedrockBlankSessionToken_throws() {
    BsonParseException e =
        assertThrows(
            BsonParseException.class,
            () ->
                credentials(
                    tagged(
                        "AWS_BEDROCK",
                        "{accessKeyId: 'AKID', secretAccessKey: 'secret', sessionToken: ''}")));

    assertThat(e).hasMessageThat().contains("sessionToken is blank");
  }

  @Test
  public void bedrockCredentials_bsonRoundTrip() throws Exception {
    BedrockEmbeddingCredentials original =
        new BedrockEmbeddingCredentials(
            Optional.of("AKID"), Optional.of("secret"), Optional.of("token"), Optional.empty());
    BsonDocument doc = original.toBson();
    doc.put("_provider", new BsonString("AWS_BEDROCK"));
    assertEquals(original, credentials(doc));
    assertEquals(original.hashCode(), credentials(doc).hashCode());
  }

  @Test
  public void bedrockCredentials_copySanitized_hidesEverySecret() {
    BedrockEmbeddingCredentials keys =
        new BedrockEmbeddingCredentials(
            Optional.of("AKID"), Optional.of("secret"), Optional.of("token"), Optional.empty());
    assertEquals(
        new BedrockEmbeddingCredentials(
            Optional.of("***"), Optional.of("***"), Optional.of("***"), Optional.empty()),
        keys.copySanitized("***"));

    BedrockEmbeddingCredentials apiKey =
        new BedrockEmbeddingCredentials(
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("bedrock-key"));
    assertEquals(
        new BedrockEmbeddingCredentials(
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("***")),
        apiKey.copySanitized("***"));
    // nothing to hide, and no placeholder invented for fields that were never set
    assertEquals(
        BedrockEmbeddingCredentials.defaultChain(),
        BedrockEmbeddingCredentials.defaultChain().copySanitized("***"));
  }

  @Test
  public void bedrockCredentials_uuidSeparatesPrincipals() {
    BedrockEmbeddingCredentials first =
        new BedrockEmbeddingCredentials(
            Optional.of("AKID1"), Optional.of("secret"), Optional.empty(), Optional.empty());
    BedrockEmbeddingCredentials sameKeyOtherSecret =
        new BedrockEmbeddingCredentials(
            Optional.of("AKID1"), Optional.of("rotated"), Optional.empty(), Optional.empty());
    BedrockEmbeddingCredentials second =
        new BedrockEmbeddingCredentials(
            Optional.of("AKID2"), Optional.of("secret"), Optional.empty(), Optional.empty());
    BedrockEmbeddingCredentials apiKey =
        new BedrockEmbeddingCredentials(
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("bedrock-key"));

    assertEquals(first.getCredentialsUuID(), sameKeyOtherSecret.getCredentialsUuID());
    assertFalse(first.getCredentialsUuID().equals(second.getCredentialsUuID()));
    assertFalse(first.getCredentialsUuID().equals(apiKey.getCredentialsUuID()));
    assertEquals(
        BedrockEmbeddingCredentials.defaultChain().getCredentialsUuID(),
        BedrockEmbeddingCredentials.defaultChain().getCredentialsUuID());
    assertFalse(
        BedrockEmbeddingCredentials.defaultChain()
            .getCredentialsUuID()
            .equals(first.getCredentialsUuID()));
  }

  @Test
  public void getCredentials_unsupportedProviders_throw() {
    assertThrows(IllegalStateException.class, () -> credentials(tagged("COHERE", "{}")));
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
  public void getModelConfig_bedrock_allFields() throws Exception {
    ModelConfig config =
        modelConfig(
            tagged(
                "AWS_BEDROCK",
                "{modelId: 'amazon.titan-embed-text-v2:0', region: 'eu-west-1',"
                    + " outputDimensions: 512, batchSize: 4, batchTokenLimit: 5000,"
                    + " quantization: 'float', normalize: false}"));
    assertEquals(
        new BedrockModelConfig(
            Optional.of("amazon.titan-embed-text-v2:0"),
            Optional.of("eu-west-1"),
            Optional.of(512),
            Optional.of(4),
            Optional.of(5000),
            Optional.of(VectorAutoEmbedQuantization.FLOAT),
            Optional.of(false)),
        config);
    assertEquals(EmbeddingProvider.AWS_BEDROCK, config.getModelProvider());
  }

  @Test
  public void getModelConfig_bedrock_defaults() throws Exception {
    BedrockModelConfig config = (BedrockModelConfig) modelConfig(tagged("AWS_BEDROCK", "{}"));
    assertEquals(8, config.getBatchSize());
    assertEquals(65_536, config.getBatchTokenLimit());
    assertEquals(1024, config.getOutputDimensions());
    // Titan's own default, so an index without numDimensions still resolves
    assertEquals(Optional.of(1024), config.getConfiguredOutputDimensions());
    assertEquals(
        Optional.of(VectorAutoEmbedQuantization.FLOAT), config.getConfiguredQuantization());
    assertEquals(Optional.empty(), config.getConfiguredSimilarityByQuantization());
    assertEquals(Optional.empty(), config.configuredRegion());
    assertEquals("titan-embed-text-v2", config.modelIdOrDefault("titan-embed-text-v2"));
  }

  @Test
  public void getModelConfig_bedrock_blankRegionAndModelId_treatedAsUnset() throws Exception {
    BedrockModelConfig config =
        (BedrockModelConfig) modelConfig(tagged("AWS_BEDROCK", "{modelId: ' ', region: '  '}"));
    assertEquals(Optional.empty(), config.configuredRegion());
    assertEquals("catalog-name", config.modelIdOrDefault("catalog-name"));
  }

  @Test
  public void getModelConfig_bedrock_regionNames() throws Exception {
    for (String region :
        new String[] {"us-east-1", "eu-central-2", "ap-southeast-4", "us-gov-west-1"}) {
      assertEquals(
          Optional.of(region),
          ((BedrockModelConfig) modelConfig(tagged("AWS_BEDROCK", "{region: '" + region + "'}")))
              .configuredRegion());
    }
  }

  @Test
  public void getModelConfig_bedrock_notARegionName_throws() {
    // the region ends up in the request host, so anything else is rejected up front
    for (String region :
        new String[] {"US-EAST-1", "us-east-1;evil", "evil.com/x", "us_east_1", "useast1"}) {
      assertThrows(
          "region " + region,
          BsonParseException.class,
          () -> modelConfig(tagged("AWS_BEDROCK", "{region: '" + region + "'}")));
    }
  }

  @Test
  public void getModelConfig_bedrock_invalidQuantization_throws() {
    assertThrows(
        BsonParseException.class,
        () -> modelConfig(tagged("AWS_BEDROCK", "{quantization: 'bogus'}")));
  }

  @Test
  public void getModelConfig_bedrock_nonFloatQuantization_throws() throws Exception {
    // it would be the default of every index on the model, and each of those would be rejected
    for (String quantization : new String[] {"scalar", "binary", "binaryNoRescore"}) {
      assertThrows(
          "quantization " + quantization,
          BsonParseException.class,
          () -> modelConfig(tagged("AWS_BEDROCK", "{quantization: '" + quantization + "'}")));
    }
    assertEquals(
        Optional.of(VectorAutoEmbedQuantization.FLOAT),
        ((BedrockModelConfig) modelConfig(tagged("AWS_BEDROCK", "{quantization: 'float'}")))
            .getConfiguredQuantization());
  }

  @Test
  public void getModelConfig_bedrock_unsupportedDimensions_throws() {
    for (int dimensions : new int[] {0, 384, 768, 1536}) {
      assertThrows(
          "outputDimensions " + dimensions,
          BsonParseException.class,
          () -> modelConfig(tagged("AWS_BEDROCK", "{outputDimensions: " + dimensions + "}")));
    }
  }

  @Test
  public void getModelConfig_bedrock_nonPositiveBatchSize_throws() {
    for (int batchSize : new int[] {0, -1}) {
      assertThrows(
          "batchSize " + batchSize,
          BsonParseException.class,
          () -> modelConfig(tagged("AWS_BEDROCK", "{batchSize: " + batchSize + "}")));
    }
  }

  @Test
  public void getModelConfig_bedrock_nonPositiveBatchTokenLimit_throws() {
    for (int limit : new int[] {0, -1}) {
      assertThrows(
          "batchTokenLimit " + limit,
          BsonParseException.class,
          () -> modelConfig(tagged("AWS_BEDROCK", "{batchTokenLimit: " + limit + "}")));
    }
  }

  @Test
  public void getModelConfig_bedrock_modelIdTrimmed() throws Exception {
    BedrockModelConfig config =
        (BedrockModelConfig)
            modelConfig(tagged("AWS_BEDROCK", "{modelId: ' amazon.titan-embed-text-v2:0 '}"));
    assertEquals("amazon.titan-embed-text-v2:0", config.modelIdOrDefault("catalog-name"));
  }

  @Test
  public void bedrockModelConfig_bsonRoundTrip() throws Exception {
    BedrockModelConfig original =
        new BedrockModelConfig(
            Optional.of("amazon.titan-embed-text-v2:0"),
            Optional.of("us-east-1"),
            Optional.of(256),
            Optional.of(8),
            Optional.of(65_536),
            Optional.of(VectorAutoEmbedQuantization.FLOAT),
            Optional.of(true));
    BsonDocument doc = original.toBson();
    doc.put("_provider", new BsonString("AWS_BEDROCK"));
    assertEquals(original, modelConfig(doc));
    assertEquals(original.hashCode(), modelConfig(doc).hashCode());
  }

  @Test
  public void getModelConfig_unsupportedProviders_throw() {
    assertThrows(IllegalStateException.class, () -> modelConfig(tagged("COHERE", "{}")));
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
