package {{AppPackageName}}.{{ServicePackageName}};

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.aep.event.AepEngineStoppedEvent;
import com.neeve.aep.event.AepMessagingPrestartEvent;
import com.neeve.cli.annotations.Configured;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.trace.Tracer;

// @sample-begin
import {{AppPackageName}}.{{ServicePackageName}}.messages.EchoRequest;
import {{AppPackageName}}.{{ServicePackageName}}.messages.EchoResponse;
// @sample-end

/**
 * An event-sourced Rumi microservice fronted by an embedded HTTP server.
 *
 * <p>Its REST endpoints (added with {@code rumi dev rest-endpoint add}) turn
 * HTTP requests into Rumi messages. One that injects into this engine via
 * {@code injectRequestAndWaitForReply} is answered here: the request handlers
 * below run on the engine thread, change this service's state and reply via
 * {@code sendReply}.
 *
 * <p>The state is ordinary Java, the fields of this class. Rumi never sees it:
 * it replicates and logs the inbound messages, and every member of the cluster
 * runs these handlers on the same messages in the same order, so a backup keeps
 * its own copy current and a restarted member rebuilds its state by replaying
 * its log. A handler must therefore be deterministic: no clock (use
 * {@code _engine.getEngineTime()}), no random numbers, no environment, files,
 * databases or calls to other services. A REST endpoint is where such things
 * belong: it runs on an HTTP thread, can read whatever it likes, and puts what it
 * read INTO the message it injects, so every member processes the same value.
 * Only the engine's thread may touch the state.
 */
@AppHAPolicy(value = AepEngine.HAPolicy.EventSourcing)
public class Main implements AepEngineProvider {
    private static final String RESOURCE_PACKAGE = "{{AppPackageName}}.{{ServicePackageName}}.resources";

    private final Tracer _tracer = Tracer.get("{{AppTokenName}}.{{ServicePackageName}}");
    private AepEngine _engine;
    private AepMessageSender _messageSender;
    private HttpServer _httpServer;
    // @sample-begin

    /** The echo requests answered: this service's state, a plain field (see the class comment). */
    private long _echoCount;
    // @sample-end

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
     * Sample request handler: runs on the engine thread, counts the request in
     * this service's state, and replies. The reply is correlated back to the
     * blocked {@code injectRequestAndWaitForReply} call in a REST endpoint; the
     * app's README shows the command that adds one. Deterministic: the count
     * depends only on the requests processed before this one.
     */
    @EventHandler
    final public void onEchoRequest(final EchoRequest request) {
        _echoCount++;

        final EchoResponse response = EchoResponse.create();
        response.setEcho(request.getText());
        response.setCount(_echoCount);
        _messageSender.sendReply(request, response);
    }
    // @sample-end
    // @bare-begin

    // Your state goes here, as fields of this class, and your request
    // handlers below. Each one takes a message declared in this service's
    // messages.xml, changes the state deterministically (see the class
    // comment), and answers a REST endpoint body waiting in
    // injectRequestAndWaitForReply with _messageSender.sendReply(request, response):
    //
    //     @EventHandler
    //     final public void onMyRequest(final MyRequest request) { ... }
    // @bare-end
}
