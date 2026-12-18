package {{AppPackageName}}.{{ServicePackageName}};

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;

// @sample-begin
import {{AppPackageName}}.roe.{{ServiceClassPrefix}}EchoRequest;
import {{AppPackageName}}.roe.{{ServiceClassPrefix}}EchoResponse;
// @sample-end

/**
 * An event-sourced Rumi microservice.
 *
 * <p>Its state is ordinary Java: the fields of this class, or any objects they
 * hold. Rumi never sees that state. It replicates and logs the INBOUND
 * messages instead, and every member of the cluster runs these handlers on the
 * same messages in the same order. A backup therefore keeps its own copy of the
 * state current by processing what the primary processed, and a restarted
 * member rebuilds its state by replaying its transaction log.
 *
 * <p>That only works if a handler is deterministic: given the same state and
 * the same message, it must make the same changes and send the same messages.
 * So a handler must not read the clock ({@code System.currentTimeMillis()},
 * {@code System.nanoTime()}: use {@code _engine.getEngineTime()}), random
 * numbers, environment variables or system properties, files, databases or
 * other services. To use something like that, read it outside the handler and
 * inject it into this engine as a message ({@code _engine.injectMessage}), so
 * every member processes the same value.
 *
 * <p>Only the engine's thread may touch the state. A handler runs on it; any
 * other thread must inject a message instead of changing a field.
 */
@AppHAPolicy(value = AepEngine.HAPolicy.EventSourcing)
public class Main {
    private AepEngine _engine;
    private AepMessageSender _messageSender;
    // @sample-begin

    /**
     * The calls the {@code echo} operation has answered: this service's
     * state, a plain field. Each member counts the calls itself as it
     * processes them, so a backup's count matches its primary's.
     */
    private long _echoCount;
    // @sample-end

    /**
     * The engine, for what a handler body needs beyond its message: the
     * deterministic time ({@code getEngineTime()}), or scheduling and
     * injecting messages.
     */
    @AppInjectionPoint
    public void setEngine(AepEngine engine) {
        _engine = engine;
    }

    @AppInjectionPoint
    public void setMessageSender(AepMessageSender messageSender) {
        _messageSender = messageSender;
    }
    // @sample-begin

    /**
     * Sample request-reply operation, the {@code echo} operation in this
     * service's api.xml: counts the calls in this service's own state and
     * replies. A webservice calls it through this service's generated client,
     * after {@code rumi dev service-client add}; see the app's README.
     *
     * <p>Deterministic: the count depends only on the messages processed
     * before this one, so every member arrives at the same number. On a backup
     * the reply is not sent; only the primary's messages leave the service.
     */
    @EventHandler
    final public void on{{ServiceClassPrefix}}EchoRequest(final {{ServiceClassPrefix}}EchoRequest request) {
        _echoCount++;

        final {{ServiceClassPrefix}}EchoResponse response = {{ServiceClassPrefix}}EchoResponse.create();
        response.setEcho(request.getText());
        response.setCount(_echoCount);
        _messageSender.sendReply(request, response);
    }
    // @sample-end
    // @bare-begin

    // Your state goes here, as fields of this class:
    //
    //     private final java.util.Map<String, Long> _balances = new java.util.HashMap<>();
    //
    // and your handlers below. Each takes one message and changes the state
    // deterministically (see the class comment):
    //
    //     @EventHandler
    //     final public void onMyRequest(final MyRequest request) { ... }
    // @bare-end
}
