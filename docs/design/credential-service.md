# The credential service (RUMI-644)

Girish's decisions are on RUMI-644 (2026-12-22/23). This document records them and the design that follows from
them. What is decided by Girish is marked **(G)**; the rest is App Builder's design, open to review.

## What App Builder does, and does not

**(G)** App Builder does three things:

1. **A new service type, `credential`.** It *sources* each user's connector credentials, for every supported auth
   type, and stores them behind a simple CRUD API used by the app's admin page. The read side never returns a
   secret.
2. **Services hold and age out credentials.** A service subscribes to the connectors it uses and keeps credentials
   in memory only, dropping each when its age limit passes.
3. **An agent's turn uses its user's credentials** for the connector tools its configuration allows. The user is the
   turn's `userId` (RUMI-642).

**(G)** Sutra's, not App Builder's: the app's login, users and roles, the admin page (its UX is the user's), and
carrying the user on the app's own messages. Users are identified by a `long`, monotonically increasing.

**(G)** Later: encrypting stored credentials with an app key (RUMI-649). Until then disk encryption and SOC2 mode are
the protection for the credential service's store and transaction log.

## The auth types (G, 2026-12-23: all four in 1.0.36, ported from nvx-accounts)

| Auth type | What the user does | What the service does |
|---|---|---|
| `header`, `bearer`, `basic`, `none` | enters a key, token, or user and password | stores it; builds the header |
| `oauth_client_credentials` | enters a client id and secret (and recipe inputs, e.g. Q2's bank) | gets a token, renews it before it expires |
| `oauth_user` | signs in at the provider | authorization code with PKCE; refreshes; revokes on delete |
| `oauth_dcr` (MCP servers) | signs in | discovery, dynamic client registration, then as `oauth_user` |

## Connectors

A **connector** here is an external API or MCP server the app's users connect to (Slack, Sybill, Q2...). It is not
App Builder's `connector` *service type*; the operations say `credential connector` to keep the two apart.

The catalog lives in the credential service's module, `src/main/resources/credentials/<service>/connectors.json`, written by
`add_credential_connector` / `remove_credential_connector` and listed by `list_credential_connectors`. An entry:

```json
{ "id": "sybill", "name": "Sybill", "kind": "mcp", "url": "https://mcp.sybill.ai/mcp",
  "auth": { "type": "oauth_dcr", "scopes": ["read"] },
  "fields": [] }
```

- `kind`: `mcp` (an MCP server URL) or `rest` (a base URL).
- `fields`: what the user enters, each `{name, label, secret, goesTo}`; `goesTo` says where a value is used (the
  header, a token request parameter, a recipe input). Ported from accounts' declared per-entry fields.
- An OAuth app's own client id and secret (for `oauth_user` with a registered app) come from the credential service's
  **environment** (`clientIdEnv`, `clientSecretEnv` name the variables), never from the catalog.

## The CRUD API (ROE messages, api.xml operations of the credential service)

Every message carries `userId` (long) and `connector`. Called by the app's webservice through `add_service_client`
(the admin page's REST code), or by any service through `enable_request_reply_with`.

| Operation | Request | Reply |
|---|---|---|
| `setCredential` | `CredentialSet` (fields as JSON) | `CredentialStatus` |
| `deleteCredential` | `CredentialDelete` | `CredentialStatus` |
| `getCredentialStatus` | `CredentialStatusRequest` (connector empty = all) | `CredentialStatusList` |
| `startConnect` | `CredentialConnectStart` (redirectUri) | `CredentialConnectUrl` (authorize URL) |
| `finishConnect` | `CredentialConnectFinish` (code, state) | `CredentialStatus` |

`CredentialStatus` says set or not set, the auth type, when it expires, the scopes, and the last error. It never
carries a secret. A reply that needs an HTTP call (a token exchange) is sent from a later transaction, when the call's
result comes back as a message: **(G)** service-to-service communication is never blocking.

## Soft state on the bus (G)

- The credential service publishes `CredentialUpdate` (userId, connector, kind, url, headers, ageLimitMillis) for each
  user's credential **periodically**, **at once on a change**, and as an explicit **revocation** (`revoked=true`) on a
  delete or a failed renewal.
- **One channel per connector**, `credentials-<connector>` on the app's `<app>-credentials` bus, so a service joins
  only the connectors it uses.
- Each publish carries an **age limit** (three periods by default, never past the token's own expiry); a subscriber
  drops a credential older than that. Ageing is the backstop for a lost revocation.
- A service started or failed over has nothing until the next broadcast; the period (default 30 s) is set short
  enough for that.

## Services that use credentials

`enable_credentials(service, connectors)` (SDK `CredentialUseEditor.useCredentials`) joins the service to those channels and writes:

- `<service>.credentials.Credentials`: an in-memory cache keyed by user and connector, never replicated state.
  `Credentials.get(userId, connector)` returns the connection (URL and headers) or null when absent or aged out.
- `onCredentialUpdate` in Main, passing each update to the cache.

## Agents

An agent's configuration lists the connectors it may use and, per connector, which tools (MCP) or HTTP methods (REST)
**(G: the allow list replaces a separate read-only setting)**. The agent uses credentials too (`enable_credentials`, done by `set_agent_connections`).

At the start of each turn the agent's **connector** (the Java side that owns the agent process) looks up the turn
user's connection for each allowed connector in the in-memory cache and adds them to the turn it writes to the
process. **No Rumi message carries a secret to the agent process**: the turn message in state and in the agent's
transaction log carries only the user.

In the process:
- an `mcp` connection becomes an MCP server (HTTP, with its headers) whose allowed tools are added to the turn;
- a `rest` connection becomes a tool `call_<connector>(method, path, query, body)` limited to the allowed methods,
  sending the headers only to that connector's own URL.
- A 401 or 403 reaches the model as a tool error naming the connector and status; it is not retried.

## Secrets

**(G)** Never logged, never in traces, never returned to the browser after entry, never in exports or bundles.

- No secret is in any log line, exception message or `toString`. Errors name the connector and the status only.
- The read side of the CRUD API never returns one.
- On disk: the credential service's store, transaction log and retained outbound messages (protected by disk
  encryption until RUMI-649), and the CALLER's outbound messages for what a user enters (`CredentialSet` carries it),
  until acknowledged. Subscribers keep credentials in memory only; event-sourced services cannot be subscribers.
- Every URL the service calls is https (http only to loopback, for tests), and discovery refuses a redirect to
  another host.
