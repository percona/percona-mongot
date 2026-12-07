package com.xgen.mongot.embedding.providers.configs;

import com.xgen.mongot.util.bson.FloatVector;
import com.xgen.mongot.util.bson.Vector;
import com.xgen.mongot.util.bson.parser.BsonDocumentBuilder;
import com.xgen.mongot.util.bson.parser.DocumentEncodable;
import com.xgen.mongot.util.bson.parser.Field;
import java.util.Optional;
import java.util.Set;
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

  /** Values Titan Text Embeddings V2 accepts for {@code dimensions}. */
  public static final Set<Integer> TITAN_DIMENSIONS = Set.of(256, 512, 1024);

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
