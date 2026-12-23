package {{AppPackageName}}.{{ServicePackageName}};

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.IAepApplicationStateFactory;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.aep.event.AepMessagingPrestartEvent;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.server.app.annotations.AppStateFactoryAccessor;
import com.neeve.sma.MessageView;
import com.neeve.trace.Tracer;

import {{AppPackageName}}.{{ServicePackageName}}.credentials.Catalog;
import {{AppPackageName}}.{{ServicePackageName}}.credentials.Entered;
import {{AppPackageName}}.{{ServicePackageName}}.messages.CredentialTick;
import {{AppPackageName}}.{{ServicePackageName}}.state.Repository;
import {{AppPackageName}}.{{ServicePackageName}}.state.StoredCredential;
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

    private static final Tracer TRACER = Tracer.get("credentials");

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
        for (StoredCredential stored : repository.getCredentials().values()) {
            publish(stored, false);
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
            if (problem == null && connector.isOAuth()) {
                problem = connector.authType + " is not supported by this build of the credential service";
            }
            if (problem != null) {
                status = refusal(request.getUserId(), connector.id, problem);
            }
            else {
                final StoredCredential stored = store(repository, request.getUserId(), connector, secret, "connected");
                publish(stored, false);
                status = statusOf(stored, request.getUserId(), connector.id);
            }
        }
        _messageSender.sendReply(request, status);
    }

    /** deleteCredential: forget a user's credential for a connector, and tell every service at once. */
    @EventHandler
    public void onCredentialDelete(final CredentialDelete request, final Repository repository) {
        final String key = key(request.getUserId(), request.getConnector());
        final StoredCredential stored = repository.getCredentials().remove(key);
        if (stored != null) {
            publish(stored, true);
        }
        _messageSender.sendReply(request, statusOf(null, request.getUserId(), request.getConnector()));
    }

    /** getCredentialStatus: for each connector (or the one named), whether the user has a credential. Never a secret. */
    @EventHandler
    public void onCredentialStatusRequest(final CredentialStatusRequest request, final Repository repository) {
        final ArrayNode list = JSON_NODES.arrayNode();
        final String only = request.getConnector();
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
            }
        }
        final CredentialStatusList reply = CredentialStatusList.create();
        reply.setUserId(request.getUserId());
        reply.setStatusesJson(list.toString());
        _messageSender.sendReply(request, reply);
    }

    private static final com.fasterxml.jackson.databind.node.JsonNodeFactory JSON_NODES =
        com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;

    static String key(final long userId, final String connector) {
        return userId + "/" + connector;
    }

    private StoredCredential store(final Repository repository, final long userId, final Catalog.Connector connector,
                                   final String secret, final String status) {
        final String key = key(userId, connector.id);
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
        stored.setVersion(stored.getVersion() + 1);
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
