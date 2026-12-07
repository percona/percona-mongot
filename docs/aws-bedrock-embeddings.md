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

Credentials are looked up on the first embedding request, not at startup, so mongot
starts normally on a host without AWS access; the missing credentials are reported when
an index first uses the model.

If the default chain finds nothing, mongot keeps retrying for 5 minutes, because the
instance metadata service or a container credentials endpoint may still be starting.
After that the index fails with the reason. Once a lookup has succeeded, a later failure
(an instance metadata or network outage) is treated as temporary and retried for as long
as it lasts: indexing waits at its checkpoint and catches up afterwards, and the index is
not marked failed. Watch the logs and the `embeddingBatchErrors` metric (see
[Metrics](#metrics)) to notice such an outage. The flip side: if you take the
credentials away from a running mongot, it keeps retrying until it is restarted. The
region lookup behaves the same way.

## Region

`modelConfig.region` selects the endpoint and the SigV4 signing scope. When it is
omitted, mongot takes the region from the `aws.region` system property, the `AWS_REGION`
environment variable, `~/.aws/config`, or the EC2 instance metadata, in that order.
Setting it in the catalog is the least surprising option.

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
| `modelConfig.modelId` | no | Bedrock model id (`amazon.titan-embed-text-v2:0`) or its ARN. Defaults to `modelName`, which Bedrock does not know as an id, so set it. An id that names another Bedrock model (`amazon.titan-embed-text-v1`, `cohere.embed-…`, `amazon.nova-…`) is rejected when the catalog is loaded. |
| `modelConfig.region` | no | AWS region of the endpoint. Defaults to the AWS default region chain (see [Region](#region)). |
| `modelConfig.outputDimensions` | no, but set it | Must be 256, 512 or 1024; any other value is rejected when the catalog is loaded. Index definitions take `numDimensions` from it: without it, an index that doesn't set `numDimensions`, `quantization` and `similarity` itself fails with `numDimensions cannot be resolved from model config`. The index's `numDimensions` must match it. |
| `modelConfig.batchSize` | no | Titan embeds one text per call, so mongot sends a batch as this many **concurrent** requests (default 8). Must be positive. Raise it for faster initial syncs if your Bedrock quota allows; lower it if you see throttling. |
| `modelConfig.batchTokenLimit` | no | Estimated-token cap for one batch (default 65536). |
| `modelConfig.normalize` | no | Sent only when set; Titan normalizes vectors by default. |
| `modelConfig.quantization` | no | Only `float` is supported. |
| `credentials.*` | no | See [Credentials](#credentials). |
| `providerEndpoint` | no | Replaces the base URL of the endpoint (see [Custom endpoints](#custom-endpoints)). |

Per-workload overrides (`query`, `collectionScan`, `changeStream`) accept `modelConfig`
and `credentials` blocks just like the other providers. For example, you can lower
`batchSize` for `changeStream`, or use a separate principal for query traffic. A
workload's `credentials` override replaces the base `credentials` entirely.

### Input limits

Titan Text Embeddings V2 accepts up to 8192 tokens (50,000 characters) per text and
does **not** truncate: a longer text is rejected with a `ValidationException`. Because
every text is its own request, only that document fails to embed; the rest of the batch
is unaffected.

Any other `ValidationException` is about the request itself (for example a `modelId`
that points to a model expecting a different request body) and would hit every text, so
it fails the index instead of leaving it built without vectors.

## Index definition

Reference the catalog `modelName` from an `autoEmbed` field; `numDimensions` must match
`outputDimensions`. It is the index's `numDimensions` that is sent to Titan as
`dimensions`, so an index with any value other than 256, 512 or 1024 fails to build:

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
endpoint. It must be a full `https://` (or `http://`) URL; a bare host name is rejected.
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
constantly. `rpsPerProvider` and `embedding.embeddingProviderRpsLimit` count batches,
not individual Bedrock requests.

## Troubleshooting

| Symptom | Cause and fix |
| --- | --- |
| `modelId … is not supported: only Amazon Titan Text Embeddings V2 …` (catalog load) | `modelId` names another Bedrock model. Use `amazon.titan-embed-text-v2:0`. |
| `No AWS credentials found for Bedrock model …` | The catalog entry has no credentials and the default chain found none. Attach an IAM role, export `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` for the mongot service, or set `credentials` in the catalog. The message lists why each source came up empty. Retried for 5 minutes before the index fails; retried indefinitely if credentials were found earlier (see [Credentials](#credentials)). |
| `No AWS region configured for Bedrock model …` | Set `modelConfig.region`, or `AWS_REGION` in mongot's environment. Retried like the credentials lookup above. |
| `Bedrock rejected the credentials (HTTP 403 AccessDeniedException …)` | The principal lacks `bedrock:InvokeModel` on the model, or the account has no access to the model in that region. |
| `Bedrock rejected the credentials (HTTP 403 InvalidSignatureException …)` | Wrong `secretAccessKey`, or the system clock is skewed. |
| `Bedrock rejected the credentials (HTTP 403 UnrecognizedClientException …)` | Wrong `accessKeyId`, a missing or stale `sessionToken`, or an invalid `apiKey`. |
| `AWS credentials expired (HTTP 403 ExpiredTokenException …)` | Temporary credentials ran out. With an IAM role mongot retries and picks up fresh ones. With a `sessionToken` in the catalog the index fails: replace the three values and restart mongot. |
| `Bedrock does not know the model (HTTP 400 ValidationException …)` | Unknown `modelId` (Bedrock answers "The provided model identifier is invalid"), or the model isn't offered in that region. The index fails. |
| `Bedrock rejected the request (HTTP 400 ValidationException …)` | Bedrock refused the request itself, not one text: e.g. `modelId` is a model with a different request body (Titan G1 answers "extraneous key [dimensions]"), or the model can't be invoked on demand in that region. The index fails. |
| `… produces 256, 512 or 1024 dimensions, but the index asks for N` | The index's `numDimensions` isn't one Titan supports. Recreate the index. |
| `Invalid Bedrock endpoint for model …` | `providerEndpoint` isn't a full `http(s)://` URL, or `region` / `modelId` contain characters that can't form one. |
| `Got client error (HTTP 404 …)` | The request reached something that isn't Bedrock Runtime; check `providerEndpoint`. |
| `Got invalid request … (HTTP 400 ValidationException …)` | The text is longer than 8192 tokens / 50,000 characters (`Too many input tokens`, `expected maxLength: 50000`). Reported per document: that document gets no embedding, the rest are unaffected. |
| `Rate limit exceeded (HTTP 429 ThrottlingException …)` | Bedrock quota hit. Retried with backoff; lower `batchSize` if it persists. |
| `Model timeout (HTTP 408 …)`, `Model error (HTTP 424 …)`, `HTTP 5xx` | Service-side trouble. Retried with backoff per `errorHandlingConfig`. |
| `returned N-dimensional vectors but the index expects M` | The endpoint answered with a vector of the wrong size; it is probably not Titan Text Embeddings V2. |

Secret keys, session tokens and API keys are stripped from Bedrock's error text before
it is logged.

## Metrics

Embedding traffic is tagged `provider="AWS_BEDROCK"`:

```bash
curl -s localhost:9946/metrics | grep 'provider="AWS_BEDROCK"'
```

`mongot_embeddingClient_invalidRequestCounter` counts requests rejected for
non-retryable reasons (4xx). `inputTokenDistribution` records the tokens Bedrock counted
(`inputTextTokenCount`) per batch.

To alert on an index that is stuck retrying (credentials outage, throttling, Bedrock
errors), watch the indexing-side metrics, which are not tagged by provider:
`embeddingBatchErrors` counts failed embedding batches by `exceptionType` and `reason`,
and `embeddingBatchErrorsLastEventEpochSeconds` holds the time of the latest one:

```bash
curl -s localhost:9946/metrics | grep embeddingBatchErrors
```
