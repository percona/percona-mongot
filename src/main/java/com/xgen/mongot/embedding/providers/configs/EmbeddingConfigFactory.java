package com.xgen.mongot.embedding.providers.configs;

import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.BedrockEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.BedrockModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.EmbeddingProvider;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.HuggingFaceEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.HuggingFaceModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.OpenAiEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.OpenAiModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.VoyageEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.VoyageModelConfig;
import com.xgen.mongot.util.bson.parser.BsonParseException;
import com.xgen.mongot.util.bson.parser.DocumentParser;
import com.xgen.mongot.util.bson.parser.Field;
import java.util.Optional;

public class EmbeddingConfigFactory {
  private static class Fields {
    public static final Field.Required<String> EMBEDDING_PROVIDER =
        Field.builder("embeddingProvider").stringField().mustNotBeEmpty().required();
    public static final Field.Required<String> MODEL_NAME =
        Field.builder("modelName").stringField().mustNotBeEmpty().required();
    public static final Field.Required<EmbeddingServiceConfig.EmbeddingConfig> CONFIG =
        Field.builder("config")
            .classField(EmbeddingServiceConfig.EmbeddingConfig::fromBson)
            .allowUnknownFields()
            .required();
    public static final Field.Optional<Integer> RPS_PER_PROVIDER =
        Field.builder("rpsPerProvider").intField().mustBePositive().optional().noDefault();
    public static final Field.Required<String> PROVIDER =
        Field.builder("_provider").stringField().mustNotBeEmpty().required();
  }

  public static EmbeddingServiceConfig fromBson(DocumentParser parser) throws BsonParseException {
    EmbeddingProvider provider =
        EmbeddingProvider.valueOf(parser.getField(Fields.EMBEDDING_PROVIDER).unwrap());
    String model = parser.getField(Fields.MODEL_NAME).unwrap().toLowerCase();
    EmbeddingServiceConfig.EmbeddingConfig config = parser.getField(Fields.CONFIG).unwrap();
    Optional<Integer> rpsPerProvider = parser.getField(Fields.RPS_PER_PROVIDER).unwrap();
    // TODO(CLOUDP-373068): Parse compatibility params from ConfCall.
    return new EmbeddingServiceConfig(provider, model, rpsPerProvider, config);
  }

  public static EmbeddingServiceConfig.EmbeddingCredentials getCredentials(DocumentParser parser)
      throws BsonParseException {
    EmbeddingProvider provider =
        EmbeddingProvider.valueOf(parser.getField(Fields.PROVIDER).unwrap());
    return switch (provider) {
      case VOYAGE -> VoyageEmbeddingCredentials.fromBson(parser);
      case OPENAI_COMPATIBLE -> OpenAiEmbeddingCredentials.fromBson(parser);
      case HUGGINGFACE_INFERENCE -> HuggingFaceEmbeddingCredentials.fromBson(parser);
      case AWS_BEDROCK -> BedrockEmbeddingCredentials.fromBson(parser);
      case COHERE -> throw new IllegalStateException("Unsupported provider: " + provider);
    };
  }

  public static EmbeddingServiceConfig.ModelConfig getModelConfig(DocumentParser parser)
      throws BsonParseException {
    EmbeddingProvider provider =
        EmbeddingProvider.valueOf(parser.getField(Fields.PROVIDER).unwrap());
    return switch (provider) {
      case VOYAGE -> VoyageModelConfig.fromBson(parser);
      case OPENAI_COMPATIBLE -> OpenAiModelConfig.fromBson(parser);
      case HUGGINGFACE_INFERENCE -> HuggingFaceModelConfig.fromBson(parser);
      case AWS_BEDROCK -> BedrockModelConfig.fromBson(parser);
      case COHERE -> throw new IllegalStateException("Unsupported provider: " + provider);
    };
  }
}
