# Using Amazon Bedrock as an Embedding Provider

`mongot`'s `AWS_BEDROCK` embedding provider generates embeddings for `autoEmbed` vector
search indexes with models hosted on Amazon Bedrock, so a deployment that already runs
on AWS needs no third-party embedding service. This page covers only the
Bedrock-specific configuration. It assumes automatic embedding generation is already set
up; see the `embedding:` section of your `mongot.conf` and the model catalog
`embedding-service-configs.yml`.

## What is supported

- **Amazon Titan Text Embeddings V2** (`amazon.titan-embed-text-v2:0`), through
  Bedrock's `InvokeModel` API. Other model families on Bedrock (Cohere Embed, Amazon
  Nova, Titan G1) use different request and response formats and are not supported yet.
- `float` vectors of 256, 512 or 1024 dimensions.
- One region per catalog entry. There is no failover between regions, and Titan Text
  Embeddings V2 has no cross-region (Geo or Global) inference profile, so every request
  goes to the configured region.

mongot calls:

```
POST https://bedrock-runtime.{region}.amazonaws.com/model/{modelId}/invoke
Content-Type: application/json

{"inputText": "text to embed", "dimensions": 1024}
```

and reads the vector from the `embedding` field of the response. Requests are signed
with AWS Signature Version 4 (service name `bedrock`), or carry a Bedrock API key as a
Bearer token.

Bedrock has no OpenAI-compatible embeddings endpoint (its OpenAI-compatible surface
covers chat only), so Titan cannot be reached through the `OPENAI_COMPATIBLE` provider
without a third-party proxy in between.

## Prerequisites

1. **An AWS account with access to the model** in the region you plan to use. Check the
   model's page in the Bedrock console for that region.
2. **An IAM principal allowed to invoke it.** The minimal policy is:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Effect": "Allow",
         "Action": "bedrock:InvokeModel",
         "Resource": "arn:aws:bedrock:us-east-1::foundation-model/amazon.titan-embed-text-v2:0"
       }
     ]
   }
   ```

3. **Outbound HTTPS** from the mongot host to `bedrock-runtime.{region}.amazonaws.com`,
   or a VPC interface endpoint for Bedrock Runtime (see
   [Custom endpoints](#custom-endpoints)).
4. **A correct system clock.** SigV4 rejects requests whose timestamp is more than a few
   minutes off.

## Credentials

The `credentials` block of the catalog entry selects how requests are authenticated.
Exactly one of the three modes applies:

| `credentials` | Authentication |
| --- | --- |
| `accessKeyId` + `secretAccessKey` (+ `sessionToken`) | SigV4 with these keys. `sessionToken` is for temporary credentials and stops working when they expire. |
| `apiKey` | An [Amazon Bedrock API key](https://docs.aws.amazon.com/bedrock/latest/userguide/api-keys.html), sent as `Authorization: Bearer <key>`. No SigV4. |
| nothing (`{}` or no block) | SigV4 with the AWS default credential chain, resolved inside the mongot process. |

A credential field that is present but blank (for example a template variable that came out
empty) is rejected, and the whole catalog file fails to load. Leave the fields out to use the
default chain; a blank value never falls back to it.

The default credential chain looks, in this order, at:

1. the `aws.accessKeyId` / `aws.secretAccessKey` JVM system properties;
2. the `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` (/ `AWS_SESSION_TOKEN`) environment
   variables of the mongot process;
3. the shared credentials and config files of the mongot user (`~/.aws/credentials`,
   `~/.aws/config`, profile from `AWS_PROFILE`);
4. container credentials (ECS task role, EKS Pod Identity);
5. the EC2 instance profile, through the instance metadata service.

On AWS, prefer an IAM role (options 4 and 5) over long-lived keys in a file: there is
nothing to store or rotate, and the chain refreshes the temporary credentials itself.

Not supported: sources that need a call to AWS STS or IAM Identity Center, i.e. IAM
Roles for Service Accounts on EKS (`AWS_WEB_IDENTITY_TOKEN_FILE`), `role_arn` /
`source_profile` and SSO profiles in `~/.aws/config`. mongot does not ship the SDK
modules they require. On EKS use Pod Identity instead of IRSA.

If you do put keys in the catalog, it holds a secret: make the file readable only by the
`mongot` user. A catalog entry with only one half of the key pair, or with both `apiKey`
and a key pair, is rejected when the catalog is loaded.

Rotating static keys, or replacing a `sessionToken` that expired:

- **Credentials file** (`~/.aws/credentials`, `~/.aws/config`): edit the file, no restart
  needed. The SDK reads it again on every credentials lookup, and mongot looks
  credentials up for every batch. This holds for credentials only: a region taken from
  `~/.aws/config` is kept until mongot restarts (see below).
- **Environment variables**: the environment of a running process can't change, so
  update the service's environment and restart mongot.

Until then mongot keeps retrying rather than failing the index, because it can't tell
an expired token from the default chain apart from a role whose credentials are being
refreshed; the logs show `AWS credentials expired`.

Credentials are looked up on the first embedding request, not at startup, so mongot
starts normally on a host without AWS access; the missing credentials are reported when
an index first uses the model.

If the default chain finds nothing, mongot keeps retrying for 5 minutes, because the
instance metadata service or a container credentials endpoint may still be starting.
After that the index fails with the reason. Once a lookup has succeeded, a later failure
(an instance metadata or network outage) is treated as temporary and retried for as long
as it lasts: indexing waits at its checkpoint and catches up afterwards, and the index is
not marked failed. Watch the logs and the `embeddingBatchErrors` and
`embeddingProviderErrors` metrics (see
[Metrics](#metrics)) to notice such an outage. The flip side: if you take the
credentials away from a running mongot, it keeps retrying until it is restarted.

The default-chain region is different: it is retried the same way until the first lookup
succeeds, but then it is kept until mongot restarts, so changing `AWS_REGION` or the
region in `~/.aws/config` takes a restart.

## Region

`modelConfig.region` selects the endpoint and the SigV4 signing scope. When it is
omitted, mongot takes the region from the `aws.region` system property, the `AWS_REGION`
environment variable, `~/.aws/config`, or the EC2 instance metadata, in that order.
Setting it in the catalog is the least surprising option.

The region becomes part of the endpoint host name, so it must look like an AWS region
name (`us-east-1`, `eu-central-2`, `us-gov-west-1`, `cn-north-1`). Anything else is
rejected when the catalog is loaded, and a region from `AWS_REGION` or a profile that
isn't one fails the index without sending anything.

When the Bedrock host for the region doesn't resolve, mongot can't tell a DNS outage from
a region that doesn't exist, so it goes by the name:

- A commercial or GovCloud region the bundled AWS SDK knows (`us-east-1` and the other
  regions that existed when the SDK was released): a DNS outage. It is retried for as long
  as it lasts and the index waits at its checkpoint. The one exception is `ap-east-1`,
  which has no Bedrock host at all; the error message says so, but the index keeps waiting
  rather than failing.
- Any other name, such as a typo (`eu-centrl-1`), a region newer than the SDK (the bundled
  SDK 2.22.9 doesn't know `mx-central-1`, `ap-southeast-5` or `ap-southeast-7`, among
  others), or a China or ISO region, or a European Sovereign Cloud region such as
  `eusc-de-east-1` (their hosts may not be under `amazonaws.com`; use `providerEndpoint`):
  retried for 5 minutes, then the index fails with `Cannot resolve bedrock-runtime.… for Bedrock
  model …: check that region … exists`. If the host has answered since mongot started,
  the failure is treated as an outage instead. That memory doesn't survive a restart, so a
  DNS outage longer than 5 minutes right after a restart fails indexes on such a region.

The region belongs under `modelConfig`. A `region` placed directly under `config` is
accepted by the catalog parser but not used by this provider.

## Catalog entry

Add an entry to the model catalog (`embedding-service-configs.yml`, or your own file
referenced via `embedding.modelConfigFile`). A commented copy of this example ships in
the default catalog:

```yaml
configs:
  - modelName: titan-embed-text-v2
    embeddingProvider: AWS_BEDROCK
    config:
      modelConfig:
        modelId: amazon.titan-embed-text-v2:0
        region: us-east-1
        batchSize: 8
        batchTokenLimit: 65536
        outputDimensions: 1024
        quantization: float
      errorHandlingConfig:
        maxRetries: 10
        initialRetryWaitMs: 500
        maxRetryWaitMs: 30000
        jitter: 0.1
      credentials:
        accessKeyId: "<your-aws-access-key-id>"
        secretAccessKey: "<your-aws-secret-access-key>"
```

To use an IAM role instead, drop the `credentials` block. Restart mongot after editing
the catalog.

### Fields

| Field | Required | Meaning |
| --- | --- | --- |
| `modelName` | yes | The name `autoEmbed` index definitions reference (and the `canonicalModel` metrics tag). mongot lowercases it. |
| `modelConfig.modelId` | no | Bedrock model id (`amazon.titan-embed-text-v2:0`) or its ARN. Defaults to `modelName`, which Bedrock does not know as an id, so set it. An id that names another Bedrock model (`amazon.titan-embed-text-v1`, `cohere.embed-…`, `amazon.nova-…`) is rejected when the catalog is loaded, and so is a `modelName` that names one when a workload has no `modelId` to use instead. |
| `modelConfig.region` | no | AWS region name of the endpoint, e.g. `us-east-1`. Defaults to the AWS default region chain (see [Region](#region)). |
| `modelConfig.outputDimensions` | no | Must be 256, 512 or 1024; any other value is rejected when the catalog is loaded. Defaults to 1024, Titan's own default. Only the default for an index that doesn't set `numDimensions`; an index that sets it gets that size. |
| `modelConfig.batchSize` | no | Titan embeds one text per call, so mongot sends a batch as this many **concurrent** requests (default 8). Must be positive. Raise it for faster initial syncs if your Bedrock quota allows; lower it if you see throttling. |
| `modelConfig.batchTokenLimit` | no | Estimated-token cap for one batch (default 65536). Must be positive. |
| `modelConfig.normalize` | no | Sent only when set; Titan normalizes vectors by default. |
| `modelConfig.quantization` | no | Only `float` is accepted; any other value is rejected when the catalog is loaded. An index that asks for another quantization is rejected when it is created. |
| `credentials.*` | no | See [Credentials](#credentials). |
| `providerEndpoint` | no | Replaces the base URL of the endpoint (see [Custom endpoints](#custom-endpoints)). |

A Bedrock entry that fails any of these checks is not skipped on its own: the whole file
it is in is rejected, with the reason in the mongot log. What happens next depends on
where the file comes from:

- the catalog bundled into mongot (`Failed to parse embedding configuration`), or a file
  set with `embedding.modelConfigFile` (`Failed to load embedding configuration from
  explicit modelConfigFile …`): no embedding model, Voyage included, is usable until it
  is fixed;
- a file passed with the `mongot.embeddingModelConfigFile` system property (`Failed to
  load embedding configuration from on-disk catalog …; falling back to the bundled
  catalog`): mongot uses the bundled catalog instead, so its models keep working but your
  Bedrock entry is missing.

Per-workload overrides (`query`, `collectionScan`, `changeStream`) accept `modelConfig`
and `credentials` blocks just like the other providers. For example, you can lower
`batchSize` for `changeStream`, or use a separate principal for query traffic. A
workload's `credentials` override replaces the base `credentials` entirely.

### Long texts

Titan Text Embeddings V2 takes at most **8,192 tokens and 50,000 characters** per text,
both limits apply
([Amazon Titan Text Embeddings models](https://docs.aws.amazon.com/bedrock/latest/userguide/titan-embedding-models.html)).
AWS doesn't say what happens past them; Bedrock answers with HTTP 400
`ValidationException` and does not truncate the text.

- A text over 50,000 characters is not sent at all.
- A text within 50,000 characters but over 8,192 tokens is sent, since only Bedrock can
  count tokens, and Bedrock rejects it.

Either way only that document is affected, the rest of the batch is embedded and the
index keeps building. The cost:

- The document is indexed without a vector for that field, so `$vectorSearch` on it
  never returns the document.
- It is not retried. It stays without a vector until the document is updated with a
  shorter text.
- mongot's indexing logs `No embedding for <text> due to error: …` at most once a
  minute, with the text itself in the line. Keep that in mind if the field holds
  sensitive data.

To notice it, watch `inputTooLongCounter` (see [Metrics](#metrics)) or the warning
logged at most once a minute:
`N text(s) for Bedrock model … broke Amazon Titan Text Embeddings V2 input limits since
the last report: … Last seen in index … on db.collection.`

If your documents can be that long, split the text into chunks before storing it, e.g.
by section or paragraph, and embed the chunks.

Any other `ValidationException` is about the request itself (for example a `modelId`
that points to a model expecting a different request body) and would hit every text, so
it fails the index instead of leaving it built without vectors.

## Index definition

Reference the catalog `modelName` from an `autoEmbed` field. `numDimensions` may be left
out, and then defaults to `outputDimensions` (1024 unless set). When it is set, it wins:
it is what Titan receives as `dimensions`, so it must be 256, 512 or 1024 whatever
`outputDimensions` says. `createSearchIndex` rejects any other value, and any
`quantization` other than `float`:

```javascript
db.movies.createSearchIndex("plot_titan", "vectorSearch", {
  fields: [
    { type: "autoEmbed", path: "plot", model: "titan-embed-text-v2", modality: "text",
      numDimensions: 1024, similarity: "cosine" }
  ]
});
```

Then query it with `$vectorSearch` using a text `query`, the same as with any other
auto-embedding provider.

## Custom endpoints

Set `providerEndpoint` to send requests to a host other than the public regional
endpoint. It must be a full `https://` (or `http://`) URL; a bare host name, or a URL with
a query (`?…`), a fragment (`#…`) or user info (`user@host`), is rejected.
mongot appends `/model/{modelId}/invoke` to it, keeping any port or path prefix:

- **VPC interface endpoint** (AWS PrivateLink):
  `https://vpce-0123456789abcdef-abcdefgh.bedrock-runtime.us-east-1.vpce.amazonaws.com`
- **FIPS endpoint**: `https://bedrock-runtime-fips.us-east-1.amazonaws.com`
- **Another partition**, e.g. China: `https://bedrock-runtime.cn-north-1.amazonaws.com.cn`

SigV4 still needs the region the endpoint belongs to, so keep `modelConfig.region` set.

The global `embedding.providerEndpoint` setting in `mongot.conf` applies to Voyage
models only and does not affect these entries.

## Throughput and quotas

Bedrock enforces per-account requests-per-minute and tokens-per-minute quotas for each
model and region. Because Titan takes a single text per request, an initial sync of a
large collection issues one request per document field, `batchSize` of them at a time
per batch. Several batches run in parallel (one per embedding thread), but mongot keeps
at most 64 requests in flight per model and workload, however large `batchSize` is. If
the sync runs into `ThrottlingException`, mongot backs off and retries per
`errorHandlingConfig`; lower `batchSize` or ask AWS for a quota increase if that happens
constantly. `rpsPerProvider` and `advancedConfigs.autoEmbedding.materializedView.embeddingProviderRpsLimit`
count batches, not individual Bedrock requests.

A batch is retried as a whole: when one of its requests is throttled, the texts that did
get a vector are sent again on the next attempt and count against the quota (and the
bill) again. Under sustained throttling a smaller `batchSize` wastes less.

## Troubleshooting

| Symptom | Cause and fix |
| --- | --- |
| `modelId … is not supported: only Amazon Titan Text Embeddings V2 …` (catalog load) | `modelId` names another Bedrock model. Use `amazon.titan-embed-text-v2:0`. |
| `No AWS credentials found for Bedrock model …` | The catalog entry has no credentials and the default chain found none. Attach an IAM role, export `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` for the mongot service, or set `credentials` in the catalog. The message lists why each source came up empty. Retried for 5 minutes before the index fails (see [Credentials](#credentials)). |
| `AWS credential lookup for Bedrock model … failed after it had worked` | The default chain found credentials earlier but can't refresh them now, e.g. instance metadata or the container credentials endpoint is down. Retried until it recovers; the index waits. |
| `No AWS region configured for Bedrock model …` | Set `modelConfig.region`, or `AWS_REGION` in mongot's environment. Retried like the credentials lookup above. |
| `region must be an AWS region name such as us-east-1` (catalog load) | Fix `modelConfig.region`. |
| `Region '…' for Bedrock model … is not an AWS region name` | `AWS_REGION` or the AWS profile holds something else. The index fails. |
| `Cannot resolve bedrock-runtime.… for Bedrock model …: DNS or network trouble on the mongot host, or no Bedrock in this region` | DNS doesn't work on the mongot host, or the region has no Bedrock host (`ap-east-1`). Retried for as long as it lasts; see [Region](#region). |
| `Cannot resolve bedrock-runtime.… for Bedrock model …: check that region … exists` | The region doesn't exist (a typo such as `eu-centrl-1`), or DNS doesn't work. Retried for 5 minutes before the index fails; see [Region](#region). |
| `Bedrock rejected the credentials (HTTP 403 AccessDeniedException …)` | The principal lacks `bedrock:InvokeModel` on the model, or the account has no access to the model in that region. |
| `Bedrock rejected the credentials (HTTP 403 InvalidSignatureException …)` | Wrong `secretAccessKey`, or the system clock is skewed. |
| `Bedrock rejected the credentials (HTTP 403 UnrecognizedClientException …)` | Wrong `accessKeyId`, a missing or stale `sessionToken`, or an invalid `apiKey`. |
| `AWS credentials expired (HTTP 403 ExpiredTokenException …)` | Temporary credentials ran out. With an IAM role mongot retries and picks up fresh ones. With a `sessionToken` or a short-term `apiKey` in the catalog the index fails: replace them and restart mongot. With a `sessionToken` in the credentials file it keeps retrying until you update the file; in the environment, until you update it and restart mongot. |
| `Bedrock does not know the model (HTTP 400 ValidationException …)` | Unknown `modelId` (Bedrock answers "The provided model identifier is invalid"), or the model isn't offered in that region. The index fails. |
| `Bedrock rejected the request (HTTP 400 ValidationException …)` | Bedrock refused the request itself, not one text: e.g. `modelId` is a provisioned throughput or application inference profile ARN for a model with a different request body (Titan G1 answers "extraneous key [dimensions]"; a plain id of another model is rejected when the catalog loads), or the model can't be invoked on demand in that region. The index fails. |
| `numDimensions N for autoEmbed path … is not supported by model …` (`createSearchIndex`) | Use 256, 512 or 1024. |
| `quantization … for autoEmbed path … is not supported by model …` (`createSearchIndex`) | Use `float`, or leave `quantization` out. |
| `… produces 256, 512 or 1024 dimensions, but the index asks for N`, `… supports only float embeddings` | An index created before mongot checked these at creation. Recreate it. |
| `Invalid Bedrock request for model …: … contains whitespace or control characters` | A key or token has a line break or other control character, often from copying it; the message names the field. Wrong but well-formed keys get a 403 instead. |
| `Invalid Bedrock endpoint for model …` | `providerEndpoint` isn't a full `http(s)://` URL, or it has a query (`?…`), a fragment (`#…`) or user info (`user@host`). |
| `Got client error (HTTP 404 …)` | The request reached something that isn't Bedrock Runtime; check `providerEndpoint`. |
| `Text is N characters, over the 50000-character limit …; not sent to Bedrock` | The text is too long; see [Long texts](#long-texts). That document gets no vector, the rest are unaffected. |
| `Text is over the 8192-token limit of Amazon Titan Text Embeddings V2 (HTTP 400 ValidationException)`, or `… 50000-character limit …` | Bedrock rejected one text as too long; see [Long texts](#long-texts). The character variant is rare, since mongot holds back texts over 50,000 characters itself. That document gets no vector, the rest are unaffected. |
| `Embedding provider rate limit exceeded, retry later` | Bedrock quota hit (`ThrottlingException`, `ServiceQuotaExceededException`). Retried with backoff; lower `batchSize` if it persists. Bedrock's own answer is logged at most once a minute as `Bedrock throttled N request(s) for model …`. |
| `Model timeout (HTTP 408 …)`, `Model error (HTTP 424 …)`, `HTTP 5xx` | Service-side trouble. Retried with backoff per `errorHandlingConfig`. |
| `returned N-dimensional vectors but the index expects M` | The endpoint answered with a vector of the wrong size; it is probably not Titan Text Embeddings V2. |

The error messages above carry only the HTTP status and Bedrock's error type, because
they reach `$vectorSearch` users and the index status, and Bedrock's answer can name the
AWS account, role and instance (an access-denied answer quotes the caller's ARN). Bedrock's
answer itself is logged as `Bedrock answered N request(s) for model … with HTTP … since
the last report, latest: … Response body: …`: the first answer of each kind (HTTP status
and error type, and for a 400 whether the model is unknown or the request was rejected) at
once, then at most once a minute per kind; past 32 kinds the rest share one line. Texts
over Titan's limits are reported by the too-long summary instead. Secret keys, session
tokens and API keys are stripped from it before it is logged, also where the JSON escapes
their characters (`\/`, `\u003d`), and it is cut to 500 characters.

## Metrics

Embedding traffic is tagged `provider="AWS_BEDROCK"`:

```bash
curl -s localhost:9946/metrics | grep 'provider="AWS_BEDROCK"'
```

Client metrics (prefix `embeddingClient`, tagged `provider`, `canonicalModel` and
`workload`):

| Metric | Counts |
| --- | --- |
| `embeddingProviderErrors` | Failed batch attempts that will be retried: throttling, timeouts, 5xx, network errors. Tags `exceptionType`, `reason` (e.g. `rate_limit_exceeded`, `http_non_ok_status`, `http_io_exception`), `errorCode` (HTTP status, `429` for throttling, `408` for timeouts, `none` without one), `rebatchAttempt`, `inferenceCloud` and `inferenceGeography`. Failed credentials and region lookups show up as `reason="unknown"`, `errorCode="none"`; a Bedrock host that doesn't resolve as `reason="http_io_exception"`, `errorCode="none"`. Same name and tags as the Voyage counter. |
| `inputTooLongCounter` | Texts over Titan's limits, by `limit`: `characters` (not sent) or `tokens` (rejected by Bedrock). See [Long texts](#long-texts). |
| `invalidRequestCounter` | Requests rejected for non-retryable reasons (4xx). |
| `inputTokenDistribution` | Tokens Bedrock counted (`inputTextTokenCount`) per batch, including the requests that succeeded in a batch that failed and is retried. |

`failedRequestsByReason` (tagged `provider`, `canonicalModel`, `workload`, `reason`)
counts embedding calls that still failed after all retries. For Bedrock, failures that
are not retried at all (rejected credentials, unknown model) carry `reason="unknown"`;
the log has the details.

To alert on an index that is stuck retrying (credentials outage, throttling, Bedrock
errors), watch the indexing-side metrics, which are not tagged by provider:
`embeddingBatchErrors` counts failed embedding batches by `exceptionType` and `reason`,
and `embeddingBatchErrorsLastEventEpochSeconds` holds the time of the latest one:

```bash
curl -s localhost:9946/metrics | grep embeddingBatchErrors
```
