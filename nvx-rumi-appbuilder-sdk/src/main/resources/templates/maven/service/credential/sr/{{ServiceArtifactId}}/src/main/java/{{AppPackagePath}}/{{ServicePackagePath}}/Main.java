package {{AppPackageName}}.{{ServicePackageName}};

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.IAepApplicationStateFactory;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.cli.annotations.Configured;
import com.neeve.aep.event.AepMessagingPrestartEvent;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.server.app.annotations.AppStateFactoryAccessor;
import com.neeve.sma.MessageView;
import com.neeve.trace.Tracer;

import {{AppPackageName}}.{{ServicePackageName}}.credentials.Catalog;
import {{AppPackageName}}.{{ServicePackageName}}.credentials.Entered;
import {{AppPackageName}}.{{ServicePackageName}}.credentials.McpSignIn;
import {{AppPackageName}}.{{ServicePackageName}}.credentials.OAuthClient;
import {{AppPackageName}}.{{ServicePackageName}}.credentials.ProviderHttps;
import {{AppPackageName}}.{{ServicePackageName}}.messages.CredentialCallResult;
import {{AppPackageName}}.{{ServicePackageName}}.messages.CredentialTick;
import {{AppPackageName}}.{{ServicePackageName}}.state.PendingConnect;
import {{AppPackageName}}.{{ServicePackageName}}.state.Repository;
import {{AppPackageName}}.{{ServicePackageName}}.state.StoredCredential;
import {{AppPackageName}}.roe.CredentialConnectFinish;
import {{AppPackageName}}.roe.CredentialConnectStart;
import {{AppPackageName}}.roe.CredentialConnectUrl;
import {{AppPackageName}}.roe.CredentialDelete;
import {{AppPackageName}}.roe.CredentialSet;
import {{AppPackageName}}.roe.CredentialStatus;
import {{AppPackageName}}.roe.CredentialStatusList;
import {{AppPackageName}}.roe.CredentialStatusRequest;
import {{AppPackageName}}.roe.CredentialUpdate;

/**
 * The {{ServiceDisplayName}} credential service (RUMI-644): it sources each user's connector credentials and keeps them
 * for the app's other services. Design: docs/design/credential-service.md in App Builder.
 *
 * <ul>
 * <li><b>The API</b> is the api.xml operations: {@code setCredential}, {@code deleteCredential},
 *     {@code getCredentialStatus}, {@code startConnect} and {@code finishConnect}, called by the app's admin page through
 *     its webservice. A user is a long id. <b>No reply ever carries a secret</b>: {@code CredentialStatus} says whether a
 *     credential is set, never what it is.</li>
 * <li><b>Soft state.</b> Every credential is published on its connector's channel ({@code credentials-<connector>} on
 *     the {@value #BUS} bus) every {@value #PUBLISH_INTERVAL_MILLIS} ms, at once when it changes, and as a revocation when
 *     it is deleted. Each publish carries an age limit; services using credentials keep them in memory and drop them
 *     once that has passed.</li>
 * <li><b>Never blocking.</b> A call to a provider (a token exchange or a renewal) runs off the engine thread, and its
 *     result comes back as a message; a request that waits for one is answered then.</li>
 * <li><b>Secrets</b> are in this service's state only (its store and transaction log: protect them with disk encryption
 *     until the app key, RUMI-649). They are never logged, traced or returned.</li>
 * </ul>
 */
@AppHAPolicy(value = AepEngine.HAPolicy.StateReplication)
public class Main {
    static final String SERVICE = "{{ServiceTokenName}}";
    /** The bus credentials are published on, one channel per connector. */
    public static final String BUS = "{{AppTokenName}}-credentials";
    public static final String CHANNEL_PREFIX = "credentials-";
    static final int PUBLISH_INTERVAL_MILLIS = 30000;
    /** A published credential is kept this long by a service that receives it, at most. */
    static final long AGE_LIMIT_MILLIS = 3L * PUBLISH_INTERVAL_MILLIS;

    /**
     * A connect still with the provider is kept under this prefix, beside any credential the user already has: it
     * replaces that credential only once the provider says yes, so a failed reconnect never costs a working one.
     */
    static final String STAGED = "pending:";

    /**
     * Provider calls run on this many threads, so one provider that stalls (each call can take 40 s) cannot hold up the
     * renewals and connects of every other connector (review of #66).
     */
    static final int PROVIDER_CALL_THREADS = 8;

    /** A token is renewed this long before it expires. */
    static final long RENEW_LEAD_MILLIS = 5 * 60 * 1000L;
    /** A sign-in started and not finished is forgotten after this. */
    static final long PENDING_CONNECT_MILLIS = 10 * 60 * 1000L;

    private static final Tracer TRACER = Tracer.get("credentials");

    /** Tests only (the test profile): provider calls may go to http on loopback. Read when the app loads (RUMI-583). */
    @Configured(property = "CREDENTIAL_ALLOW_LOCAL", defaultValue = "false")
    private boolean _allowLocal;

    /**
     * Provider calls run here, one at a time, never on the engine thread; each result comes back as a
     * CredentialCallResult. Not state: a call in flight when this member stops is made again by the next renewal or the
     * user's next attempt.
     */
    private final java.util.concurrent.ExecutorService _calls = java.util.concurrent.Executors.newFixedThreadPool(PROVIDER_CALL_THREADS,
        new java.util.concurrent.ThreadFactory() {
            @Override
            public Thread newThread(final Runnable runnable) {
                final Thread thread = new Thread(runnable, SERVICE + "-provider-calls");
                thread.setDaemon(true);
                return thread;
            }
        });
    /** Credentials with a renewal in flight, so a slow provider is not asked twice. In memory only. */
    private final java.util.Set<String> _renewing = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    /** Each OAuth app's own client id and secret, read from the settings the catalog names, when the app loads. */
    private final java.util.Map<String, String[]> _clients = new java.util.HashMap<String, String[]>();

    private AepEngine _engine;
    private AepMessageSender _messageSender;

    @AppStateFactoryAccessor
    public IAepApplicationStateFactory getStateFactory() {
        return new IAepApplicationStateFactory() {
            @Override
            final public Repository createState(final MessageView view) {
                return Repository.create();
            }
        };
    }

    @AppInjectionPoint
    public void setEngine(AepEngine engine) {
        _engine = engine;
    }

    @AppInjectionPoint
    public void setMessageSender(AepMessageSender messageSender) {
        _messageSender = messageSender;
        // when the app loads, while this container's settings are the ones in effect (RUMI-583): never on the engine thread
        ProviderHttps.allowLocal(_allowLocal);
        for (Catalog.Connector connector : Catalog.all()) {
            final String idName = connector.auth("clientIdEnv", null);
            if (idName != null) {
                final String secretName = connector.auth("clientSecretEnv", null);
                _clients.put(connector.id, new String[] {setting(idName), secretName == null ? null : setting(secretName)});
            }
        }
    }

    /** A setting from the app's configuration, else the environment; null when neither has it. */
    private static String setting(final String name) {
        final String value = com.neeve.config.Config.getValue(name, System.getenv(name));
        return value == null || value.isEmpty() ? null : value;
    }

    /** FirstMessage, on every start and every failover: a new primary publishes at once, then every interval. */
    @EventHandler
    public void onMessagingPrestart(final AepMessagingPrestartEvent event) {
        final CredentialTick tick = CredentialTick.create();
        tick.setIntervalMillis(PUBLISH_INTERVAL_MILLIS);
        event.setFirstMessage(tick);
    }

    @EventHandler
    public void onCredentialTick(final CredentialTick tick, final Repository repository) {
        final long now = _engine.getEngineTime();
        for (java.util.Map.Entry<String, StoredCredential> entry : repository.getCredentials().entrySet()) {
            final StoredCredential stored = entry.getValue();
            // a connect still with the provider is neither published nor renewed: it is not the user's credential yet
            if (!entry.getKey().startsWith(STAGED)) {
                publish(stored, false);
                if ("connected".equals(stored.getStatus()) && stored.getExpiresAt() > 0 && stored.getExpiresAt() - now < RENEW_LEAD_MILLIS) {
                    renew(repository, stored);
                }
            }
        }
        final java.util.List<String> expired = new java.util.ArrayList<String>();
        for (PendingConnect pending : repository.getPendingConnects().values()) {
            if (pending.getExpiresAt() < now) {
                expired.add(pending.getOauthState());
            }
        }
        for (String state : expired) {
            repository.getPendingConnects().remove(state);
        }
        final CredentialTick next = CredentialTick.create();
        next.setIntervalMillis(tick.getIntervalMillis());
        _engine.scheduleMessage(next, tick.getIntervalMillis());
    }

    /** setCredential: store what a user entered for a connector (a key, a token, a user and password). */
    @EventHandler
    public void onCredentialSet(final CredentialSet request, final Repository repository) {
        final Catalog.Connector connector = Catalog.get(request.getConnector());
        final CredentialStatus status;
        if (connector == null || request.getUserId() <= 0) {
            status = refusal(request.getUserId(), request.getConnector(), connector == null
                ? "unknown connector" : "a user id is a positive long");
        }
        else {
            String problem = null;
            String secret = null;
            try {
                secret = Entered.secretFor(connector, request.getFieldsJson());
            }
            catch (IllegalArgumentException refused) {
                problem = refused.getMessage();
            }
            if (problem != null) {
                status = refusal(request.getUserId(), connector.id, problem);
            }
            else if ("oauth_client_credentials".equals(connector.authType)) {
                // the provider decides: stored as pending, answered once the token request comes back (never blocking)
                final String staged = STAGED + key(request.getUserId(), connector.id);
                final StoredCredential stored = storeAt(repository, staged, request.getUserId(), connector, secret, "pending");
                exchangeClientCredentials(connector, stored, staged, requestorOf(request), request.getRequestId());
                status = null;
            }
            else {
                final StoredCredential stored = storeAt(repository, key(request.getUserId(), connector.id), request.getUserId(),
                                                        connector, secret, "connected");
                publish(stored, false);
                status = statusOf(stored, request.getUserId(), connector.id);
            }
        }
        if (status != null) {
            replyTo(request, status);
        }
    }

    /** deleteCredential: forget a user's credential for a connector, and tell every service at once. */
    @EventHandler
    public void onCredentialDelete(final CredentialDelete request, final Repository repository) {
        final String key = key(request.getUserId(), request.getConnector());
        repository.getCredentials().remove(STAGED + key);
        final StoredCredential stored = repository.getCredentials().remove(key);
        if (stored != null) {
            publish(stored, true);
            revokeAtProvider(repository, stored);
        }
        replyTo(request, statusOf(null, request.getUserId(), request.getConnector()));
    }

    /** getCredentialStatus: for each connector (or the one named), whether the user has a credential. Never a secret. */
    @EventHandler
    public void onCredentialStatusRequest(final CredentialStatusRequest request, final Repository repository) {
        final ArrayNode list = JSON_NODES.arrayNode();
        final String only = request.getConnector();
        int bytes = 2;
        for (Catalog.Connector connector : Catalog.all()) {
            if (only == null || only.isEmpty() || only.equals(connector.id)) {
                final CredentialStatus status = statusOf(repository.getCredentials().get(key(request.getUserId(), connector.id)),
                                                         request.getUserId(), connector.id);
                final ObjectNode entry = list.addObject();
                entry.put("connector", connector.id);
                entry.put("name", connector.name);
                entry.put("kind", connector.kind);
                entry.put("authType", connector.authType);
                entry.put("status", status.getStatus());
                entry.put("expiresAt", status.getExpiresAt());
                entry.put("scopes", status.getScopes());
                entry.put("label", status.getLabel());
                entry.put("lastError", status.getLastError());
                // one Rumi string holds 32767 bytes: whole entries only, the rest named as left out (review of #66)
                bytes += entry.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
                if (bytes > 30000) {
                    list.remove(list.size() - 1);
                    if (list.size() == 0 || !list.get(list.size() - 1).has("unlisted")) {
                        list.addObject().put("unlisted", "more connectors than fit in one reply: ask for one by name");
                    }
                }
            }
        }
        final CredentialStatusList reply = CredentialStatusList.create();
        reply.setUserId(request.getUserId());
        reply.setStatusesJson(list.toString());
        replyTo(request, reply);
    }

    // ---- sign-in at the provider (oauth_user, oauth_dcr) ------------------------------------------------------------

    /**
     * startConnect: begins a user's sign-in at the provider. The reply's authorizeUrl is where the admin page sends the
     * user's browser; the provider sends it back to {@code redirectUri} (the app's page) with a code and the state, which
     * the page passes to finishConnect. The sign-in must finish within ten minutes.
     */
    @EventHandler
    public void onCredentialConnectStart(final CredentialConnectStart request, final Repository repository) {
        final Catalog.Connector connector = Catalog.get(request.getConnector());
        final CredentialConnectUrl reply = CredentialConnectUrl.create();
        reply.setUserId(request.getUserId());
        reply.setConnector(request.getConnector());
        String problem = null;
        if (connector == null || !connector.isSignIn()) {
            problem = connector == null ? "unknown connector" : connector.id + " is connected with setCredential, not by signing in";
        }
        else if (request.getUserId() <= 0) {
            problem = "a user id is a positive long";
        }
        else if (!redirectAllowed(request.getRedirectUri())) {
            problem = "redirectUri must be an https URL (http only to localhost), with no user name, password or fragment";
        }
        else if ("oauth_user".equals(connector.authType) && client(connector)[0] == null) {
            problem = "the OAuth app's client id is not set: set " + connector.auth("clientIdEnv", "its setting") + " for this service";
        }
        if (problem != null) {
            reply.setLastError(problem);
            replyTo(request, reply);
        }
        else {
            final PendingConnect pending = PendingConnect.create();
            pending.setOauthState(OAuthClient.newState());
            pending.setUserId(request.getUserId());
            pending.setConnector(connector.id);
            pending.setVerifier(OAuthClient.newVerifier());
            pending.setRedirectUri(request.getRedirectUri());
            pending.setExpiresAt(_engine.getEngineTime() + PENDING_CONNECT_MILLIS);
            repository.getPendingConnects().put(pending.getOauthState(), pending);
            if ("oauth_dcr".equals(connector.authType)) {
                // discovery and registration are calls to the server: answered when they come back
                startDcr(repository, connector, pending, requestorOf(request), request.getRequestId());
            }
            else {
                reply.setAuthorizeUrl(OAuthClient.authorizeUrl(connector.auth("authorizeUrl", ""), client(connector)[0],
                    pending.getRedirectUri(), String.join(" ", connector.scopes()), pending.getOauthState(), pending.getVerifier(), null));
                replyTo(request, reply);
            }
        }
    }

    /** finishConnect: the provider sent the user back; the code is exchanged for tokens, and the request answered then. */
    @EventHandler
    public void onCredentialConnectFinish(final CredentialConnectFinish request, final Repository repository) {
        final PendingConnect pending = request.getOauthState() == null ? null : repository.getPendingConnects().remove(request.getOauthState());
        final Catalog.Connector connector = Catalog.get(request.getConnector());
        String problem = null;
        if (pending == null || connector == null || pending.getUserId() != request.getUserId()
            || !pending.getConnector().equals(connector.id) || pending.getExpiresAt() < _engine.getEngineTime()) {
            problem = "this sign-in is unknown or has expired: start again";
        }
        else if (request.getProviderError() != null && !request.getProviderError().isEmpty()) {
            problem = "the sign-in was refused at the provider";
        }
        else if (request.getCode() == null || request.getCode().isEmpty()) {
            problem = "the provider sent no code";
        }
        if (problem != null) {
            replyTo(request, refusal(request.getUserId(), request.getConnector(), problem));
        }
        else {
            final String staged = STAGED + key(request.getUserId(), connector.id);
            final StoredCredential stored = storeAt(repository, staged, request.getUserId(), connector, "{}", "pending");
            exchangeCode(repository, connector, stored, staged, pending, request.getCode(), requestorOf(request), request.getRequestId());
        }
    }

    /** A provider call came back: applied only to the credential version it was made for, then any waiting request is answered. */
    @EventHandler
    public void onCredentialCallResult(final CredentialCallResult result, final Repository repository) {
        if ("register".equals(result.getPurpose())) {
            finishDcrStart(repository, result);
        }
        else {
            applyCallResult(result, repository);
        }
    }

    private void applyCallResult(final CredentialCallResult result, final Repository repository) {
        final String resultKey = result.getCredentialKey();
        final boolean staged = resultKey.startsWith(STAGED);
        final String key = staged ? resultKey.substring(STAGED.length()) : resultKey;
        _renewing.remove(resultKey);
        final StoredCredential stored = repository.getCredentials().get(resultKey);
        CredentialStatus status = null;
        if (stored != null && stored.getVersion() == result.getForVersion()) {
            if ("ok".equals(result.getOutcome())) {
                final com.fasterxml.jackson.databind.node.ObjectNode secret =
                    (com.fasterxml.jackson.databind.node.ObjectNode)Entered.read(stored.getSecretJson());
                secret.setAll((com.fasterxml.jackson.databind.node.ObjectNode)Entered.read(result.getSecretJson()));
                // a staged connect that landed replaces the user's credential; a renewal updates it in place
                final StoredCredential target = staged
                    ? storeAt(repository, key, stored.getUserId(), Catalog.get(stored.getConnector()), secret.toString(), "connected")
                    : stored;
                if (staged) {
                    repository.getCredentials().remove(resultKey);
                }
                target.setSecretJson(secret.toString());
                target.setStatus("connected");
                target.setExpiresAt(result.getExpiresAt());
                target.setScopes(result.getScopes());
                target.setLastError(null);
                target.setUpdatedAt(_engine.getEngineTime());
                publish(target, false);
                status = statusOf(target, target.getUserId(), target.getConnector());
            }
            else if (staged) {
                // a connect that did not land is dropped; whatever the user had before stays as it was
                repository.getCredentials().remove(resultKey);
                status = refusal(stored.getUserId(), stored.getConnector(), result.getLastError());
            }
            else if ("rejected".equals(result.getOutcome())) {
                // a renewal the provider refused: the user must connect again; published as revoked, so no service holds it
                stored.setStatus("needs_reconnect");
                stored.setLastError(result.getLastError());
                publish(stored, true);
            }
            else {
                // an outage: the renewal is tried again at the next tick, while the token lasts
                stored.setLastError(result.getLastError());
            }
        }
        if (status == null) {
            status = statusOf(repository.getCredentials().get(key), keyUser(key), keyConnector(key));
        }
        sendReply(result.getReplyToRequestor(), result.getReplyToRequest(), status);
    }

    // ---- calls to providers, off the engine thread ----------------------------------------------------------------

    private void exchangeClientCredentials(final Catalog.Connector connector, final StoredCredential stored, final String key,
                                           final String requestor, final long requestNumber) {
        final com.fasterxml.jackson.databind.JsonNode secret = Entered.read(stored.getSecretJson());
        final long version = stored.getVersion();
        final String tokenUrl = connector.auth("tokenUrl", "");
        String scopes = String.join(" ", connector.scopes());
        String problem = null;
        if ("q2".equals(connector.auth("recipe", null))) {
            try {
                final java.util.List<String> extras = new java.util.ArrayList<String>();
                for (com.fasterxml.jackson.databind.JsonNode extra : connector.auth.path("scopeExtras")) {
                    extras.add(extra.asText());
                }
                scopes = String.join(" ", OAuthClient.q2Scopes(connector.scopes(), extras,
                    secret.path("fields").path("bank_name").asText(null), secret.path("fields").path("environment_scope").asText(null)));
            }
            catch (IllegalArgumentException refused) {
                problem = refused.getMessage();
            }
        }
        final String finalScopes = scopes;
        final String finalProblem = problem;
        final boolean svs = "svs".equals(connector.auth("tokenStyle", null));
        call(key, version, "exchange", requestor, requestNumber, new java.util.concurrent.Callable<OAuthClient.Outcome>() {
            @Override
            public OAuthClient.Outcome call() {
                return finalProblem != null ? OAuthClient.Outcome.failed(finalProblem, true)
                    : svs ? OAuthClient.svs(tokenUrl, secret.path("client_id").asText(), secret.path("client_secret").asText())
                    : OAuthClient.clientCredentials(tokenUrl, secret.path("client_id").asText(), secret.path("client_secret").asText(),
                                                    finalScopes.isEmpty() ? null : finalScopes);
            }
        });
    }

    private void exchangeCode(final Repository repository, final Catalog.Connector connector, final StoredCredential stored,
                              final String key, final PendingConnect pending, final String code, final String requestor,
                              final long requestNumber) {
        final long version = stored.getVersion();
        final String verifier = pending.getVerifier();
        final String redirectUri = pending.getRedirectUri();
        final String registration = "oauth_dcr".equals(connector.authType) ? pending.getRegistrationJson() : null;
        if (registration != null) {
            // the credential keeps the client it was issued to: its refresh and revoke must use that one
            final com.fasterxml.jackson.databind.node.ObjectNode secret =
                (com.fasterxml.jackson.databind.node.ObjectNode)Entered.read(stored.getSecretJson());
            secret.set("registration", Entered.read(registration));
            stored.setSecretJson(secret.toString());
        }
        final String[] app = signInClient(connector, registration);
        call(key, version, "connect", requestor, requestNumber, new java.util.concurrent.Callable<OAuthClient.Outcome>() {
            @Override
            public OAuthClient.Outcome call() {
                return app == null
                    ? OAuthClient.Outcome.failed("the server's registration is missing: start again", true)
                    : OAuthClient.exchangeCode(app[2], app[0], app[1], code, redirectUri, verifier, app[3], "basic".equals(app[4]));
            }
        });
    }

    /** Renews a credential whose token is about to expire: a new client-credentials token, or a refresh. */
    private void renew(final Repository repository, final StoredCredential stored) {
        final Catalog.Connector connector = Catalog.get(stored.getConnector());
        final String key = key(stored.getUserId(), stored.getConnector());
        if (connector != null && _renewing.add(key)) {
            if ("oauth_client_credentials".equals(connector.authType)) {
                exchangeClientCredentials(connector, stored, key, null, 0);
            }
            else {
                final String refreshToken = Entered.read(stored.getSecretJson()).path("refresh_token").asText(null);
                final String[] app = signInClient(connector, registrationOf(stored));
                call(key, stored.getVersion(), "refresh", null, 0, new java.util.concurrent.Callable<OAuthClient.Outcome>() {
                    @Override
                    public OAuthClient.Outcome call() {
                        return refreshToken == null || app == null
                            ? OAuthClient.Outcome.failed("no refresh token: sign in again", true)
                            : OAuthClient.refresh(app[2], app[0], app[1], refreshToken, app[3], "basic".equals(app[4]));
                    }
                });
            }
        }
    }

    /** Revokes a deleted sign-in's tokens at the provider, best effort. */
    private void revokeAtProvider(final Repository repository, final StoredCredential stored) {
        final Catalog.Connector connector = Catalog.get(stored.getConnector());
        final String[] app = connector == null || !connector.isSignIn() ? null : signInClient(connector, registrationOf(stored));
        final String revokeUrl = app == null ? null : app[5];
        if (revokeUrl != null) {
            final com.fasterxml.jackson.databind.JsonNode secret = Entered.read(stored.getSecretJson());
            final String token = secret.path("refresh_token").asText(secret.path("access_token").asText(null));
            final String hint = secret.has("refresh_token") ? "refresh_token" : "access_token";
            if (token != null) {
                _calls.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (!OAuthClient.revoke(revokeUrl, app[0], app[1], token, hint, "basic".equals(app[4]))) {
                            TRACER.log("could not revoke a deleted " + connector.id + " sign-in at the provider", Tracer.Level.WARNING);
                        }
                    }
                });
            }
        }
    }

    /**
     * Runs a provider call on the provider-call thread, and always brings an outcome back: anything it throws becomes a
     * failed outcome, so a waiting request is answered and the credential's renewal is not left marked in flight
     * (review of #66).
     */
    private void call(final String key, final long version, final String purpose, final String requestor, final long requestNumber,
                      final java.util.concurrent.Callable<OAuthClient.Outcome> work) {
        _calls.execute(new Runnable() {
            @Override
            public void run() {
                OAuthClient.Outcome outcome;
                try {
                    outcome = work.call();
                }
                catch (Throwable failed) {
                    outcome = OAuthClient.Outcome.failed("the provider call failed (" + failed.getClass().getSimpleName() + ")", false);
                }
                try {
                    inject(key, version, purpose, outcome, requestor, requestNumber, null);
                }
                catch (Throwable unsent) {
                    _renewing.remove(key);
                    TRACER.log("could not hand a " + purpose + " result for " + key + " back to the engine ["
                               + unsent.getClass().getSimpleName() + "]", Tracer.Level.SEVERE);
                }
            }
        });
    }

    /** From a provider-call thread: the outcome, back on the engine thread. The secret travels only in this private message. */
    private void inject(final String key, final long version, final String purpose, final OAuthClient.Outcome outcome,
                        final String requestor, final long requestNumber, final String registrationJson) {
        final CredentialCallResult result = CredentialCallResult.create();
        result.setCredentialKey(key);
        result.setForVersion(version);
        result.setPurpose(purpose);
        result.setOutcome(outcome.ok() ? "ok" : outcome.rejected ? "rejected" : "failed");
        if (outcome.ok()) {
            final com.fasterxml.jackson.databind.node.ObjectNode tokens = JSON_NODES.objectNode();
            tokens.put("access_token", outcome.accessToken);
            if (outcome.refreshToken != null) {
                tokens.put("refresh_token", outcome.refreshToken);
            }
            result.setSecretJson(tokens.toString());
            result.setExpiresAt(System.currentTimeMillis() + outcome.lifetimeMillis);
            result.setScopes(outcome.scopes);
        }
        else {
            result.setLastError(outcome.error);
            TRACER.log(purpose + " for " + key + " did not succeed: " + outcome.error, Tracer.Level.WARNING);
        }
        result.setReplyToRequestor(requestor);
        result.setReplyToRequest(requestNumber);
        result.setRegistrationJson(registrationJson);
        _engine.injectMessage(result);
    }

    /**
     * The OAuth client a sign-in connector uses: {client id, client secret, token URL, resource, auth method, revoke URL}.
     * oauth_user: the app's own client from its settings; oauth_dcr: the client registered with the server.
     */
    /** @param registration oauth_dcr: the registration the credential was issued under (a copy is kept with it) */
    private String[] signInClient(final Catalog.Connector connector, final String registration) {
        String[] app = null;
        if ("oauth_user".equals(connector.authType)) {
            app = new String[] {client(connector)[0], client(connector)[1], connector.auth("tokenUrl", ""), null, "basic",
                                connector.auth("revokeUrl", null)};
        }
        else if ("oauth_dcr".equals(connector.authType) && registration != null) {
            app = registeredClient(registration);
        }
        return app;
    }

    /** The registration a credential carries (oauth_dcr), or null. */
    private static String registrationOf(final StoredCredential stored) {
        final com.fasterxml.jackson.databind.JsonNode r = Entered.read(stored.getSecretJson()).path("registration");
        return r.isObject() ? r.toString() : null;
    }

    private String[] client(final Catalog.Connector connector) {
        final String[] app = _clients.get(connector.id);
        return app == null ? new String[2] : app;
    }

    private String requestorOf(final com.neeve.rog.IRogMessage request) {
        return _messageSender.isRequest(request) ? request.getMetadata().getRequestorId() : null;
    }

    static boolean redirectAllowed(final String uri) {
        boolean ok = false;
        try {
            final java.net.URI parsed = uri == null || uri.length() > 2000 ? null : new java.net.URI(uri);
            final String host = parsed == null ? null : parsed.getHost();
            ok = host != null && parsed.getRawUserInfo() == null && parsed.getRawFragment() == null
                && ("https".equals(parsed.getScheme())
                    || ("http".equals(parsed.getScheme()) && ("localhost".equals(host) || "127.0.0.1".equals(host))));
        }
        catch (java.net.URISyntaxException bad) {
            ok = false;
        }
        return ok;
    }

    private static long keyUser(final String key) {
        return Long.parseLong(key.substring(0, key.indexOf('/')));
    }

    private static String keyConnector(final String key) {
        return key.substring(key.indexOf('/') + 1);
    }

    // ---- oauth_dcr: an MCP server that registers its clients itself ----------------------------------------------

    /**
     * Starts an MCP server's sign-in: reuses this app's registration with the server when it was made for the same
     * redirect address, else discovers the server's sign-in and registers there, off the engine thread. startConnect is
     * answered when that comes back (onCredentialCallResult, purpose "register").
     */
    private void startDcr(final Repository repository, final Catalog.Connector connector, final PendingConnect pending,
                          final String requestor, final long requestNumber) {
        final String state = pending.getOauthState();
        final String kept = registration(repository, connector.id, pending.getRedirectUri());
        if (kept != null) {
            final CredentialConnectUrl reply = CredentialConnectUrl.create();
            reply.setUserId(pending.getUserId());
            reply.setConnector(connector.id);
            pending.setRegistrationJson(kept);
            reply.setAuthorizeUrl(dcrAuthorizeUrl(Entered.read(kept), pending));
            sendReply(requestor, requestNumber, reply);
        }
        else {
            final String redirectUri = pending.getRedirectUri();
            final String mcpUrl = connector.url;
            _calls.execute(new Runnable() {
                @Override
                public void run() {
                    String registered = null;
                    String problem = null;
                    try {
                        registered = McpSignIn.discoverAndRegister(mcpUrl, redirectUri, "{{AppTokenName}}").toString();
                    }
                    catch (McpSignIn.Refused refused) {
                        problem = refused.getMessage();
                    }
                    catch (RuntimeException failed) {
                        problem = "the server's sign-in could not be read";
                    }
                    final CredentialCallResult result = CredentialCallResult.create();
                    // keyed by the sign-in's state, not by a credential: none exists yet
                    result.setCredentialKey(state);
                    result.setPurpose("register");
                    result.setOutcome(problem == null ? "ok" : "rejected");
                    result.setLastError(problem);
                    result.setRegistrationJson(registered);
                    result.setReplyToRequestor(requestor);
                    result.setReplyToRequest(requestNumber);
                    _engine.injectMessage(result);
                }
            });
        }
    }

    /** A registration came back: kept for the connector, and the sign-in it was made for answered with its address. */
    private void finishDcrStart(final Repository repository, final CredentialCallResult result) {
        final PendingConnect pending = repository.getPendingConnects().get(result.getCredentialKey());
        final CredentialConnectUrl reply = CredentialConnectUrl.create();
        if (pending == null) {
            reply.setLastError("this sign-in has expired: start again");
        }
        else {
            reply.setUserId(pending.getUserId());
            reply.setConnector(pending.getConnector());
            if ("ok".equals(result.getOutcome())) {
                final {{AppPackageName}}.{{ServicePackageName}}.state.ClientRegistration kept =
                    {{AppPackageName}}.{{ServicePackageName}}.state.ClientRegistration.create();
                kept.setConnector(pending.getConnector());
                kept.setRegistrationJson(result.getRegistrationJson());
                // one per connector AND redirect address: a sign-in from another page never replaces the client others hold
                repository.getRegistrations().put(registrationKey(pending.getConnector(), pending.getRedirectUri()), kept);
                // and the sign-in keeps the client its authorize URL names: another sign-in's registration may replace the
                // shared one before this one finishes (review of #66)
                pending.setRegistrationJson(result.getRegistrationJson());
                reply.setAuthorizeUrl(dcrAuthorizeUrl(Entered.read(result.getRegistrationJson()), pending));
            }
            else {
                repository.getPendingConnects().remove(pending.getOauthState());
                reply.setLastError(result.getLastError());
            }
        }
        sendReply(result.getReplyToRequestor(), result.getReplyToRequest(), reply);
    }

    private static String dcrAuthorizeUrl(final com.fasterxml.jackson.databind.JsonNode registered, final PendingConnect pending) {
        return OAuthClient.authorizeUrl(registered.path("authorize").asText(), registered.path("client_id").asText(),
            pending.getRedirectUri(), registered.path("scope").asText(null), pending.getOauthState(), pending.getVerifier(),
            registered.path("resource").asText(null));
    }

    private static String registrationKey(final String connector, final String redirectUri) {
        return connector + "|" + redirectUri;
    }

    private static String registration(final Repository repository, final String connector, final String redirectUri) {
        final {{AppPackageName}}.{{ServicePackageName}}.state.ClientRegistration kept =
            repository.getRegistrations().get(registrationKey(connector, redirectUri));
        return kept == null ? null : kept.getRegistrationJson();
    }

    /** {client id, client secret, token URL, resource, auth method, revoke URL} of this app's registration with the server, or null. */
    private String[] registeredClient(final String json) {
        String[] app = null;
        if (json != null) {
            final com.fasterxml.jackson.databind.JsonNode r = Entered.read(json);
            app = new String[] {r.path("client_id").asText(), r.path("client_secret").asText(null), r.path("token").asText(),
                                r.path("resource").asText(null), "client_secret_basic".equals(r.path("auth_method").asText()) ? "basic" : "post",
                                r.path("revoke").asText(null)};
        }
        return app;
    }

    /**
     * Answers {@code request} only when it IS a request: sendReply on a message sent one way stops the engine (and on
     * Solace, the queued message stops it again on every start), taking every user's credentials down (review of #66).
     */
    private void replyTo(final com.neeve.rog.IRogMessage request, final com.neeve.rog.IRogMessage reply) {
        if (_messageSender.isRequest(request)) {
            _messageSender.sendReply(request, reply);
        }
        else {
            TRACER.log("a " + request.getClass().getSimpleName() + " arrived as a one-way message: it is a request of the"
                       + " credential service's API, answered only when sent as one", Tracer.Level.WARNING);
        }
    }

    private void sendReply(final String requestor, final long requestNumber, final com.neeve.rog.IRogMessage reply) {
        if (requestor != null && !requestor.isEmpty()) {
            _messageSender.sendReply(requestor, requestNumber, reply);
        }
    }

    private static final com.fasterxml.jackson.databind.node.JsonNodeFactory JSON_NODES =
        com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;

    static String key(final long userId, final String connector) {
        return userId + "/" + connector;
    }

    private StoredCredential storeAt(final Repository repository, final String key, final long userId, final Catalog.Connector connector,
                                     final String secret, final String status) {
        StoredCredential stored = repository.getCredentials().get(key);
        if (stored == null) {
            stored = StoredCredential.create();
            stored.setUserId(userId);
            stored.setConnector(connector.id);
            repository.getCredentials().put(key, stored);
        }
        stored.setAuthType(connector.authType);
        stored.setSecretJson(secret);
        stored.setStatus(status);
        stored.setLastError(null);
        stored.setUpdatedAt(_engine.getEngineTime());
        // from a counter that never goes back, so a credential deleted and made again never reuses a version an older
        // provider call still carries (review of #66)
        repository.setVersionCounter(repository.getVersionCounter() + 1);
        stored.setVersion(repository.getVersionCounter());
        return stored;
    }

    /**
     * Publishes a credential on its connector's channel: the connection (URL and headers) with its age limit, or a
     * revocation. Only a connected credential is published as usable; anything else goes out as a revocation, so a
     * service drops what it held.
     */
    private void publish(final StoredCredential stored, final boolean revoked) {
        final Catalog.Connector connector = Catalog.get(stored.getConnector());
        if (connector != null) {
            final long now = _engine.getEngineTime();
            final boolean usable = !revoked && "connected".equals(stored.getStatus())
                && (stored.getExpiresAt() == 0 || stored.getExpiresAt() > now);
            final CredentialUpdate update = CredentialUpdate.create();
            update.setUserId(stored.getUserId());
            update.setConnector(connector.id);
            update.setKind(connector.kind);
            update.setUrl(connector.url);
            update.setRevoked(!usable);
            if (usable) {
                update.setHeaders(Entered.headersFor(connector, stored.getSecretJson()));
                update.setExpiresAt(stored.getExpiresAt());
                update.setAgeLimitMillis(stored.getExpiresAt() == 0 ? AGE_LIMIT_MILLIS
                                         : Math.min(AGE_LIMIT_MILLIS, stored.getExpiresAt() - now));
            }
            try {
                _messageSender.sendMessage(BUS, CHANNEL_PREFIX + connector.id, update);
            }
            catch (RuntimeException noChannel) {
                // the connector's channel is added with the connector; never name the credential, only where it was going
                TRACER.log("could not publish on " + BUS + "/" + CHANNEL_PREFIX + connector.id + " [" + noChannel.getClass().getSimpleName()
                           + "]", Tracer.Level.WARNING);
            }
        }
    }

    private static CredentialStatus statusOf(final StoredCredential stored, final long userId, final String connector) {
        final CredentialStatus status = CredentialStatus.create();
        status.setUserId(userId);
        status.setConnector(connector);
        final Catalog.Connector known = Catalog.get(connector);
        status.setAuthType(known == null ? null : known.authType);
        if (stored == null) {
            status.setStatus("not_connected");
        }
        else {
            status.setStatus(stored.getStatus());
            status.setExpiresAt(stored.getExpiresAt());
            status.setScopes(stored.getScopes());
            status.setLabel(stored.getLabel());
            status.setLastError(stored.getLastError());
        }
        return status;
    }

    private static CredentialStatus refusal(final long userId, final String connector, final String problem) {
        final CredentialStatus status = statusOf(null, userId, connector);
        status.setStatus("refused");
        status.setLastError(problem);
        return status;
    }
}
