package org.rumi.quickstart.connector;

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.server.app.annotations.AppInjectionPoint;

/**
 * The Rumi service that owns this connector's bus.
 *
 * <p>The connector itself lives in
 * {@link org.rumi.quickstart.connector.connector.Main} and is wired in
 * through a {@code connector://} bus binding in {@code config.xml}. This class is
 * the ordinary Rumi service on the other side of that bus: outbound, it publishes
 * with {@code _messageSender.sendMessageThroughBus("quickstart-connector", ...)} and the
 * connector's {@code processOutbound} receives it; inbound, whatever the connector
 * emits via {@code processInbound} arrives here as an {@code @EventHandler} call.
 *
 * <p>{@code _engine.scheduleMessage(message, delayMillis)} is how a connector
 * service gives itself a timer, since it has no external caller of its own.
 */
public class Main {
    private AepEngine _engine;
    private AepMessageSender _messageSender;

    @AppInjectionPoint
    public void setEngine(AepEngine engine) {
        _engine = engine;
    }

    @AppInjectionPoint
    public void setMessageSender(AepMessageSender messageSender) {
        _messageSender = messageSender;
    }
}
