package com.xgen.mongot.embedding.providers.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.HuggingFaceEmbeddingCredentials;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.OpenAiEmbeddingCredentials;
import com.xgen.mongot.util.bson.parser.BsonDocumentParser;
import com.xgen.mongot.util.bson.parser.BsonParseException;
import com.xgen.testing.TestUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import org.bson.BsonDocument;
import org.junit.Test;

/** apiKeyFile / apiTokenFile let the catalog reference secrets kept outside it. */
public class CredentialsFileTest {

  private static Path secretFile(String content) throws Exception {
    Path file = TestUtils.getTempFolderPath().resolve("secret");
    Files.writeString(file, content + "\n");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    return file;
  }

  private static OpenAiEmbeddingCredentials openAi(String json) throws BsonParseException {
    try (var parser = BsonDocumentParser.fromRoot(BsonDocument.parse(json)).build()) {
      return OpenAiEmbeddingCredentials.fromBson(parser);
    }
  }

  private static HuggingFaceEmbeddingCredentials huggingFace(String json)
      throws BsonParseException {
    try (var parser = BsonDocumentParser.fromRoot(BsonDocument.parse(json)).build()) {
      return HuggingFaceEmbeddingCredentials.fromBson(parser);
    }
  }

  @Test
  public void apiKeyFileIsReadAndTrimmed() throws Exception {
    Path file = secretFile("sk-from-file");
    assertEquals(Optional.of("sk-from-file"), openAi("{apiKeyFile: '" + file + "'}").apiKey);
  }

  @Test
  public void apiTokenFileIsReadAndTrimmed() throws Exception {
    Path file = secretFile("hf_from_file");
    assertEquals(
        Optional.of("hf_from_file"), huggingFace("{apiTokenFile: '" + file + "'}").apiToken);
  }

  @Test
  public void inlineKeyStillWorks() throws Exception {
    assertEquals(Optional.of("sk-inline"), openAi("{apiKey: 'sk-inline'}").apiKey);
  }

  @Test
  public void inlineAndFileTogetherIsRejected() throws Exception {
    Path file = secretFile("sk-from-file");
    assertThrows(
        BsonParseException.class, () -> openAi("{apiKey: 'x', apiKeyFile: '" + file + "'}"));
    assertThrows(
        BsonParseException.class,
        () -> huggingFace("{apiToken: 'x', apiTokenFile: '" + file + "'}"));
  }

  @Test
  public void missingFileIsRejected() {
    assertThrows(BsonParseException.class, () -> openAi("{apiKeyFile: '/nonexistent/mongot-key'}"));
  }

  @Test
  public void emptyFileIsRejected() throws Exception {
    Path file = secretFile("  ");
    assertThrows(BsonParseException.class, () -> huggingFace("{apiTokenFile: '" + file + "'}"));
  }

  @Test
  public void worldReadableFileIsRejected() throws Exception {
    Path file = secretFile("sk-from-file");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    assertThrows(BsonParseException.class, () -> openAi("{apiKeyFile: '" + file + "'}"));
  }
}
