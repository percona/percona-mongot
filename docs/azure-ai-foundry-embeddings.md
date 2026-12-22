# Using Azure AI Foundry as an Embedding Provider

`mongot`'s `OPENAI_COMPATIBLE` embedding provider (used for automatic embedding
generation with `autoEmbed` vector search indexes) can call embedding models deployed in
an Azure AI Foundry resource. This page covers the Foundry-specific setup: the endpoint,
the model name, and authentication with either an API key or Microsoft Entra ID. It
assumes you already have automatic embedding generation configured in general — see the
`embedding:` section of your `mongot.conf` and the model catalog
(`embedding-service-configs.yml`).

For a classic Azure OpenAI resource and its per-deployment URLs, see
[azure-openai-embeddings.md](azure-openai-embeddings.md).

## Supported models

- The OpenAI embedding models: `text-embedding-3-small`, `text-embedding-3-large` and
  `text-embedding-ada-002`.
- Cohere `embed-v-4-0` (see [Cohere models](#cohere-models) for its extra settings).

Other embedding models offered in Foundry have not been verified.

## 1. Create the resource and deploy a model

You need Contributor (or Cognitive Services Contributor) access on the resource group.
With the Azure CLI (for example in Azure Cloud Shell):

```shell
RG=my-foundry-rg
NAME=my-foundry      # becomes the hostname: my-foundry.openai.azure.com
LOC=eastus2

az group create -n $RG -l $LOC
az cognitiveservices account create -n $NAME -g $RG -l $LOC \
  --kind AIServices --sku S0 --custom-domain $NAME

# list the embedding models, versions and SKUs offered in this region
az cognitiveservices account list-models -n $NAME -g $RG \
  | jq '.[] | select(.name|test("embed")) | {name, format, version, sku: .skus[0].name}'

az cognitiveservices account deployment create -n $NAME -g $RG \
  --deployment-name text-embedding-3-small \
  --model-name text-embedding-3-small --model-format OpenAI --model-version 1 \
  --sku-name GlobalStandard --sku-capacity 50
```

`--kind AIServices` creates a Foundry resource. `--custom-domain` gives it the hostnames
`<name>.openai.azure.com` and `<name>.services.ai.azure.com`; either can be used below.

## 2. Endpoint and model name

Use the Azure OpenAI **v1** route:

```
https://<resource>.openai.azure.com/openai/v1/embeddings
```

Two rules apply to this route:

1. **`modelName` must equal the Azure deployment name.** mongot sends the catalog
   `modelName` as the request's `model` field, and on the v1 route Azure uses that field
   to select the deployment. A wrong name fails with HTTP 404 `DeploymentNotFound`.
   Naming the deployment after the model (as above) keeps this simple.
2. **Do not add a dated `api-version` query parameter.** The v1 route rejects it with
   HTTP 400 `API version not supported`.

## 3. Authentication

Choose one. `entraId` cannot be combined with `apiKey` or `authHeaderName`.

### API key

Get a key with `az cognitiveservices account keys list -n $NAME -g $RG`. The v1 route
accepts it either as `Authorization: Bearer <key>` (the default) or in an `api-key`
header (`authHeaderName: api-key`).

```yaml
configs:
  - modelName: text-embedding-3-small        # = Azure deployment name
    embeddingProvider: OPENAI_COMPATIBLE
    config:
      providerEndpoint: https://my-foundry.openai.azure.com/openai/v1/embeddings
      modelConfig:
        batchSize: 96
        batchTokenLimit: 120000
        outputDimensions: 1536
        quantization: float
        forwardDimensions: true
      errorHandlingConfig:
        maxRetries: 10
        initialRetryWaitMs: 200
        maxRetryWaitMs: 10000
        jitter: 0.1
      credentials:
        apiKey: "<your-foundry-key>"
        authHeaderName: api-key
```

mongot reads the catalog only at startup. After adding a model or changing its
credentials, restart mongot (`sudo systemctl restart mongot` for the packaged service).

### Microsoft Entra ID

Use Entra ID when the resource has key auth disabled (`disableLocalAuth=true`, for
example enforced by the Azure Policy "Azure AI Services resources should have key access
disabled"), or when you don't want a static key. mongot fetches an access token for the
`https://ai.azure.com/.default` scope, caches it, refreshes it before it expires, and
sends it as `Authorization: Bearer <token>`.

Whichever identity you use needs the **Cognitive Services User** role on the resource.
Assigning a role needs Owner, User Access Administrator or Role Based Access Control
Administrator on the resource or its resource group; Contributor is not enough. Without
one of those roles, ask an administrator to run:

```shell
RESOURCE_ID=$(az cognitiveservices account show -n $NAME -g $RG --query id -o tsv)
az role assignment create --assignee <principal-or-client-id> \
  --role "Cognitive Services User" --scope $RESOURCE_ID
```

Role assignments can take a few minutes to take effect. Wait for that before creating
the auto-embed index: a 401 during initial sync marks the index FAILED, and it has to be
recreated.

Replace the `credentials` block of the catalog entry with an `entraId` block of one of
these types:

**Service principal with a client secret** — works anywhere, including on-premises:

```shell
az ad sp create-for-rbac --name mongot-embeddings   # prints appId, password, tenant
```

Save the `password` value to a file owned by the user mongot runs as (`mongod` for the
packaged service: see `User=` in `mongot.service`), with mode 600 (mongot refuses a file
that group or others can read):

```shell
sudo sh -c 'umask 077; cat > /etc/mongot/entra-client-secret'   # paste the password, then Ctrl-D
sudo chown mongod: /etc/mongot/entra-client-secret              # the user mongot runs as
```

```yaml
      credentials:
        entraId:
          type: clientSecret
          tenantId: <tenant>
          clientId: <appId>
          clientSecretFile: /etc/mongot/entra-client-secret
```

**Managed identity** — mongot runs on an Azure VM with a system- or user-assigned
managed identity. No secret is configured; mongot gets the token from the instance
metadata service. Set `clientId` only for a user-assigned identity.

```yaml
      credentials:
        entraId:
          type: managedIdentity
          # clientId: <user-assigned-identity-client-id>
```

**AKS workload identity** — mongot runs in AKS with workload identity enabled (pod label
`azure.workload.identity/use: "true"` and an annotated service account). Use the values
the webhook injects as `AZURE_TENANT_ID`, `AZURE_CLIENT_ID` and
`AZURE_FEDERATED_TOKEN_FILE`:

```yaml
      credentials:
        entraId:
          type: workloadIdentity
          tenantId: <tenant>
          clientId: <client-id>
          federatedTokenFile: /var/run/secrets/azure/tokens/azure-identity-token
```

All types accept an optional `scope` (default `https://ai.azure.com/.default`). The
client secret file and the federated token file are re-read on every token refresh, so
rotating them does not need a mongot restart. Certificate credentials and sovereign
clouds are not supported.

**Rotating the client secret.** If a refresh fails, mongot keeps using the cached token
until it expires (about an hour for a client secret, up to a day for a managed identity),
so embeddings keep working even with a bad secret and only the log shows the problem.
An app registration can have two valid secrets at once, so rotate without a gap:

1. Add a new secret: `az ad app credential reset --id <appId> --append --display-name mongot-<date>`
   (prints the new `password`).
2. Write the new password to the secret file, keeping its owner and mode 600.
3. Check that the user mongot runs as can read the file and that Entra accepts the new
   secret. Don't wait for mongot to show it: mongot only fetches a token when it needs one,
   so an idle instance may not try the new secret for hours.

   ```shell
   sudo -u mongod cat /etc/mongot/entra-client-secret | tr -d '\r\n' |
     curl -s https://login.microsoftonline.com/<tenant>/oauth2/v2.0/token \
       -d grant_type=client_credentials -d client_id=<appId> \
       --data-urlencode scope=https://ai.azure.com/.default \
       --data-urlencode client_secret@- | grep -o '"access_token"\|"error_description":"[^"]*"'
   ```

   `"access_token"` means the secret works. An `Invalid client secret provided` error right
   after step 1 can mean the new secret hasn't propagated yet: retry after a minute. Once mongot fetches
   a token with the new secret, its log shows `Fetched Microsoft Entra ID token:
   type=CLIENT_SECRET`.
4. Only after step 3 printed `"access_token"`, delete the old secret:
   `az ad app credential list --id <appId>` to find its `keyId`, then
   `az ad app credential delete --id <appId> --key-id <keyId>`.

## Cohere models

Cohere `embed-v-4-0` uses the same v1 route, the same rules and the same authentication as
the OpenAI models. Three things differ:

- **Deployment.** Cohere is a partner model, sold through Azure Marketplace:

  ```shell
  az cognitiveservices account deployment create -n $NAME -g $RG \
    --deployment-name embed-v-4-0 \
    --model-name embed-v-4-0 --model-format Cohere --model-version 1 \
    --sku-name GlobalStandard --sku-capacity 50
  ```

  Set `--sku-capacity` explicitly: capacity 1 allows only 1 request per minute.
- **`input_type`.** Cohere embeds search queries and documents differently. Set
  `queryInputType` and `documentInputType` so mongot sends `input_type: query` with search
  queries and `input_type: document` when indexing. Without them Cohere embeds queries as
  documents, which can lower search quality.
- **Dimensions.** `outputDimensions` (and the index's `numDimensions`) must be 256, 512,
  1024 or 1536. Any other value fails with HTTP 422.

```yaml
configs:
  - modelName: embed-v-4-0                   # = Azure deployment name
    embeddingProvider: OPENAI_COMPATIBLE
    config:
      providerEndpoint: https://my-foundry.openai.azure.com/openai/v1/embeddings
      modelConfig:
        batchSize: 96
        batchTokenLimit: 120000
        outputDimensions: 1024
        quantization: float
        forwardDimensions: true
        queryInputType: query
        documentInputType: document
      errorHandlingConfig:
        maxRetries: 10
        initialRetryWaitMs: 200
        maxRetryWaitMs: 10000
        jitter: 0.1
      credentials:
        apiKey: "<your-foundry-key>"
        authHeaderName: api-key
```

`queryInputType` and `documentInputType` work with any `OPENAI_COMPATIBLE` model whose
server accepts an `input_type` field. mongot sends the values as written and omits the
field when they are not set.

## Troubleshooting

| Symptom | Cause and fix |
| --- | --- |
| `Authentication failed (HTTP 401): check the API key and authHeaderName ...` | Wrong key or wrong `authHeaderName`. |
| `Authentication failed (HTTP 403): check the API key ...` with `AuthenticationTypeDisabled` in the response body | Key auth is disabled on the resource (`disableLocalAuth`) — use Entra ID. |
| `Authentication failed (HTTP 401): check that the Entra ID principal has the Cognitive Services User ...` with `PermissionDenied` in the response body | The identity has no role on the resource (or it hasn't propagated yet), or `scope` is wrong. mongot already retried once with a fresh token. An index whose initial sync failed this way stays FAILED: once the role works, recreate it. |
| `Entra ID token request (type=CLIENT_SECRET) failed with HTTP 400: invalid_client ...` | Wrong or expired client secret, or wrong `clientId`/`tenantId`. The message contains Entra's `AADSTS...` code. |
| ERROR `Refreshing the Microsoft Entra ID token failed: the credentials were rejected or cannot be read. The cached token expires at ...` | The client secret or token file is wrong, unreadable or rejected by Entra (details at the end of the line). Embeddings keep working until the time shown; fix the credentials before then or embedding fails for every index using this model. |
| `Invalid entraId.clientSecretFile: ... permissions are too permissive` | `chmod 600` the secret file. |
| `Invalid entraId.clientSecretFile: cannot read ... AccessDeniedException` | The secret file is not owned by the user mongot runs as: `chown mongod:` it. |
| `Entra ID token request (type=MANAGED_IDENTITY) failed with HTTP 400 ...` | The VM has no managed identity, or `clientId` does not match a user-assigned identity. |
| `Got client error from response (check the providerEndpoint path), status code: 404` | `modelName` does not match a deployment (`DeploymentNotFound`), or the URL path is wrong. |
| `Got invalid request, fail fast and give up retries.` (HTTP 400) with `API version not supported` | Remove the `?api-version=...` query parameter from a v1 `providerEndpoint`. |
| `Got invalid request, fail fast and give up retries.` with `is not a valid output_dimension value for this model` | Cohere: use 256, 512, 1024 or 1536 for `outputDimensions` and the index's `numDimensions`. |
| HTTP 429 right after deploying a Cohere model | The deployment was created with capacity 1 (1 request per minute); redeploy with a higher `--sku-capacity`. |

## Metrics

```shell
curl -s localhost:9946/metrics | grep 'provider="OPENAI_COMPATIBLE"'
```

Useful series: `mongot_embeddingClient_inputTokenDistribution_*` (tagged by
`canonicalModel` and `workload`) and `mongot_embeddingClient_invalidRequestCounter`.
