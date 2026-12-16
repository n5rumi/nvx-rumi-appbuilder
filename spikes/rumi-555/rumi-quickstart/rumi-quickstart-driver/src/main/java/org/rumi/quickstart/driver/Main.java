package org.rumi.quickstart.driver;

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.server.app.annotations.AppInjectionPoint;

/**
 * A stateless Rumi driver: a source service that originates messages into the
 * system rather than reacting to them.
 *
 * <p>Drivers are not clusterable and hold no replicated state. Publish with
 * {@code _messageSender.sendMessage(...)} to put a message on the app's bus, or
 * {@code sendMessageThroughBus(busName, ...)} to target a specific bus. Work
 * that must not block the engine thread belongs on a thread of your own.
 *
 * <p>Methods annotated {@code @Command} are exposed as runtime admin commands,
 * which is the usual way to give an operator a handle to start and stop
 * whatever this driver drives.
 */
public class Main {
    private AepEngine _engine;
    private AepMessageSender _messageSender;

    @AppInjectionPoint
    final public void setEngine(AepEngine engine) {
        _engine = engine;
    }

    @AppInjectionPoint
    public void setMessageSender(AepMessageSender messageSender) {
        _messageSender = messageSender;
    }
}
