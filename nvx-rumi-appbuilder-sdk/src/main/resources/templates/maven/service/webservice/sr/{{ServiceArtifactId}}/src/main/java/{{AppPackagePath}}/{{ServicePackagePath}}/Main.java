package {{AppPackageName}}.{{ServicePackageName}};

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.IAepApplicationStateFactory;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.aep.event.AepEngineStoppedEvent;
import com.neeve.aep.event.AepMessagingPrestartEvent;
import com.neeve.cli.annotations.Configured;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.server.app.annotations.AppStateFactoryAccessor;
import com.neeve.sma.MessageView;
import com.neeve.trace.Tracer;

import {{AppPackageName}}.{{ServicePackageName}}.state.Repository;
// @sample-begin
import {{AppPackageName}}.{{ServicePackageName}}.messages.EchoRequest;
import {{AppPackageName}}.{{ServicePackageName}}.messages.EchoResponse;
// @sample-end

/**
 * A stateful Rumi microservice fronted by an embedded HTTP server.
 *
 * <p>Its REST endpoints (added with {@code rumi dev rest-endpoint add}) turn
 * HTTP requests into Rumi messages. One that injects into this engine via
 * {@code injectRequestAndWaitForReply} is answered here: the request handlers below
 * run on the engine thread, receive the replicated {@link Repository} state as
 * their second parameter, and reply via {@code sendReply}. The lifecycle
 * handlers ({@code onMessagingPrestart}, {@code onEngineStopped}) take their
 * event only. This is the same
 * shape as the nvx-accounts service.
 */
@AppHAPolicy(value = AepEngine.HAPolicy.{{ServiceHAModel}})
public class Main implements AepEngineProvider {
    private static final String RESOURCE_PACKAGE = "{{AppPackageName}}.{{ServicePackageName}}.resources";

    private final Tracer _tracer = Tracer.get("{{AppTokenName}}.{{ServicePackageName}}");
    private AepEngine _engine;
    private AepMessageSender _messageSender;
    private HttpServer _httpServer;

    /**
     * The HTTP port, injected when the app loads. It is read there and not in
     * {@link #onMessagingPrestart}, because Rumi's configuration is one per JVM:
     * when several containers share a JVM (the in-process runner, the tests),
     * the next container's startup replaces it while this engine's thread is
     * still starting up, and a read from that thread can get another
     * container's settings, so the default port (RUMI-583). Injection happens
     * while this container's own configuration is in effect.
     */
    @Configured(property = "{{AppTokenName}}.{{ServicePackageName}}.http.port", defaultValue = "{{ServiceHttpPort}}")
    private int _httpPort;

    /** Exposes the engine to the JAX-RS layer (see {@link HttpServer}). */
    @Override
    public AepEngine getEngine() {
        return _engine;
    }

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

    /** Start the embedded HTTP server once messaging is about to come up. */
    @EventHandler
    final public void onMessagingPrestart(final AepMessagingPrestartEvent event) throws Exception {
        _httpServer = new HttpServer(_httpPort);
        _httpServer.start(this, RESOURCE_PACKAGE);
        _tracer.log("started HTTP server on port " + _httpPort, Tracer.Level.INFO);
    }

    /** Stop the embedded HTTP server when the engine stops. */
    @EventHandler
    final public void onEngineStopped(final AepEngineStoppedEvent event) throws Exception {
        if (_httpServer != null) {
            _httpServer.stop();
            _httpServer = null;
        }
    }

    // @sample-begin

    /**
     * Sample request handler: runs on the engine thread, mutates replicated
     * state, and replies. The reply is correlated back to the blocked
     * {@code injectRequestAndWaitForReply} call in a REST endpoint; the app's
     * README shows the command that adds one.
     */
    @EventHandler
    final public void onEchoRequest(final EchoRequest request, final Repository repository) {
        final long count = repository.getCount() + 1;
        repository.setCount(count);

        final EchoResponse response = EchoResponse.create();
        response.setEcho(request.getText());
        response.setCount(count);
        _messageSender.sendReply(request, response);
    }
    // @sample-end
    // @bare-begin

    // Request handlers go here. Each one takes a message declared in this
    // service's messages.xml and, as its second parameter, the replicated
    // Repository it reads and mutates. It answers a REST endpoint body waiting
    // in injectRequestAndWaitForReply with _messageSender.sendReply(request, response):
    //
    //     @EventHandler
    //     final public void onMyRequest(final MyRequest request, final Repository repository) { ... }
    // @bare-end
}
