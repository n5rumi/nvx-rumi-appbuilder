package org.rumi.quickstart.webservice;

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.IAepApplicationStateFactory;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.aep.event.AepEngineStoppedEvent;
import com.neeve.aep.event.AepMessagingPrestartEvent;
import com.neeve.config.Config;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.server.app.annotations.AppStateFactoryAccessor;
import com.neeve.sma.MessageView;
import com.neeve.trace.Tracer;

import org.rumi.quickstart.webservice.state.Repository;

/**
 * A stateful Rumi microservice fronted by an embedded HTTP server.
 *
 * <p>Its REST endpoints (added with {@code rumi dev rest-endpoint add}) turn
 * HTTP requests into Rumi messages. One that injects into this engine via
 * {@code injectRequestAndWaitForReply} is answered here: the {@code @EventHandler} methods below
 * run on the engine thread with exclusive access to the replicated
 * {@link Repository} state, and reply via {@code sendReply}. This is the same
 * shape as the nvx-accounts service.
 */
@AppHAPolicy(value = AepEngine.HAPolicy.StateReplication)
public class Main implements AepEngineProvider {
    private static final int DEFAULT_HTTP_PORT = 8080;
    private static final String RESOURCE_PACKAGE = "org.rumi.quickstart.webservice.resources";

    private final Tracer _tracer = Tracer.get("quickstart.webservice");
    private AepEngine _engine;
    private AepMessageSender _messageSender;
    private HttpServer _httpServer;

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
        final int port = Config.getValue("quickstart.webservice.http.port", DEFAULT_HTTP_PORT);
        _httpServer = new HttpServer(port);
        _httpServer.start(this, RESOURCE_PACKAGE);
        _tracer.log("started HTTP server on port " + port, Tracer.Level.INFO);
    }

    /** Stop the embedded HTTP server when the engine stops. */
    @EventHandler
    final public void onEngineStopped(final AepEngineStoppedEvent event) throws Exception {
        if (_httpServer != null) {
            _httpServer.stop();
            _httpServer = null;
        }
    }

    // Request handlers go here. Each one takes a message declared in this
    // service's messages.xml, reads and mutates the replicated Repository via
    // _engine.getApplicationState(request), and answers a REST endpoint body
    // waiting in injectRequestAndWaitForReply with
    // _messageSender.sendReply(request, response):
    //
    //     @EventHandler
    //     final public void onMyRequest(final MyRequest request) { ... }
}
