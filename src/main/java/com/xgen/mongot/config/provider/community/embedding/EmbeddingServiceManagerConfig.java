package com.xgen.mongot.config.provider.community.embedding;

import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig.VoyageEmbeddingCredentials;
import com.xgen.mongot.util.SecretsParser;
import com.xgen.mongot.util.bson.YamlCodec;
import com.xgen.mongot.util.bson.parser.BsonDocumentBuilder;
import com.xgen.mongot.util.bson.parser.BsonDocumentParser;
import com.xgen.mongot.util.bson.parser.BsonParseException;
import com.xgen.mongot.util.bson.parser.DocumentEncodable;
import com.xgen.mongot.util.bson.parser.DocumentParser;
import com.xgen.mongot.util.bson.parser.Field;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.bson.BsonBoolean;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Configuration for embedding service manager in community edition. */
public record EmbeddingServiceManagerConfig(List<EmbeddingServiceConfig> configs)
    implements DocumentEncodable {

  private static final Logger LOG = LoggerFactory.getLogger(EmbeddingServiceManagerConfig.class);
  private static final String CONFIG_RESOURCE = "config/community/embedding-service-configs.yml";

  // path to the on-disk catalog; the launcher points this at the file shipped next to the JAR,
  // which operators can edit and restart to pick up
  static final String MODEL_CONFIG_FILE_PROPERTY = "mongot.embeddingModelConfigFile";

  /** Simple holder for Voyage API credentials. */
  public record VoyageCredentials(
      VoyageEmbeddingCredentials queryCredentials,
      VoyageEmbeddingCredentials indexingCredentials) {}

  private static class Fields {
    public static final Field.Required<List<BsonDocument>> CONFIGS =
        Field.builder("configs").documentField().asList().required();
  }

  /**
   * Loads embedding configuration from the bundled classpath resource (no external override).
   *
   * @param credentials the optional Voyage API credentials (query and indexing keys)
   * @return optional embedding service manager configuration, empty only when the catalog is
   *     missing or fails to parse
   * @see #loadEmbeddingServiceConfig(Optional, Optional)
   */
  public static Optional<EmbeddingServiceManagerConfig> loadEmbeddingServiceConfig(
      Optional<VoyageCredentials> credentials) {
    return loadEmbeddingServiceConfig(credentials, Optional.empty());
  }

  /**
   * Load the embedding config, resolving the catalog in order:
   *
   * <ol>
   *   <li>{@code modelConfigFileOverride} ({@code embedding.modelConfigFile}), if present;
   *   <li>the {@value #MODEL_CONFIG_FILE_PROPERTY} system property (file shipped next to the JAR);
   *   <li>the catalog bundled in the JAR.
   * </ol>
   *
   * <p>An <em>explicit</em> {@code modelConfigFile} that is missing, unreadable, or malformed fails
   * closed (empty result) so mongot does not silently fall back to the bundled catalog and route
   * embeddings to the wrong endpoints under familiar model names. The launcher system-property path
   * still soft-falls back to the bundled resource when that shipped file is missing or bad.
   *
   * <p>Without Voyage credentials, {@code VOYAGE} entries are dropped while keyless providers
   * ({@code OPENAI_COMPATIBLE}) still load. {@code HUGGINGFACE_INFERENCE} entries without an
   * {@code apiToken} (and without a custom {@code providerEndpoint}) are dropped too.
   *
   * @param credentials optional Voyage API credentials (query and indexing keys)
   * @param modelConfigFileOverride explicit on-disk catalog path from the community config
   * @return empty when the chosen catalog cannot be loaded (or, for an explicit override, when it
   *     is missing/unreadable/malformed)
   */
  public static Optional<EmbeddingServiceManagerConfig> loadEmbeddingServiceConfig(
      Optional<VoyageCredentials> credentials, Optional<Path> modelConfigFileOverride) {

    if (modelConfigFileOverride.isPresent()) {
      return loadExplicitCatalog(modelConfigFileOverride.get(), credentials);
    }

    Optional<Path> systemPropertyPath = catalogPathFromSystemProperty();
    if (systemPropertyPath.isPresent()) {
      return loadSystemPropertyCatalog(systemPropertyPath.get(), credentials);
    }

    return loadFromResource(credentials);
  }

  /**
   * Load an operator-chosen {@code embedding.modelConfigFile}. Missing/unreadable/malformed → empty
   * (no bundled fallback).
   */
  private static Optional<EmbeddingServiceManagerConfig> loadExplicitCatalog(
      Path path, Optional<VoyageCredentials> credentials) {
    if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
      LOG.error(
          "Explicit embedding.modelConfigFile '{}' is missing or not readable; not falling back "
              + "to the bundled catalog (auto-embedding will be inactive).",
          path);
      return Optional.empty();
    }
    return loadFromFile(path, credentials, /* failClosed= */ true);
  }

  /**
   * Load the launcher-shipped catalog from {@value #MODEL_CONFIG_FILE_PROPERTY}. Soft-falls back to
   * the bundled resource when the file is missing, unreadable, or malformed.
   */
  private static Optional<EmbeddingServiceManagerConfig> loadSystemPropertyCatalog(
      Path path, Optional<VoyageCredentials> credentials) {
    if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
      LOG.warn(
          "Embedding model catalog '{}' from {} is missing or not readable; falling back to the "
              + "bundled catalog.",
          path,
          MODEL_CONFIG_FILE_PROPERTY);
      return loadFromResource(credentials);
    }
    return loadFromFile(path, credentials, /* failClosed= */ false);
  }

  private static Optional<Path> catalogPathFromSystemProperty() {
    String property = System.getProperty(MODEL_CONFIG_FILE_PROPERTY);
    if (property == null || property.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(Path.of(property.trim()));
  }

  /**
   * Read and parse an on-disk embedding catalog YAML file.
   *
   * @param failClosed when true (explicit override), return empty on load/parse failure; when false
   *     (launcher system property), fall back to the bundled catalog
   */
  private static Optional<EmbeddingServiceManagerConfig> loadFromFile(
      Path path, Optional<VoyageCredentials> credentials, boolean failClosed) {
    try {
      LOG.atInfo()
          .addKeyValue("modelConfigFile", path.toString())
          .log("Reading embedding configuration from on-disk catalog");
      String yaml = Files.readString(path, StandardCharsets.UTF_8);
      return Optional.of(fromBson(YamlCodec.fromYaml(yaml), credentials));
    } catch (Exception e) {
      // catch broadly: the file is operator-editable, and SnakeYAML throws unchecked
      // YAMLException on bad YAML on top of the declared IOException/BsonParseException.
      if (failClosed) {
        LOG.error(
            "Failed to load embedding configuration from explicit modelConfigFile {}; not falling "
                + "back to the bundled catalog (auto-embedding will be inactive).",
            path,
            e);
        return Optional.empty();
      }
      LOG.error(
          "Failed to load embedding configuration from on-disk catalog {}; falling back to the "
              + "bundled catalog.",
          path,
          e);
      return loadFromResource(credentials);
    }
  }

  private static Optional<EmbeddingServiceManagerConfig> loadFromResource(
      Optional<VoyageCredentials> credentials) {
    try (InputStream resourceStream =
        EmbeddingServiceManagerConfig.class.getClassLoader().getResourceAsStream(CONFIG_RESOURCE)) {

      // Shouldn't ever happen since resources are built with this resource
      if (resourceStream == null) {
        LOG.info(
            "No embedding configuration found at {}. Auto-embedding functionality will be disabled",
            CONFIG_RESOURCE);
        return Optional.empty();
      }

      LOG.atInfo()
          .addKeyValue("resourcePath", CONFIG_RESOURCE)
          .log("Reading embedding configuration from internal resource");

      // YAML → BSON
      BsonDocument bson =
          YamlCodec.fromYaml(new String(resourceStream.readAllBytes(), StandardCharsets.UTF_8));
      // BSON → EmbeddingServiceManagerConfig with injected credentials
      return Optional.of(fromBson(bson, credentials));
    } catch (IOException e) {
      LOG.error("Failed to read embedding configuration resource", e);
      return Optional.empty();
    } catch (BsonParseException e) {
      LOG.error("Failed to parse embedding configuration", e);
      return Optional.empty();
    }
  }

  /**
   * Helper method to parse BSON document (follows CommunityConfig pattern).
   *
   * @param document the BSON document
   * @param credentials the optional Voyage credentials to inject
   * @return the embedding service manager configuration
   * @throws BsonParseException if parsing fails
   */
  private static EmbeddingServiceManagerConfig fromBson(
      BsonDocument document, Optional<VoyageCredentials> credentials) throws BsonParseException {
    try (var parser = BsonDocumentParser.fromRoot(document).build()) {
      return fromBson(parser, credentials);
    }
  }

  /**
   * Parses embedding configuration from BSON and injects provided credentials.
   *
   * <p>No validation is performed since the internal YAML file is MongoDB-controlled and trusted.
   * {@code VOYAGE} entries are skipped when no Voyage credentials are available, since the Voyage
   * client cannot authenticate without an API key.
   *
   * @param parser the document parser
   * @param credentials the optional Voyage credentials to inject
   * @return the embedding service manager configuration
   * @throws BsonParseException if parsing fails
   */
  private static EmbeddingServiceManagerConfig fromBson(
      DocumentParser parser, Optional<VoyageCredentials> credentials) throws BsonParseException {

    List<BsonDocument> configDocs = parser.getField(Fields.CONFIGS).unwrap();

    List<EmbeddingServiceConfig> serviceConfigs = new ArrayList<>();
    for (BsonDocument configDoc : configDocs) {
      String provider = providerOf(configDoc);
      if ("VOYAGE".equals(provider) && credentials.isEmpty()) {
        LOG.warn(
            "Skipping Voyage embedding model '{}': no Voyage API credentials configured "
                + "(set queryKeyFile and indexingKeyFile to enable Voyage models).",
            modelNameOf(configDoc));
        continue;
      }
      Optional<String> secretFileProblem = secretFileProblem(configDoc);
      if (secretFileProblem.isPresent()) {
        LOG.warn(
            "Skipping embedding model '{}': {}", modelNameOf(configDoc), secretFileProblem.get());
        continue;
      }
      if ("HUGGINGFACE_INFERENCE".equals(provider) && !hasHuggingFaceTokenOrEndpoint(configDoc)) {
        LOG.warn(
            "Skipping Hugging Face embedding model '{}': no credentials.apiToken or"
                + " credentials.apiTokenFile configured for every workload (the hosted Inference"
                + " API requires a Hugging Face access token on query, collectionScan and"
                + " changeStream traffic; set providerEndpoint instead for a keyless self-hosted"
                + " TEI server).",
            modelNameOf(configDoc));
        continue;
      }

      // Inject credentials into each config
      injectCredentials(configDoc, credentials);

      // Parse the modified document
      try (DocumentParser configParser = BsonDocumentParser.fromRoot(configDoc).build()) {
        serviceConfigs.add(EmbeddingServiceConfig.fromBson(configParser));
      } catch (BsonParseException e) {
        // each entry is parsed from its own root, so the path alone doesn't say which model
        throw new BsonParseException(
            String.format("embedding model '%s': %s", modelNameOf(configDoc), e.getMessage()),
            Optional.empty(),
            e);
      }
    }

    return new EmbeddingServiceManagerConfig(serviceConfigs);
  }

  private static String providerOf(BsonDocument configDoc) {
    return configDoc.containsKey("embeddingProvider")
            && configDoc.get("embeddingProvider").isString()
        ? configDoc.getString("embeddingProvider").getValue()
        : "VOYAGE";
  }

  /**
   * The hosted router needs a token on every workload (query/collectionScan/changeStream). A
   * workload's {@code credentials} override replaces the base credentials entirely, so each
   * workload's effective credentials are its override if present, otherwise the base. A custom
   * {@code providerEndpoint} (e.g. self-hosted TEI) may legitimately run keyless.
   */
  private static boolean hasHuggingFaceTokenOrEndpoint(BsonDocument configDoc) {
    if (!configDoc.containsKey("config") || !configDoc.get("config").isDocument()) {
      // let the parser report the missing/invalid config
      return true;
    }
    BsonDocument configField = configDoc.getDocument("config");
    if (isNonBlankString(configField, "providerEndpoint")) {
      return true;
    }
    return Stream.of("query", "collectionScan", "changeStream")
        .allMatch(
            workload ->
                hasApiToken(
                    configField.get(workload) instanceof BsonDocument override
                            && override.containsKey("credentials")
                        ? override
                        : configField));
  }

  private static boolean hasApiToken(BsonDocument doc) {
    return doc.get("credentials") instanceof BsonDocument credentials
        && (isNonBlankString(credentials, "apiToken")
            || isNonBlankString(credentials, "apiTokenFile"));
  }

  /**
   * The first unusable secret file in the entry: missing, too permissive, or empty. Checked before
   * parsing so a bad secret file skips only its model, like a missing Voyage key file, instead of
   * failing the whole catalog. Searches the whole entry, so base, workload and tenant credentials
   * are all covered. Only the provider's own field counts ({@code apiKeyFile} for
   * OPENAI_COMPATIBLE, {@code apiTokenFile} for HUGGINGFACE_INFERENCE); the parser ignores the
   * other.
   */
  private static Optional<String> secretFileProblem(BsonDocument configDoc) {
    Optional<String> fileKey =
        switch (providerOf(configDoc)) {
          case "OPENAI_COMPATIBLE" -> Optional.of("apiKeyFile");
          case "HUGGINGFACE_INFERENCE" -> Optional.of("apiTokenFile");
          default -> Optional.empty();
        };
    if (fileKey.isEmpty() || !(configDoc.get("config") instanceof BsonDocument configField)) {
      return Optional.empty();
    }
    return stringsUnderKey(configField, fileKey.get())
        .map(EmbeddingServiceManagerConfig::unreadableSecret)
        .flatMap(Optional::stream)
        .findFirst();
  }

  /** Every string value stored under {@code key} at any depth of {@code doc}. */
  private static Stream<String> stringsUnderKey(BsonDocument doc, String key) {
    return doc.entrySet().stream()
        .flatMap(
            entry ->
                entry.getKey().equals(key) && entry.getValue() instanceof BsonString value
                    ? Stream.of(value.getValue())
                    : entry.getValue() instanceof BsonDocument child
                        ? stringsUnderKey(child, key)
                        : Stream.empty());
  }

  private static Optional<String> unreadableSecret(String path) {
    try {
      return SecretsParser.readSecretFile(Path.of(path)).isBlank()
          ? Optional.of("secret file " + path + " is empty")
          : Optional.empty();
    } catch (IOException | IllegalArgumentException e) {
      return Optional.of("cannot read secret file " + path + ": " + e.getMessage());
    }
  }

  private static boolean isNonBlankString(BsonDocument doc, String key) {
    return doc.get(key) instanceof BsonString value && !value.getValue().isBlank();
  }

  private static String modelNameOf(BsonDocument configDoc) {
    return configDoc.containsKey("modelName") && configDoc.get("modelName").isString()
        ? configDoc.getString("modelName").getValue()
        : "<unknown>";
  }

  /**
   * Inject the {@code _provider} discriminator and community fields into the config doc. VOYAGE
   * entries get the loaded keys (so the bundled YAML stays credential-free); other providers keep
   * their own YAML credentials. {@code isDedicatedCluster: true} is set for all.
   *
   * <p>Also tags nested {@code modelConfig} / {@code credentials} / {@code tenantCredentials}
   * under per-workload overrides ({@code query}, {@code collectionScan}, {@code changeStream}) so
   * operators can write those blocks in an on-disk catalog without knowing about the internal
   * discriminator.
   */
  private static void injectCredentials(
      BsonDocument configDoc, Optional<VoyageCredentials> credentials) {
    if (!configDoc.containsKey("config")) {
      return;
    }
    String provider = providerOf(configDoc);
    BsonDocument configField = configDoc.getDocument("config");

    // tag modelConfig with _provider so the polymorphic parser picks the right ModelConfig subtype
    tagProvider(configField, "modelConfig", provider);

    // callers skip VOYAGE entries when credentials are absent, so orElseThrow is safe here
    if ("VOYAGE".equals(provider)) {
      injectVoyageCredentials(configField, credentials.orElseThrow());
      // YAML-supplied Voyage credentials also need the discriminator
      tagProvider(configField, "credentials", provider);
    } else {
      // other providers carry their own credentials in the YAML; just ensure the doc exists +
      // tagged
      BsonDocument credentialsDoc =
          configField.containsKey("credentials")
              ? configField.getDocument("credentials")
              : new BsonDocument();
      if (!credentialsDoc.containsKey("_provider")) {
        credentialsDoc.put("_provider", new BsonString(provider));
      }
      configField.put("credentials", credentialsDoc);
    }

    // per-tier overrides use the same polymorphic parsers as the base fields
    for (String workloadKey : List.of("query", "collectionScan", "changeStream")) {
      tagWorkloadProviderFields(configField, workloadKey, provider);
    }

    if (!configField.containsKey("isDedicatedCluster")) {
      configField.put("isDedicatedCluster", BsonBoolean.TRUE);
    }
  }

  /**
   * Tag polymorphic nested docs inside a workload override block ({@code query} /
   * {@code collectionScan} / {@code changeStream}).
   */
  private static void tagWorkloadProviderFields(
      BsonDocument configField, String workloadKey, String provider) {
    if (!configField.containsKey(workloadKey) || !configField.get(workloadKey).isDocument()) {
      return;
    }
    BsonDocument workload = configField.getDocument(workloadKey);
    tagProvider(workload, "modelConfig", provider);
    tagProvider(workload, "credentials", provider);
    tagProvider(workload, "tenantCredentials", provider);
  }

  /** Add {@code _provider} to a nested document field when present and untagged. */
  private static void tagProvider(BsonDocument parent, String fieldName, String provider) {
    if (!parent.containsKey(fieldName) || !parent.get(fieldName).isDocument()) {
      return;
    }
    BsonDocument doc = parent.getDocument(fieldName);
    if (!doc.containsKey("_provider")) {
      doc.put("_provider", new BsonString(provider));
    }
  }

  /** Injects the loaded Voyage base and query credentials into a {@code VOYAGE} config entry. */
  private static void injectVoyageCredentials(
      BsonDocument configField, VoyageCredentials credentials) {
    if (!configField.containsKey("credentials")) {
      BsonDocument credentialsDoc = credentials.indexingCredentials.toBson();
      credentialsDoc.put("_provider", new BsonString("VOYAGE"));
      configField.put("credentials", credentialsDoc);
    }

    // query tier overrides with the query key
    if (!configField.containsKey("query")) {
      BsonDocument queryCredentialsDoc = credentials.queryCredentials.toBson();
      queryCredentialsDoc.put("_provider", new BsonString("VOYAGE"));

      BsonDocument queryParams = new BsonDocument();
      queryParams.put("credentials", queryCredentialsDoc);

      configField.put("query", queryParams);
    }
  }

  @Override
  public BsonDocument toBson() {
    List<BsonDocument> configDocs = new ArrayList<>();
    for (EmbeddingServiceConfig config : this.configs) {
      configDocs.add(config.toBson());
    }
    Field.Required<List<BsonDocument>> configsField =
        Field.builder("configs").documentField().asList().required();
    return BsonDocumentBuilder.builder().field(configsField, configDocs).build();
  }
}
