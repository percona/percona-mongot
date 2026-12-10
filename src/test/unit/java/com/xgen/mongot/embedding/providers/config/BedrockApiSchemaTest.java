package com.xgen.mongot.embedding.providers.config;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.xgen.mongot.embedding.providers.configs.BedrockApiSchema;
import com.xgen.mongot.embedding.providers.configs.BedrockApiSchema.MalformedResponseException;
import com.xgen.mongot.embedding.providers.configs.BedrockApiSchema.TitanEmbedRequest;
import com.xgen.mongot.embedding.providers.configs.BedrockApiSchema.TitanEmbedResponse;
import com.xgen.mongot.util.bson.FloatVector;
import java.util.Optional;
import org.bson.BsonDocument;
import org.junit.Test;

public class BedrockApiSchemaTest {

  @Test
  public void namesOtherModel_titanV2InAnyFormPasses() {
    for (String id :
        new String[] {
          "amazon.titan-embed-text-v2:0",
          "us.amazon.titan-embed-text-v2:0",
          "arn:aws:bedrock:us-east-1::foundation-model/amazon.titan-embed-text-v2:0",
          // the catalog model name, used when modelId is unset
          "titan-embed-text-v2",
        }) {
      assertFalse(id, BedrockApiSchema.namesOtherModel(id));
    }
  }

  @Test
  public void namesOtherModel_opaqueIdsPass() {
    for (String id :
        new String[] {
          "arn:aws:bedrock:us-east-1:123456789012:provisioned-model/abc123xyz",
          "arn:aws:bedrock:us-east-1:123456789012:application-inference-profile/a1b2c3d4",
          "my-embedder",
        }) {
      assertFalse(id, BedrockApiSchema.namesOtherModel(id));
    }
  }

  @Test
  public void namesOtherModel_otherFoundationModels() {
    for (String id :
        new String[] {
          "amazon.titan-embed-text-v1",
          "amazon.titan-embed-g1-text-02",
          "cohere.embed-english-v3",
          "us.cohere.embed-v4:0",
          "amazon.nova-2-multimodal-embeddings-v1:0",
          "arn:aws:bedrock:us-east-1::foundation-model/amazon.titan-embed-text-v1",
        }) {
      assertTrue(id, BedrockApiSchema.namesOtherModel(id));
    }
  }

  @Test
  public void isRegionName() {
    for (String region :
        new String[] {"us-east-1", "eu-west-3", "ap-southeast-2", "us-gov-west-1", "cn-north-1"}) {
      assertTrue(region, BedrockApiSchema.isRegionName(region));
    }
    for (String region :
        new String[] {
          "", "us-east", "US-EAST-1", "us-east-1.evil.com", "evil.com/x", "us-east-1 ",
          "us-east-123"
        }) {
      assertFalse(region, BedrockApiSchema.isRegionName(region));
    }
  }

  @Test
  public void isRegionName_longerFirstPart_matches() {
    assertTrue(BedrockApiSchema.isRegionName("eusc-de-east-1"));
  }

  @Test
  public void isRegionName_firstPartOverFourLetters_doesNotMatch() {
    assertFalse(BedrockApiSchema.isRegionName("evilx-de-east-1"));
  }

  @Test
  public void request_allFields() {
    BsonDocument body =
        BsonDocument.parse(
            new TitanEmbedRequest("hello", Optional.of(512), Optional.of(false))
                .toBson()
                .toJson());
    assertEquals(
        BsonDocument.parse("{inputText: 'hello', dimensions: 512, normalize: false}"), body);
  }

  @Test
  public void request_optionalFieldsOmittedWhenUnset() {
    BsonDocument body =
        new TitanEmbedRequest("hello", Optional.empty(), Optional.empty()).toBson();
    assertEquals(BsonDocument.parse("{inputText: 'hello'}"), body);
  }

  @Test
  public void request_jsonEscapesQuotesAndNewlines() {
    String text = "line one\n\"quoted\" \\ back";
    BsonDocument body =
        BsonDocument.parse(
            new TitanEmbedRequest(text, Optional.empty(), Optional.empty()).toBson().toJson());
    assertEquals(text, body.getString("inputText").getValue());
  }

  @Test
  public void response_decodesEmbeddingAndTokenCount() throws Exception {
    TitanEmbedResponse response =
        BedrockApiSchema.decodeTitanResponse(
            "{\"embedding\": [0.5, -1, 2.25], \"inputTextTokenCount\": 7,"
                + " \"embeddingsByType\": {\"float\": [0.5, -1, 2.25]}}");
    assertArrayEquals(
        new float[] {0.5f, -1f, 2.25f},
        ((FloatVector) response.embedding()).getFloatVector(),
        1e-6f);
    assertEquals(Optional.of(7), response.inputTextTokenCount());
  }

  @Test
  public void response_tokenCountOptional() throws Exception {
    TitanEmbedResponse response = BedrockApiSchema.decodeTitanResponse("{\"embedding\": [1]}");
    assertEquals(Optional.empty(), response.inputTextTokenCount());
    assertEquals(1, response.embedding().numDimensions());
  }

  @Test
  public void response_malformedBodies_throw() {
    for (String body :
        new String[] {
          "<html>502 Bad Gateway</html>",
          "",
          "[[0.1, 0.2]]",
          "{\"message\": \"no embedding here\"}",
          "{\"embedding\": \"not-an-array\"}",
          "{\"embedding\": []}",
          "{\"embedding\": [0.1, \"x\"]}"
        }) {
      assertThrows(
          body,
          MalformedResponseException.class,
          () -> BedrockApiSchema.decodeTitanResponse(body));
    }
  }

  @Test
  public void response_parseErrorDoesNotQuoteTheBody() {
    MalformedResponseException e =
        assertThrows(
            MalformedResponseException.class,
            () -> BedrockApiSchema.decodeTitanResponse("secret-looking-text"));
    assertFalse(String.valueOf(e.getMessage()).contains("secret-looking-text"));
  }
}
