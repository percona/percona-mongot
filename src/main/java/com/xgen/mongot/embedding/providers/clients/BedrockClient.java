package com.xgen.mongot.embedding.providers.clients;

import com.google.common.annotations.VisibleForTesting;
import com.google.errorprone.annotations.Var;
import com.xgen.mongot.embedding.EmbeddingRequestContext;
import com.xgen.mongot.embedding.MongotMetadata;
import com.xgen.mongot.embedding.VectorOrError;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderNonTransientException;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderRateLimitException;
import com.xgen.mongot.embedding.exceptions.EmbeddingProviderTransientException;
import com.xgen.mongot.embedding.providers.configs.BedrockApiSchema;
import com.xgen.mongot.embedding.providers.configs.EmbeddingModelConfig;
import com.xgen.mongot.embedding.providers.configs.EmbeddingServiceConfig;
import com.xgen.mongot.index.definition.quantization.VectorAutoEmbedQuantization;
import com.xgen.mongot.metrics.MetricsFactory;
import com.xgen.mongot.util.concurrent.OneShotSingleThreadExecutor;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Tags;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4FamilyHttpSigner;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.SignedRequest;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain;
import software.amazon.awssdk.utils.http.SdkHttpUtils;

/**
 * Embedding client for Amazon Bedrock ({@code InvokeModel}, Amazon Titan Text Embeddings V2). One
 * instance per model + service tier.
 *
 * <p>Endpoint: {@code https://bedrock-runtime.{region}.amazonaws.com/model/{modelId}/invoke}.
 * {@code providerEndpoint} replaces the base URL (VPC interface endpoint, FIPS endpoint, another
 * partition); the {@code /model/{modelId}/invoke} path is always appended.
 *
 * <p>Auth is SigV4 (static keys from the catalog, or the AWS default credential chain) or a Bedrock
 * API key sent as a Bearer token; see {@link EmbeddingServiceConfig.BedrockEmbeddingCredentials}.
 * Nothing is resolved at construction: clients are built for every catalog entry at startup, and a
 * host without AWS credentials must still start.
 *
 * <p>Titan takes one text per call, so a batch goes out as concurrent requests, one per input, at
 * most {@link #MAX_IN_FLIGHT_REQUESTS} at a time across all batches. float vectors only.
 */
public class BedrockClient implements ClientInterface {
  private static final Logger LOG = LoggerFactory.getLogger(BedrockClient.class);
  private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);

  /** Wall-clock interval after which the {@link HttpClient} is replaced to refresh connections. */
  private static final Duration HTTP_CLIENT_REFRESH_INTERVAL = Duration.ofMinutes(10);

  /** Minimum interval between connection-failure-triggered renewals during a sustained outage. */
  private static final Duration CONNECTION_FAILURE_RENEWAL_COOLDOWN = Duration.ofSeconds(5);

  /** SigV4 service name; {@code bedrock-runtime} is only the endpoint prefix. */
  private static final String SIGNING_NAME = "bedrock";

  // How long a lookup that never worked is retried before the index fails, counted from its first
  // failure: the default-chain region and credentials, and the regional host name of a region the
  // SDK doesn't know. Long enough for IMDS or a container credentials endpoint to come up.
  @VisibleForTesting static final Duration DEFAULT_CHAIN_GRACE = Duration.ofMinutes(5);

  /**
   * Cap on concurrent requests. They all share one HTTP/2 connection, and Bedrock refuses new
   * streams past ~128 ("too many concurrent streams"), which fails the whole batch.
   */
  @VisibleForTesting static final int MAX_IN_FLIGHT_REQUESTS = 64;

  // same cap as Voyage: an error page from a proxy can be large
  private static final int MAX_LOGGED_RESPONSE_BODY_LENGTH = 500;
  // kinds of error answer (status and error type) with their own log rate limit
  private static final int MAX_ERROR_KINDS = 32;
  private static final String OTHER_ERROR_KINDS = "other";
  // x-amzn-errortype names such as AccessDeniedException; anything else (a proxy's own text) is
  // left out of exception messages
  private static final Pattern ERROR_TYPE_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9]{0,63}");
  // a JSON escape that redact decodes: an escaped slash, quote or backslash, or a hex code
  private static final Pattern JSON_ESCAPE = Pattern.compile("\\\\([/\"\\\\]|u[0-9a-fA-F]{4})");

  // throttling and too-long texts come in bursts: one log line per this, with a count
  private static final Duration LOG_INTERVAL = Duration.ofMinutes(1);

  // regions in the bundled SDK whose host is bedrock-runtime.<region>.amazonaws.com; China, ISO and
  // the *-global ids never resolve under that name. A newer region still works, it just gets the
  // typo treatment on DNS failures
  private static final Set<String> KNOWN_REGIONS =
      Region.regions().stream()
          .filter(region -> !region.isGlobalRegion())
          .filter(region -> region.metadata() != null)
          .filter(region -> "amazonaws.com".equals(region.metadata().partition().dnsSuffix()))
          .map(Region::id)
          .collect(Collectors.toUnmodifiableSet());

  private static final String REDACTED = "<REDACTED>";
  private static final AwsV4HttpSigner SIGNER = AwsV4HttpSigner.create();

  private final String catalogModelName;
  private final String userAgent;
  private final MetricsFactory metricsFactory;
  private final Counter invalidRequestCounter;
  private final DistributionSummary inputTokenDistribution;
  private final Supplier<AwsCredentialsProvider> defaultCredentialsProvider;
  private final Supplier<String> defaultRegion;
  // SigV4 timestamps, the lookup grace window and log rate limits; fixed or stepped in tests
  private final Clock clock;
  private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT_REQUESTS);
  private volatile Tags scopeTags;

  // texts over Titan's limits not yet in a log line, see reportTooLongTexts
  private final AtomicLong unreportedOverCharacters = new AtomicLong();
  private final AtomicLong unreportedOverTokens = new AtomicLong();
  private final AtomicLong lastTooLongReportEpochMs = new AtomicLong();
  private final AtomicLong lastThrottleLogEpochMs = new AtomicLong();
  private final AtomicLong unloggedThrottles = new AtomicLong();
  // Bedrock's error answers, logged once a minute per kind (status and error type), so the first
  // answer of a new kind, e.g. the 403 that fails an index, is logged at once
  private final ConcurrentHashMap<String, ErrorAnswerLog> errorAnswerLogs =
      new ConcurrentHashMap<>();
  private final AtomicLong lastBatchFailureLogEpochMs = new AtomicLong();
  private final AtomicLong unloggedFailedBatches = new AtomicLong();
  private volatile String lastTooLongSeenIn = "";

  /**
   * Fields {@link #updateConfig} can change, swapped atomically so a concurrent {@link #embed}
   * never sees e.g. a new region with old credentials.
   */
  @VisibleForTesting
  record RequestConfig(
      String modelId,
      Optional<String> endpoint,
      Optional<String> region,
      Optional<String> apiKey,
      Optional<AwsCredentials> staticCredentials,
      Optional<Boolean> normalize,
      // whether the host built from region has ever answered; lives here so a batch always gets
      // the state of the host it sends to
      LookupState regionalHostLookup) {

    RequestConfig withNewHostLookup() {
      return new RequestConfig(
          this.modelId,
          this.endpoint,
          this.region,
          this.apiKey,
          this.staticCredentials,
          this.normalize,
          new LookupState());
    }
  }

  /** Where one batch goes and how it is authenticated, resolved once per {@link #embed}. */
  private record Target(
      URI uri,
      Optional<String> apiKey,
      Optional<AwsCredentials> credentials,
      // from the default chain, which renews temporary credentials; catalog keys never change
      boolean refreshableCredentials,
      String region,
      // present when the host is built from the region rather than taken from providerEndpoint
      Optional<LookupState> regionalHostLookup) {

    /** Secrets that must not leak into logs or error messages. */
    List<String> secrets() {
      List<String> secrets = new ArrayList<>();
      this.apiKey.ifPresent(secrets::add);
      this.credentials.ifPresent(
          credentials -> {
            secrets.add(credentials.secretAccessKey());
            if (credentials instanceof AwsSessionCredentials session) {
              secrets.add(session.sessionToken());
            }
          });
      return secrets;
    }
  }

  private volatile RequestConfig requestConfig;

  private volatile HttpClient httpClient;
  private volatile long httpClientCreatedEpochMs;

  /** Guarded by {@code synchronized(this)}. 0 means never. */
  private long lastConnectionFailureRenewalEpochMs;

  // The default chains can hit instance metadata, so they are built on first use, not at startup.
  // The region is then kept until restart; credentials are resolved every batch, through a
  // provider that caches and refreshes them itself.
  private final LookupState regionLookup = new LookupState();
  private final LookupState credentialsLookup = new LookupState();
  @Nullable private volatile String cachedDefaultRegion;
  @Nullable private volatile AwsCredentialsProvider cachedDefaultCredentialsProvider;

  BedrockClient(
      EmbeddingModelConfig embeddingModelConfig,
      EmbeddingServiceConfig.ServiceTier tier,
      EmbeddingModelConfig.ConsolidatedWorkloadParams workloadParams,
      MetricsFactory metricsFactory,
      Optional<MongotMetadata> metadata) {
    this(
        embeddingModelConfig,
        tier,
        workloadParams,
        metricsFactory,
        metadata,
        DefaultCredentialsProvider::create,
        () -> new DefaultAwsRegionProviderChain().getRegion().id(),
        Clock.systemUTC());
  }

  @VisibleForTesting
  BedrockClient(
      EmbeddingModelConfig embeddingModelConfig,
      EmbeddingServiceConfig.ServiceTier tier,
      EmbeddingModelConfig.ConsolidatedWorkloadParams workloadParams,
      MetricsFactory metricsFactory,
      Optional<MongotMetadata> metadata,
      Supplier<AwsCredentialsProvider> defaultCredentialsProvider,
      Supplier<String> defaultRegion,
      Clock clock) {
    this.catalogModelName = embeddingModelConfig.name();
    this.userAgent =
        metadata
            .map(m -> String.format("mongot/%s (%s)", m.mongotVersion(), m.mongotHostName()))
            .orElse("mongot/UNKNOWN (UNKNOWN)");
    this.metricsFactory = metricsFactory;
    this.invalidRequestCounter = metricsFactory.counter("invalidRequestCounter");
    this.inputTokenDistribution = metricsFactory.summary("inputTokenDistribution");
    this.defaultCredentialsProvider = defaultCredentialsProvider;
    this.defaultRegion = defaultRegion;
    this.clock = clock;
    this.httpClient = newHttpClient();
    this.httpClientCreatedEpochMs = System.currentTimeMillis();
    this.requestConfig =
        buildRequestConfig(this.catalogModelName, workloadParams, new LookupState());
    this.scopeTags = scopeTags(workloadParams);
    LOG.debug(
        "Initialized Bedrock client: model={}, modelId={}, region={}, tier={}, auth={}",
        this.catalogModelName,
        this.requestConfig.modelId(),
        this.requestConfig.region().orElse("<default chain>"),
        tier,
        authMode(this.requestConfig));
  }

  @Override
  public List<VectorOrError> embed(List<String> inputs, EmbeddingRequestContext context)
      throws EmbeddingProviderTransientException, EmbeddingProviderNonTransientException {
    try {
      return embedBatch(inputs, context);
    } catch (EmbeddingProviderTransientException e) {
      recordProviderError(e, context.isRebatchAttempt());
      throw e;
    } finally {
      reportTooLongTexts();
    }
  }

  private List<VectorOrError> embedBatch(List<String> inputs, EmbeddingRequestContext context) {
    if (context.autoEmbedQuantization() != VectorAutoEmbedQuantization.FLOAT) {
      throw new EmbeddingProviderNonTransientException(
          "AWS_BEDROCK provider supports only float embeddings; quantization '"
              + context.autoEmbedQuantization().getName()
              + "' is not supported.");
    }
    if (!BedrockApiSchema.TITAN_DIMENSIONS.contains(context.outputDimension())) {
      // Bedrock answers this with a 400 per text, which would leave the index built but empty
      throw new EmbeddingProviderNonTransientException(
          String.format(
              "Model %s (Amazon Titan Text Embeddings V2) produces 256, 512 or 1024 dimensions,"
                  + " but the index asks for %d: recreate the index with a supported"
                  + " numDimensions",
              this.catalogModelName, context.outputDimension()));
    }
    // Titan rejects empty and over-long texts: answer those before any AWS lookup, so a batch of
    // only such texts needs no credentials or region
    List<Optional<VectorOrError>> answeredLocally =
        inputs.stream().map(input -> answerLocally(input, context)).toList();
    if (answeredLocally.stream().allMatch(Optional::isPresent)) {
      return answeredLocally.stream().map(Optional::orElseThrow).toList();
    }

    RequestConfig config = this.requestConfig;
    Target target = resolveTarget(config);
    List<String> secrets = target.secrets();
    LOG.debug(
        "Sending Bedrock embedding requests: model={}, endpoint={}, inputCount={},"
            + " database={}, collection={}",
        this.catalogModelName,
        target.uri(),
        inputs.size(),
        context.database(),
        context.collectionName());

    renewHttpClientIfStale();
    List<Optional<Sent>> pending = new ArrayList<>(inputs.size());
    for (int i = 0; i < inputs.size(); i++) {
      // inputs answered locally get no request
      if (answeredLocally.get(i).isPresent()) {
        pending.add(Optional.empty());
        continue;
      }
      String input = inputs.get(i);
      try {
        this.inFlight.acquire();
      } catch (InterruptedException e) {
        cancelAll(pending);
        Thread.currentThread().interrupt();
        throw new EmbeddingProviderTransientException(
            e, EmbeddingProviderTransientException.Reason.THREAD_INTERRUPTED);
      }
      // Sign only now: a request can wait for a permit longer than the ~5 minutes a SigV4
      // signature is accepted. Malformed credentials (a control character in a key) still fail on
      // the first one, before anything is sent; wrong but well-formed keys get a 403 from AWS.
      HttpRequest request;
      try {
        request = buildRequest(input, context.outputDimension(), config, target);
      } catch (RuntimeException e) {
        this.inFlight.release();
        cancelAll(pending);
        throw e;
      }
      // Read the client per request, since another thread may have renewed it while this one
      // waited, and send under the renewal lock: a client replaced between the read and the send
      // would already be shutting down and fail the request.
      Sent sent;
      try {
        synchronized (this) {
          HttpClient client = this.httpClient;
          sent = new Sent(send(client, request), client);
        }
      } catch (RuntimeException e) {
        cancelAll(pending);
        throw e;
      }
      pending.add(Optional.of(sent));
    }

    // Wait for every request before failing: a batch is retried as a whole, and bailing out on the
    // first error would leave the rest running against the provider's quota.
    List<VectorOrError> results = new ArrayList<>(inputs.size());
    @Var long inputTokens = 0;
    @Var int failed = 0;
    @Var Optional<EmbeddingProviderNonTransientException> nonTransient = Optional.empty();
    @Var Optional<EmbeddingProviderTransientException> transientFailure = Optional.empty();
    for (int i = 0; i < pending.size(); i++) {
      Optional<Sent> sent = pending.get(i);
      if (sent.isEmpty()) {
        results.add(answeredLocally.get(i).orElseThrow());
        continue;
      }
      try {
        Embedded embedded =
            toResult(await(sent.get(), pending, target), context, target, secrets);
        results.add(embedded.result());
        inputTokens += embedded.inputTokens();
      } catch (EmbeddingProviderNonTransientException e) {
        failed++;
        nonTransient = nonTransient.or(() -> Optional.of(e));
      } catch (EmbeddingProviderTransientException e) {
        failed++;
        transientFailure = transientFailure.or(() -> Optional.of(e));
      }
    }
    if (failed > 0) {
      // the retry loop logs every attempt's exception already, so this is a periodic summary
      long failedBatches = this.unloggedFailedBatches.incrementAndGet();
      if (dueForLog(this.lastBatchFailureLogEpochMs)) {
        this.unloggedFailedBatches.addAndGet(-failedBatches);
        Exception first =
            nonTransient.isPresent() ? nonTransient.get() : transientFailure.orElseThrow();
        LOG.warn(
            "{} Bedrock batch(es) for model {} failed since the last report, latest: {} of {}"
                + " requests failed, first: {}",
            failedBatches,
            this.catalogModelName,
            failed,
            inputs.size(),
            first.getMessage());
      }
    }
    // the requests that succeeded are billed even when others failed and the batch is retried
    if (inputTokens > 0) {
      this.inputTokenDistribution.record(inputTokens);
    }
    // a non-transient failure (bad credentials, unknown model) won't get better on retry
    if (nonTransient.isPresent()) {
      throw nonTransient.get();
    }
    if (transientFailure.isPresent()) {
      throw transientFailure.get();
    }
    return results;
  }

  /**
   * Empty and over-long texts are answered without a request, since Titan rejects both. The
   * character limit is checked in code points, so nothing Bedrock would accept is held back.
   */
  private Optional<VectorOrError> answerLocally(String input, EmbeddingRequestContext context) {
    if (input.isEmpty()) {
      return Optional.of(VectorOrError.EMPTY_INPUT_ERROR);
    }
    if (input.length() <= BedrockApiSchema.TITAN_MAX_INPUT_CHARACTERS) {
      return Optional.empty();
    }
    int characters = input.codePointCount(0, input.length());
    if (characters <= BedrockApiSchema.TITAN_MAX_INPUT_CHARACTERS) {
      return Optional.empty();
    }
    noteTooLong(TooLong.CHARACTERS, context);
    return Optional.of(
        new VectorOrError(
            String.format(
                "Text is %d characters, over the %d-character limit of Amazon Titan Text"
                    + " Embeddings V2; not sent to Bedrock",
                characters, BedrockApiSchema.TITAN_MAX_INPUT_CHARACTERS)));
  }

  /** Which Titan input limit a text broke. */
  private enum TooLong {
    // checked here before sending
    CHARACTERS,
    // only Bedrock can count tokens, so its 400 tells
    TOKENS;

    String tag() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private void noteTooLong(TooLong limit, EmbeddingRequestContext context) {
    this.metricsFactory.counter("inputTooLongCounter", Tags.of("limit", limit.tag())).increment();
    (limit == TooLong.CHARACTERS ? this.unreportedOverCharacters : this.unreportedOverTokens)
        .incrementAndGet();
    this.lastTooLongSeenIn =
        String.format(
            "index %s on %s.%s", context.indexName(), context.database(), context.collectionName());
  }

  /**
   * At most once per {@link #LOG_INTERVAL}, log how many texts broke Titan's limits since the last
   * line. Every one is counted in {@code inputTooLongCounter}; the log is a summary, and a tail
   * with no batch after it waits for the next one.
   */
  private void reportTooLongTexts() {
    if (this.unreportedOverCharacters.get() == 0 && this.unreportedOverTokens.get() == 0) {
      return;
    }
    if (!dueForLog(this.lastTooLongReportEpochMs)) {
      return;
    }
    long characters = this.unreportedOverCharacters.getAndSet(0);
    long tokens = this.unreportedOverTokens.getAndSet(0);
    LOG.warn(
        "{} text(s) for Bedrock model {} broke Amazon Titan Text Embeddings V2 input limits since"
            + " the last report: {} over {} characters, {} over {} tokens. Their documents are"
            + " indexed without a vector. Last seen in {}.",
        characters + tokens,
        this.catalogModelName,
        characters,
        BedrockApiSchema.TITAN_MAX_INPUT_CHARACTERS,
        tokens,
        BedrockApiSchema.TITAN_MAX_INPUT_TOKENS,
        this.lastTooLongSeenIn);
  }

  /** Rate-limit state of one kind of error answer, see {@link #logErrorAnswer}. */
  private record ErrorAnswerLog(AtomicLong lastLoggedEpochMs, AtomicLong unlogged) {
    ErrorAnswerLog() {
      this(new AtomicLong(), new AtomicLong());
    }
  }

  /**
   * Logs Bedrock's answer at most once per {@link #LOG_INTERVAL} for each {@code kind} (status and
   * error type), counting the ones in between. A kind not seen before is logged at once.
   */
  private void logErrorAnswer(String kind, String answer) {
    // The error type comes from the server; past this many kinds they share one entry. A soft cap:
    // threads seeing new kinds at once may add a few more.
    String key =
        this.errorAnswerLogs.containsKey(kind) || this.errorAnswerLogs.size() < MAX_ERROR_KINDS
            ? kind
            : OTHER_ERROR_KINDS;
    ErrorAnswerLog state =
        this.errorAnswerLogs.computeIfAbsent(key, ignored -> new ErrorAnswerLog());
    long answers = state.unlogged().incrementAndGet();
    if (dueForLog(state.lastLoggedEpochMs())) {
      state.unlogged().addAndGet(-answers);
      LOG.warn(
          "Bedrock answered {} request(s) for model {} with {} since the last report, latest: {}",
          answers,
          this.catalogModelName,
          key.equals(kind) ? kind : "errors of other kinds",
          answer);
    }
  }

  /** True at most once per {@link #LOG_INTERVAL} for one kind of log line. */
  private boolean dueForLog(AtomicLong lastLoggedEpochMs) {
    long now = this.clock.millis();
    long last = lastLoggedEpochMs.get();
    return now - last >= LOG_INTERVAL.toMillis() && lastLoggedEpochMs.compareAndSet(last, now);
  }

  /**
   * Same counter and tag keys as Voyage's {@code embeddingProviderErrors}, the only other provider
   * that records it: one per failed {@link #embed} call that will be retried. Prometheus drops a
   * meter whose tag keys differ from those already registered under its name, so with both
   * providers in one process one of them would go missing.
   */
  private void recordProviderError(EmbeddingProviderTransientException e, boolean rebatchAttempt) {
    Optional<Integer> httpStatusCode =
        e instanceof EmbeddingProviderRateLimitException
            ? Optional.of(429)
            : e.getReason() == EmbeddingProviderTransientException.Reason.HTTP_TIMEOUT
                ? e.getHttpStatusCode().or(() -> Optional.of(408))
                : e.getHttpStatusCode();
    this.metricsFactory
        .counter(
            "embeddingProviderErrors",
            Tags.of(
                    "exceptionType",
                    "EmbeddingProviderTransientException",
                    "reason",
                    e.getReason().name().toLowerCase(Locale.ROOT),
                    "errorCode",
                    httpStatusCode.map(Object::toString).orElse("none"),
                    "rebatchAttempt",
                    String.valueOf(rebatchAttempt))
                .and(this.scopeTags))
        .increment();
  }

  @Override
  public void updateConfig(EmbeddingModelConfig.ConsolidatedWorkloadParams workloadParams) {
    this.scopeTags = scopeTags(workloadParams);
    RequestConfig previous = this.requestConfig;
    RequestConfig updated =
        buildRequestConfig(this.catalogModelName, workloadParams, previous.regionalHostLookup());
    // a new host has to prove itself again
    this.requestConfig =
        previous.region().equals(updated.region()) && previous.endpoint().equals(updated.endpoint())
            ? updated
            : updated.withNewHostLookup();
  }

  /** The inference-scope tags Voyage puts on its provider metrics, from the same config. */
  private static Tags scopeTags(EmbeddingModelConfig.ConsolidatedWorkloadParams workloadParams) {
    return Tags.of(
        "inferenceCloud",
        workloadParams.inferenceScope().cloud(),
        "inferenceGeography",
        workloadParams.inferenceScope().geography());
  }

  @VisibleForTesting
  RequestConfig requestConfigForTesting() {
    return this.requestConfig;
  }

  private static RequestConfig buildRequestConfig(
      String catalogModelName,
      EmbeddingModelConfig.ConsolidatedWorkloadParams workloadParams,
      LookupState regionalHostLookup) {
    Optional<EmbeddingServiceConfig.BedrockModelConfig> modelConfig =
        workloadParams.modelConfig() instanceof EmbeddingServiceConfig.BedrockModelConfig bedrock
            ? Optional.of(bedrock)
            : Optional.empty();
    Optional<EmbeddingServiceConfig.BedrockEmbeddingCredentials> credentials =
        workloadParams.credentials()
                instanceof EmbeddingServiceConfig.BedrockEmbeddingCredentials bedrock
            ? Optional.of(bedrock)
            : Optional.empty();
    return new RequestConfig(
        modelConfig
            .map(config -> config.modelIdOrDefault(catalogModelName))
            .orElse(catalogModelName),
        workloadParams.providerEndpoint().map(String::trim).filter(url -> !url.isEmpty()),
        modelConfig.flatMap(EmbeddingServiceConfig.BedrockModelConfig::configuredRegion),
        credentials
            .filter(EmbeddingServiceConfig.BedrockEmbeddingCredentials::hasApiKey)
            .flatMap(creds -> creds.apiKey),
        credentials
            .filter(EmbeddingServiceConfig.BedrockEmbeddingCredentials::hasStaticKeys)
            .map(BedrockClient::staticCredentials),
        modelConfig.flatMap(config -> config.normalize),
        regionalHostLookup);
  }

  private static AwsCredentials staticCredentials(
      EmbeddingServiceConfig.BedrockEmbeddingCredentials credentials) {
    String accessKeyId = credentials.accessKeyId.orElseThrow();
    String secretAccessKey = credentials.secretAccessKey.orElseThrow();
    return credentials
        .configuredSessionToken()
        .<AwsCredentials>map(
            token -> AwsSessionCredentials.create(accessKeyId, secretAccessKey, token))
        .orElseGet(() -> AwsBasicCredentials.create(accessKeyId, secretAccessKey));
  }

  private static String authMode(RequestConfig config) {
    if (config.apiKey().isPresent()) {
      return "apiKey";
    }
    return config.staticCredentials().isPresent() ? "staticKeys" : "defaultChain";
  }

  private Target resolveTarget(RequestConfig config) {
    boolean sigV4 = config.apiKey().isEmpty();
    // an API key against an explicit endpoint needs no region at all
    String region =
        config.region().isPresent() || sigV4 || config.endpoint().isEmpty()
            ? config.region().orElseGet(this::resolveDefaultRegion)
            : "";
    // the region becomes the host name; the catalog checks its own, this catches AWS_REGION
    if (config.endpoint().isEmpty() && !BedrockApiSchema.isRegionName(region)) {
      throw new EmbeddingProviderNonTransientException(
          String.format(
              "Region '%s' for Bedrock model %s is not an AWS region name such as us-east-1:"
                  + " check AWS_REGION or the AWS profile",
              region, this.catalogModelName));
    }
    URI uri;
    try {
      uri = invokeUri(config.endpoint(), region, config.modelId());
    } catch (IllegalArgumentException e) {
      // only providerEndpoint can get here: a region has passed isRegionName before it becomes
      // the host, and the model id is URL-encoded into the path
      throw new EmbeddingProviderNonTransientException(
          String.format(
              "Invalid Bedrock endpoint for model %s: providerEndpoint must be a full URL with"
                  + " no query, fragment or user info, such as"
                  + " https://bedrock-runtime.us-east-1.amazonaws.com",
              this.catalogModelName));
    }
    Optional<AwsCredentials> credentials =
        sigV4
            ? Optional.of(config.staticCredentials().orElseGet(this::resolveDefaultCredentials))
            : Optional.empty();
    boolean refreshableCredentials = sigV4 && config.staticCredentials().isEmpty();
    return new Target(
        uri,
        config.apiKey(),
        credentials,
        refreshableCredentials,
        region,
        config.endpoint().isEmpty() ? Optional.of(config.regionalHostLookup()) : Optional.empty());
  }

  @VisibleForTesting
  static URI invokeUri(Optional<String> endpoint, String region, String modelId) {
    String base =
        endpoint
            .map(url -> url.replaceAll("/+$", ""))
            .orElseGet(() -> "https://bedrock-runtime." + region + ".amazonaws.com");
    URI baseUri = URI.create(base);
    // "host:port" without a scheme parses fine, as scheme "host", and only fails inside the JDK
    // client
    String scheme = baseUri.getScheme();
    if (baseUri.getHost() == null
        || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) {
      throw new IllegalArgumentException("not an absolute http(s) URL");
    }
    // the route is appended to the path: a query or fragment would swallow it, and user info
    // has no place in a request signed or authorized by other means
    if (baseUri.getRawQuery() != null
        || baseUri.getRawFragment() != null
        || baseUri.getRawUserInfo() != null) {
      throw new IllegalArgumentException("query, fragment or user info in the endpoint");
    }
    // model ids carry ':' and ARNs carry '/', both of which must be escaped in the path
    return URI.create(base + "/model/" + SdkHttpUtils.urlEncode(modelId) + "/invoke");
  }

  private String resolveDefaultRegion() {
    String cached = this.cachedDefaultRegion;
    if (cached != null) {
      return cached;
    }
    try {
      String region = this.defaultRegion.get();
      this.cachedDefaultRegion = region;
      this.regionLookup.succeeded();
      return region;
    } catch (RuntimeException e) {
      // the SDK throws SdkClientException when no provider in the chain has a region; once one
      // is found it is cached, so this only runs until the first success
      throw withCause(
          lookupFailure(
              this.regionLookup,
              String.format(
                  "No AWS region configured for Bedrock model %s: set modelConfig.region in the"
                      + " embedding model catalog, or AWS_REGION in mongot's environment. Cause:"
                      + " %s",
                  this.catalogModelName, e.getMessage())),
          e);
    }
  }

  /**
   * The SDK reports "nothing configured" and "IMDS / container endpoint didn't answer" the same
   * way, without a cause. A lookup that has worked before is an outage, so it stays transient and
   * the index waits at its checkpoint. One that never worked is likely config, so it's retried only
   * until it has kept failing for {@link #DEFAULT_CHAIN_GRACE}.
   */
  private RuntimeException lookupFailure(LookupState lookup, String message) {
    return lookupFailure(lookup, message, EmbeddingProviderTransientException.Reason.UNKNOWN);
  }

  private RuntimeException lookupFailure(
      LookupState lookup, String message, EmbeddingProviderTransientException.Reason reason) {
    if (lookup.succeededOnce) {
      return new EmbeddingProviderTransientException(message, reason);
    }
    Instant now = this.clock.instant();
    Instant since =
        lookup.failingSince.updateAndGet(previous -> previous == null ? now : previous);
    if (Duration.between(since, now).compareTo(DEFAULT_CHAIN_GRACE) < 0) {
      return new EmbeddingProviderTransientException(message, reason);
    }
    return new EmbeddingProviderNonTransientException(message);
  }

  /**
   * One lookup that may be config or may be an outage (default-chain region or credentials, the
   * regional host name), for {@link #lookupFailure}.
   */
  private static final class LookupState {
    // when the lookup started failing, if it never worked
    private final AtomicReference<Instant> failingSince = new AtomicReference<>();
    private volatile boolean succeededOnce;

    void succeeded() {
      this.succeededOnce = true;
    }
  }

  private AwsCredentials resolveDefaultCredentials() {
    try {
      @Var AwsCredentialsProvider provider = this.cachedDefaultCredentialsProvider;
      if (provider == null) {
        provider = this.defaultCredentialsProvider.get();
        this.cachedDefaultCredentialsProvider = provider;
      }
      // the provider caches and refreshes temporary credentials itself
      AwsCredentials credentials = provider.resolveCredentials();
      this.credentialsLookup.succeeded();
      return credentials;
    } catch (RuntimeException e) {
      // the SDK throws SdkClientException listing why each provider in the chain came up empty;
      // after a success, the provider that worked failed to refresh: an outage, not missing config
      String message =
          this.credentialsLookup.succeededOnce
              ? String.format(
                  "AWS credential lookup for Bedrock model %s failed after it had worked (e.g."
                      + " instance metadata or the container credentials endpoint is"
                      + " unavailable); retrying. Cause: %s",
                  this.catalogModelName, e.getMessage())
              : String.format(
                  "No AWS credentials found for Bedrock model %s: set credentials.accessKeyId and"
                      + " credentials.secretAccessKey (or credentials.apiKey) in the embedding"
                      + " model catalog, or give mongot an IAM role / AWS_ACCESS_KEY_ID and"
                      + " AWS_SECRET_ACCESS_KEY in its environment. Cause: %s",
                  this.catalogModelName, e.getMessage());
      throw withCause(lookupFailure(this.credentialsLookup, message), e);
    }
  }

  /** Keeps the SDK's exception, whose own cause and stack the message alone would lose. */
  private static RuntimeException withCause(RuntimeException failure, Exception cause) {
    // the provider exceptions have no constructor taking both a message and a cause
    failure.initCause(cause);
    return failure;
  }

  private HttpRequest buildRequest(
      String input, int dimensions, RequestConfig config, Target target) {
    byte[] body =
        new BedrockApiSchema.TitanEmbedRequest(input, Optional.of(dimensions), config.normalize())
            .toBson()
            .toJson()
            .getBytes(StandardCharsets.UTF_8);
    HttpRequest.Builder builder =
        HttpRequest.newBuilder()
            .uri(target.uri())
            .timeout(DEFAULT_TIMEOUT)
            .header("User-Agent", this.userAgent);
    try {
      if (target.credentials().isPresent()) {
        sign(builder, body, target.uri(), target.credentials().get(), target.region());
      } else {
        builder
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + target.apiKey().orElseThrow());
      }
    } catch (IllegalArgumentException e) {
      // The JDK's message can echo the offending header value (a key or token), so neither it nor
      // the exception is kept; the secret key and the body never go into a header, so it's one of
      // these values.
      LOG.debug(
          "Bedrock request header rejected for model {}: {} at {}",
          this.catalogModelName,
          e.getClass().getName(),
          e.getStackTrace().length > 0 ? e.getStackTrace()[0] : "unknown location");
      String suspects =
          target.credentials().isEmpty()
              ? "credentials.apiKey"
              : target.refreshableCredentials()
                  ? "the access key id or session token from the AWS default credential chain"
                  : "credentials.accessKeyId or credentials.sessionToken";
      throw new EmbeddingProviderNonTransientException(
          String.format(
              "Invalid Bedrock request for model %s: %s contains whitespace or control"
                  + " characters that an HTTP header can't carry",
              this.catalogModelName, suspects));
    }
    return builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
  }

  /** SigV4-sign the request and copy the signed headers onto {@code builder}. */
  private void sign(
      HttpRequest.Builder builder,
      byte[] body,
      URI uri,
      AwsCredentials credentials,
      String region) {
    SdkHttpRequest unsigned =
        SdkHttpRequest.builder()
            .uri(uri)
            .method(SdkHttpMethod.POST)
            .putHeader("Content-Type", "application/json")
            .putHeader("Accept", "application/json")
            .build();
    SignedRequest signed =
        SIGNER.sign(
            request ->
                request
                    .identity(credentials)
                    .request(unsigned)
                    .payload(() -> new ByteArrayInputStream(body))
                    .putProperty(AwsV4FamilyHttpSigner.SERVICE_SIGNING_NAME, SIGNING_NAME)
                    .putProperty(AwsV4HttpSigner.REGION_NAME, region)
                    .putProperty(HttpSigner.SIGNING_CLOCK, this.clock));
    signed
        .request()
        .headers()
        .forEach(
            (name, values) -> {
              // the JDK client derives Host from the URI and refuses to have it set
              if (!name.equalsIgnoreCase("Host")) {
                values.forEach(value -> builder.header(name, value));
              }
            });
  }

  /** Send one request; the caller holds an {@link #inFlight} permit, given back on completion. */
  private CompletableFuture<HttpResponse<String>> send(HttpClient client, HttpRequest request) {
    CompletableFuture<HttpResponse<String>> future;
    try {
      future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    } catch (RuntimeException e) {
      this.inFlight.release();
      throw e;
    }
    // hand back the original future: cancelling it is what aborts the request
    CompletableFuture<HttpResponse<String>> unused =
        future.whenComplete((response, failure) -> this.inFlight.release());
    return future;
  }

  /** A request on the wire and the client that sent it, to blame on a connection failure. */
  private record Sent(CompletableFuture<HttpResponse<String>> response, HttpClient client) {}

  private static void cancelAll(List<Optional<Sent>> batch) {
    batch.forEach(other -> other.ifPresent(sent -> sent.response().cancel(true)));
  }

  /**
   * Wait for one response. Transport failures surface as transient exceptions; an interrupt cancels
   * the rest of the batch.
   */
  private HttpResponse<String> await(Sent sent, List<Optional<Sent>> batch, Target target) {
    HttpClient clientForRequest = sent.client();
    try {
      HttpResponse<String> response = sent.response().get();
      target.regionalHostLookup().ifPresent(LookupState::succeeded);
      return response;
    } catch (InterruptedException e) {
      cancelAll(batch);
      Thread.currentThread().interrupt();
      throw new EmbeddingProviderTransientException(
          e, EmbeddingProviderTransientException.Reason.THREAD_INTERRUPTED);
    } catch (CancellationException e) {
      // cancelled above, when an earlier request of this batch was interrupted
      throw new EmbeddingProviderTransientException(
          e, EmbeddingProviderTransientException.Reason.THREAD_INTERRUPTED);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() == null ? e : e.getCause();
      if (target.regionalHostLookup().isPresent() && isUnresolvedHost(cause)) {
        throw unresolvedRegionalHost(target, cause);
      }
      if (cause instanceof HttpTimeoutException) {
        if (cause instanceof HttpConnectTimeoutException) {
          renewHttpClientAfterConnectionFailure(cause, clientForRequest);
        }
        throw new EmbeddingProviderTransientException(
            cause, EmbeddingProviderTransientException.Reason.HTTP_TIMEOUT);
      }
      if (cause instanceof IOException
          && ConnectionFailures.indicatesConnectionLayerFailure(cause)) {
        renewHttpClientAfterConnectionFailure(cause, clientForRequest);
      }
      throw new EmbeddingProviderTransientException(
          cause, EmbeddingProviderTransientException.Reason.HTTP_IO_EXCEPTION);
    }
  }

  /**
   * The JDK reports a region that doesn't exist (eu-centrl-1) and a DNS outage the same way. A
   * region the AWS SDK knows is almost always an outage, so it stays transient (ap-east-1 has no
   * Bedrock host at all, hence the hint in the message). Any other name is likely a typo and is
   * treated like a default-chain lookup: the index fails after the grace window unless the host has
   * answered since startup.
   */
  private RuntimeException unresolvedRegionalHost(Target target, Throwable cause) {
    String host = target.uri().getHost();
    if (KNOWN_REGIONS.contains(target.region())) {
      return new EmbeddingProviderTransientException(
          String.format(
              "Cannot resolve %s for Bedrock model %s: DNS or network trouble on the mongot host,"
                  + " or no Bedrock in this region (%s)",
              host, this.catalogModelName, cause),
          EmbeddingProviderTransientException.Reason.HTTP_IO_EXCEPTION);
    }
    return lookupFailure(
        target.regionalHostLookup().orElseThrow(),
        String.format(
            "Cannot resolve %s for Bedrock model %s: check that region %s exists and has Bedrock"
                + " (%s)",
            host, this.catalogModelName, target.region(), cause),
        EmbeddingProviderTransientException.Reason.HTTP_IO_EXCEPTION);
  }

  /** The JDK client reports an unknown host as ConnectException caused by this. */
  private static boolean isUnresolvedHost(Throwable failure) {
    for (@Var Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof UnresolvedAddressException || t instanceof UnknownHostException) {
        return true;
      }
    }
    return false;
  }

  /** One input's outcome plus the tokens Bedrock counted for it. */
  private record Embedded(VectorOrError result, int inputTokens) {}

  /**
   * The response's media type for a message that can reach {@code $vectorSearch} users: the header
   * is endpoint-controlled text, so only a plain {@code type/subtype} is kept, without parameters.
   */
  private static String mediaType(HttpResponse<String> response, List<String> secrets) {
    Optional<String> header = response.headers().firstValue("Content-Type");
    if (header.isEmpty()) {
      return "none";
    }
    // a redacted secret leaves '<' and '>', which fail the check below
    String type = redact(header.get().split(";", 2)[0].trim(), secrets);
    boolean plain =
        type.length() <= 64
            && type.indexOf('/') > 0
            && type.indexOf('/') == type.lastIndexOf('/')
            && type.chars().allMatch(c -> Character.isLetterOrDigit(c) || "/.+-".indexOf(c) >= 0);
    return plain ? type : "unrecognized";
  }

  private Embedded toResult(
      HttpResponse<String> response,
      EmbeddingRequestContext context,
      Target target,
      List<String> secrets)
      throws EmbeddingProviderTransientException, EmbeddingProviderNonTransientException {
    int statusCode = response.statusCode();
    if (statusCode < 200 || statusCode >= 300) {
      return new Embedded(errorResult(response, context, target, secrets), 0);
    }

    BedrockApiSchema.TitanEmbedResponse embedResponse;
    try {
      embedResponse = BedrockApiSchema.decodeTitanResponse(response.body());
    } catch (BedrockApiSchema.MalformedResponseException e) {
      // a proxy or a wrong providerEndpoint answering 200 looks like this; the endpoint itself
      // stays out, since the message can reach $vectorSearch users
      throw withCause(
          new EmbeddingProviderTransientException(
              String.format(
                  "Bedrock answer for model %s is not a Titan embedding response (HTTP %d,"
                      + " Content-Type %s): %s; check providerEndpoint",
                  this.catalogModelName,
                  statusCode,
                  mediaType(response, secrets),
                  e.getMessage()),
              EmbeddingProviderTransientException.Reason.RESPONSE_PARSE_ERROR),
          e);
    }
    int expectedDimensions = context.outputDimension();
    int actualDimensions = embedResponse.embedding().numDimensions();
    if (actualDimensions != expectedDimensions) {
      throw new EmbeddingProviderNonTransientException(
          String.format(
              "Model %s returned %d-dimensional vectors but the index expects %d: the endpoint is"
                  + " probably not Amazon Titan Text Embeddings V2, check modelId and"
                  + " providerEndpoint",
              this.catalogModelName, actualDimensions, expectedDimensions));
    }
    return new Embedded(
        new VectorOrError(embedResponse.embedding()),
        embedResponse.inputTextTokenCount().orElse(0));
  }

  /**
   * Map a non-2xx response: a per-input error for a text over Titan's size limits, an exception for
   * everything else.
   */
  private VectorOrError errorResult(
      HttpResponse<String> response,
      EmbeddingRequestContext context,
      Target target,
      List<String> secrets) {
    int statusCode = response.statusCode();
    Optional<Integer> httpStatus = Optional.of(statusCode);
    // e.g. "ValidationException:http://internal.amazon.com/coral/com.amazon.bedrock/"
    String errorType = response.headers().firstValue("x-amzn-errortype").orElse("");
    // Exception messages reach $vectorSearch users and the index status, so they carry only the
    // status and the error type's name. Bedrock's answer can name the AWS account, role and
    // instance (an access-denied body quotes the caller's ARN), so it only goes to the log.
    String typeName = errorType.split(":", 2)[0];
    String status =
        ERROR_TYPE_NAME.matcher(typeName).matches()
            ? String.format("HTTP %d %s", statusCode, typeName)
            : String.format("HTTP %d", statusCode);
    String answer =
        String.format(
            "%s. Response body: %s",
            status,
            StringUtils.abbreviate(
                redact(response.body(), secrets), MAX_LOGGED_RESPONSE_BODY_LENGTH));

    // quota errors come back as 400 too, and those are worth retrying
    if (statusCode == 429
        || errorType.startsWith("ThrottlingException")
        || errorType.startsWith("ServiceQuotaExceededException")) {
      long throttled = this.unloggedThrottles.incrementAndGet();
      if (dueForLog(this.lastThrottleLogEpochMs)) {
        this.unloggedThrottles.addAndGet(-throttled);
        LOG.warn(
            "Bedrock throttled {} request(s) for model {} since the last report, latest: {}",
            throttled,
            this.catalogModelName,
            answer);
      }
      throw new EmbeddingProviderRateLimitException(
          "Embedding provider rate limit exceeded, retry later");
    }
    boolean unknownModel = statusCode == 400 && rejectsModelId(response.body());
    Optional<TooLong> tooLong =
        statusCode == 400 && !unknownModel
            ? rejectedInputSize(response.body())
            : Optional.empty();
    // A too-long text is summarized by reportTooLongTexts. A 400 that fails the index must not wait
    // behind a per-text one with the same status and error type, so 400s are logged by outcome.
    if (tooLong.isEmpty()) {
      logErrorAnswer(
          statusCode != 400
              ? status
              : status + (unknownModel ? " (unknown model)" : " (rejected request)"),
          answer);
    }
    String detail = status + "; Bedrock's answer is in the mongot log";
    if (unknownModel) {
      // An unknown model id is a 400 as well, not a 404. Every text would get the same answer, and
      // as per-input errors they'd leave the index built but empty.
      this.invalidRequestCounter.increment();
      throw new EmbeddingProviderNonTransientException(
          "Bedrock does not know the model (" + detail + "): check modelId and region");
    }
    if (tooLong.isPresent()) {
      // only this text is too long, the rest of the batch is fine; reportTooLongTexts logs it
      this.invalidRequestCounter.increment();
      noteTooLong(tooLong.get(), context);
      return new VectorOrError(
          tooLong.get() == TooLong.TOKENS
              ? String.format(
                  "Text is over the %d-token limit of Amazon Titan Text Embeddings V2 (%s)",
                  BedrockApiSchema.TITAN_MAX_INPUT_TOKENS, status)
              : String.format(
                  "Text is over the %d-character limit of Amazon Titan Text Embeddings V2 (%s)",
                  BedrockApiSchema.TITAN_MAX_INPUT_CHARACTERS, status));
    }
    if (statusCode == 400) {
      // Anything else is about the request itself (a non-Titan-V2 model, unsupported throughput
      // mode, ...), so every text would get it and the index would end up built but empty.
      this.invalidRequestCounter.increment();
      throw new EmbeddingProviderNonTransientException(
          "Bedrock rejected the request ("
              + detail
              + "): modelId must be Amazon Titan Text Embeddings V2 available on demand in the"
              + " region");
    }
    if (statusCode == 408) {
      throw new EmbeddingProviderTransientException(
          "Model timeout (" + detail + ")",
          EmbeddingProviderTransientException.Reason.HTTP_TIMEOUT,
          httpStatus);
    }
    if (errorType.startsWith("ExpiredToken") && target.refreshableCredentials()) {
      // temporary credentials ran out mid-flight; the next attempt resolves fresh ones
      throw new EmbeddingProviderTransientException(
          "AWS credentials expired (" + detail + ")",
          EmbeddingProviderTransientException.Reason.HTTP_NON_OK_STATUS,
          httpStatus);
    }
    if (errorType.startsWith("ExpiredToken")) {
      // a sessionToken or API key from the catalog stays expired however often it is retried
      this.invalidRequestCounter.increment();
      throw new EmbeddingProviderNonTransientException(
          "AWS credentials expired ("
              + detail
              + (target.apiKey().isPresent()
                  ? "): replace credentials.apiKey in the embedding model catalog"
                  : "): replace the temporary accessKeyId, secretAccessKey and sessionToken in the"
                      + " embedding model catalog"));
    }
    if (statusCode == 401 || statusCode == 403) {
      this.invalidRequestCounter.increment();
      throw new EmbeddingProviderNonTransientException(
          "Bedrock rejected the credentials ("
              + detail
              + "): check that the IAM principal allows bedrock:InvokeModel on this model and that"
              + " access to the model is enabled in this region; a signature mismatch usually"
              + " means a wrong secretAccessKey or a skewed system clock");
    }
    if (statusCode == 424) {
      // ModelErrorException: the model failed on this request, AWS says to retry
      throw new EmbeddingProviderTransientException(
          "Model error (" + detail + ")",
          EmbeddingProviderTransientException.Reason.HTTP_NON_OK_STATUS,
          httpStatus);
    }
    if (statusCode >= 400 && statusCode < 500) {
      // e.g. 404 from an endpoint that isn't Bedrock Runtime. Retrying the identical request gets
      // the identical answer.
      this.invalidRequestCounter.increment();
      throw new EmbeddingProviderNonTransientException(
          "Got client error (" + detail + "): check modelId, region and providerEndpoint");
    }
    // 5xx: InternalServerException, ServiceUnavailableException. ModelNotReadyException is a 429
    // and retried as a rate limit above.
    throw new EmbeddingProviderTransientException(
        "Got non OK status (" + detail + ")",
        EmbeddingProviderTransientException.Reason.HTTP_NON_OK_STATUS,
        httpStatus);
  }

  /** "The provided model identifier is invalid." */
  private static boolean rejectsModelId(@Nullable String body) {
    return body != null && body.toLowerCase(Locale.ROOT).contains("model identifier");
  }

  /**
   * Titan's per-text limits: "expected maxLength: 50000, actual: 60000" (characters) and "Too many
   * input tokens" (8192 tokens).
   */
  private static Optional<TooLong> rejectedInputSize(@Nullable String body) {
    if (body == null) {
      return Optional.empty();
    }
    String lower = body.toLowerCase(Locale.ROOT);
    // "expected maxLength: 50000, actual: 60000" if Bedrock counts characters differently
    if (lower.contains("maxlength")) {
      return Optional.of(TooLong.CHARACTERS);
    }
    return lower.contains("too many input tokens") ? Optional.of(TooLong.TOKENS) : Optional.empty();
  }

  /**
   * Strip credentials from provider text. A signature-mismatch response quotes the canonical
   * request, session token included. The text is JSON, which may escape characters a secret
   * contains (a session token's '/', '+' or '='), so the secrets are matched in the text as given
   * and again after its JSON escapes are decoded; the first pass catches a secret that itself
   * holds a backslash sequence, which decoding would change.
   */
  @VisibleForTesting
  static String redact(String message, List<String> secrets) {
    return replaceSecrets(decodeJsonEscapes(replaceSecrets(message, secrets)), secrets);
  }

  private static String replaceSecrets(String text, List<String> secrets) {
    @Var String redacted = text;
    for (String secret : secrets) {
      if (!secret.isEmpty()) {
        redacted = redacted.replace(secret, REDACTED);
      }
    }
    return redacted;
  }

  /**
   * Decodes the JSON escapes of a slash, a quote, a backslash, and of printable characters given
   * as a hex code. Escaped control characters, such as a newline, stay escaped so the text remains
   * one log line.
   */
  private static String decodeJsonEscapes(String text) {
    return JSON_ESCAPE
        .matcher(text)
        .replaceAll(
            escape -> {
              String sequence = escape.group(1);
              if (sequence.length() == 1) {
                return Matcher.quoteReplacement(sequence);
              }
              char decoded = (char) Integer.parseInt(sequence.substring(1), 16);
              return decoded < 0x20 || decoded == 0x7f
                  ? Matcher.quoteReplacement(escape.group())
                  : Matcher.quoteReplacement(String.valueOf(decoded));
            });
  }

  private static HttpClient newHttpClient() {
    return HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
  }

  private void renewHttpClientIfStale() {
    long refreshMs = HTTP_CLIENT_REFRESH_INTERVAL.toMillis();
    if (System.currentTimeMillis() - this.httpClientCreatedEpochMs < refreshMs) {
      return;
    }
    synchronized (this) {
      if (System.currentTimeMillis() - this.httpClientCreatedEpochMs < refreshMs) {
        return;
      }
      replaceHttpClientLocked();
    }
  }

  private void renewHttpClientAfterConnectionFailure(Throwable cause, HttpClient culpritClient) {
    synchronized (this) {
      if (this.httpClient != culpritClient
          || System.currentTimeMillis() - this.lastConnectionFailureRenewalEpochMs
              < CONNECTION_FAILURE_RENEWAL_COOLDOWN.toMillis()) {
        return;
      }
      replaceHttpClientLocked();
      this.lastConnectionFailureRenewalEpochMs = this.httpClientCreatedEpochMs;
      LOG.warn(
          "Renewed Bedrock HttpClient for model {} after connection/TLS failure: {}",
          this.catalogModelName,
          cause.toString());
    }
  }

  private void replaceHttpClientLocked() {
    HttpClient previous = this.httpClient;
    this.httpClient = newHttpClient();
    this.httpClientCreatedEpochMs = System.currentTimeMillis();
    new OneShotSingleThreadExecutor("bedrock-http-client-shutdown-" + this.catalogModelName)
        .execute(() -> shutdownReplacedHttpClient(previous));
  }

  private static void shutdownReplacedHttpClient(HttpClient previous) {
    try {
      previous.shutdown();
      // in-flight requests finish or hit their own timeout within DEFAULT_TIMEOUT
      if (!previous.awaitTermination(DEFAULT_TIMEOUT)) {
        previous.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      previous.shutdownNow();
    }
  }

  @VisibleForTesting
  int availableInFlightPermitsForTesting() {
    return this.inFlight.availablePermits();
  }

  @VisibleForTesting
  HttpClient httpClientForTesting() {
    return this.httpClient;
  }

  @VisibleForTesting
  void renewHttpClientAfterConnectionFailureForTesting(Throwable cause, HttpClient culpritClient) {
    renewHttpClientAfterConnectionFailure(cause, culpritClient);
  }

  @VisibleForTesting
  void expireHttpClientForTesting() {
    this.httpClientCreatedEpochMs = 0;
  }

  @VisibleForTesting
  void renewHttpClientIfStaleForTesting() {
    renewHttpClientIfStale();
  }

  @VisibleForTesting
  static void injectHttpClient(BedrockClient target, HttpClient mockHttpClient) {
    HttpClient previous = target.httpClient;
    target.httpClient = mockHttpClient;
    target.httpClientCreatedEpochMs = System.currentTimeMillis();
    shutdownReplacedHttpClient(previous);
  }
}
