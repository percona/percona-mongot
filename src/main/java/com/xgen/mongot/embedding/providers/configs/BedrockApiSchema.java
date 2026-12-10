package com.xgen.mongot.embedding.providers.configs;

import com.xgen.mongot.util.bson.FloatVector;
import com.xgen.mongot.util.bson.Vector;
import com.xgen.mongot.util.bson.parser.BsonDocumentBuilder;
import com.xgen.mongot.util.bson.parser.DocumentEncodable;
import com.xgen.mongot.util.bson.parser.Field;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.bson.BSONException;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.json.JsonParseException;

/**
 * Wire schema for Amazon Titan Text Embeddings V2 behind Bedrock's {@code InvokeModel} ({@code POST
 * /model/{modelId}/invoke}).
 *
 * <p>Request: {@code {"inputText": "...", "dimensions": 1024, "normalize": true}}, one text per
 * call. Response: {@code {"embedding": [float, ...], "inputTextTokenCount": N}}. Bedrock has no
 * common embedding shape, so other model families (Cohere Embed, Nova) need their own schema.
 */
public class BedrockApiSchema {

  /** Values Titan Text Embeddings V2 accepts for {@code dimensions}, ascending. */
  public static final List<Integer> TITAN_DIMENSIONS = List.of(256, 512, 1024);

  /** What Titan produces when {@code dimensions} isn't sent. */
  public static final int TITAN_DEFAULT_DIMENSIONS = 1024;

  // Titan's per-text limits, both apply:
  // https://docs.aws.amazon.com/bedrock/latest/userguide/titan-embedding-models.html
  public static final int TITAN_MAX_INPUT_CHARACTERS = 50_000;
  public static final int TITAN_MAX_INPUT_TOKENS = 8_192;

  // us-east-1, us-gov-west-1, cn-north-1, ap-southeast-2, eusc-de-east-1 (European Sovereign
  // Cloud), ...
  private static final Pattern REGION_NAME = Pattern.compile("[a-z]{2,4}(-[a-z]+)+-[0-9]{1,2}");

  /** Whether {@code region} looks like an AWS region name. It ends up in the endpoint host. */
  public static boolean isRegionName(String region) {
    return REGION_NAME.matcher(region).matches();
  }

  // provider.model[:version], optionally behind an inference profile prefix such as "us."
  private static final Pattern FOUNDATION_MODEL_ID =
      Pattern.compile("([a-z]+\\.)?[a-z0-9]+\\.[a-z0-9-]+(:.*)?");

  /**
   * Whether {@code modelId} names a Bedrock model other than Titan Text Embeddings V2, e.g. {@code
   * amazon.titan-embed-text-v1} or {@code cohere.embed-english-v3}. Those take a different request
   * body. Ids that don't name a model (provisioned throughput or application inference profile
   * ARNs) pass and Bedrock decides.
   */
  public static boolean namesOtherModel(String modelId) {
    String id = modelId.substring(modelId.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    return !id.contains("titan-embed-text-v2") && FOUNDATION_MODEL_ID.matcher(id).matches();
  }

  public static class TitanEmbedRequest implements DocumentEncodable {
    public static class Fields {
      static final Field.Required<String> INPUT_TEXT =
          Field.builder("inputText").stringField().required();
      static final Field.Optional<Integer> DIMENSIONS =
          Field.builder("dimensions").intField().optional().noDefault();
      static final Field.Optional<Boolean> NORMALIZE =
          Field.builder("normalize").booleanField().optional().noDefault();
    }

    public final String inputText;
    public final Optional<Integer> dimensions;
    public final Optional<Boolean> normalize;

    public TitanEmbedRequest(
        String inputText, Optional<Integer> dimensions, Optional<Boolean> normalize) {
      this.inputText = inputText;
      this.dimensions = dimensions;
      this.normalize = normalize;
    }

    @Override
    public BsonDocument toBson() {
      return BsonDocumentBuilder.builder()
          .field(Fields.INPUT_TEXT, this.inputText)
          .field(Fields.DIMENSIONS, this.dimensions)
          .field(Fields.NORMALIZE, this.normalize)
          .build();
    }
  }

  /** One embedding plus the token count Bedrock billed for it, when reported. */
  public record TitanEmbedResponse(Vector embedding, Optional<Integer> inputTextTokenCount) {}

  /** The response body doesn't have the expected {@code {"embedding": [float, ...]}} shape. */
  public static class MalformedResponseException extends Exception {
    MalformedResponseException(String message) {
      super(message);
    }
  }

  /** Decode a Titan {@code InvokeModel} response body. */
  public static TitanEmbedResponse decodeTitanResponse(String body)
      throws MalformedResponseException {
    BsonDocument document;
    try {
      document = BsonDocument.parse(body);
    } catch (JsonParseException | BSONException e) {
      // not JSON (e.g. an HTML error page from a proxy) or not an object; the parser message quotes
      // response text, so it is left out
      throw new MalformedResponseException("Embedding response is not a JSON object");
    }
    BsonValue embedding = document.get("embedding");
    if (embedding == null || !embedding.isArray()) {
      throw new MalformedResponseException("Embedding response has no 'embedding' array");
    }
    BsonArray values = embedding.asArray();
    if (values.isEmpty()) {
      throw new MalformedResponseException("Embedding response has an empty 'embedding' array");
    }
    float[] floats = new float[values.size()];
    for (int i = 0; i < values.size(); i++) {
      BsonValue value = values.get(i);
      if (!value.isNumber()) {
        throw new MalformedResponseException(
            "Embedding response has a non-numeric value at " + i);
      }
      floats[i] = (float) value.asNumber().doubleValue();
    }
    BsonValue tokenCount = document.get("inputTextTokenCount");
    return new TitanEmbedResponse(
        Vector.fromFloats(floats, FloatVector.OriginalType.NATIVE),
        tokenCount != null && tokenCount.isNumber()
            ? Optional.of(tokenCount.asNumber().intValue())
            : Optional.empty());
  }
}
