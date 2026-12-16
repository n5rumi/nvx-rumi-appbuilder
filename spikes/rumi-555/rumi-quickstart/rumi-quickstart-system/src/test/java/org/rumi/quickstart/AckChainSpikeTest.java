package org.rumi.quickstart;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Properties;
import java.util.UUID;

import org.junit.Test;

import org.rumi.quickstart.assistant.Main;
import org.rumi.quickstart.assistant.connector.Agent;
import org.rumi.quickstart.roe.AgentRequest;

/**
 * RUMI-555 / RUMI-559, question 1 of the ack chain: is a storage transaction's outbound message
 * released while an EARLIER transaction's outbound ack is still held, or does the engine deadlock?
 *
 * <p>The connector holds the ack of the transaction that sent the AgentTurn (T0). Each agent event
 * then starts a storage transaction (T1..Tn) that stores it and sends AgentStored back through the
 * connector. If those outbounds reach the connector while T0 is still held, there is no deadlock,
 * and the connector releases T0 once the turn's final result is stored.
 */
public class AckChainSpikeTest extends AbstractTest {

    @Test
    public void storageOutboundsAreReleasedWhileTheTurnAckIsHeld() throws Throwable {
        final Properties env = new Properties();
        env.setProperty("nv.ddl.profiles", "test");
        env.setProperty("AGENT_BRIDGE",
                        new File(getProjectBaseDirectory(), "../rumi-quickstart-assistant/src/main/python/agent_bridge.py").getCanonicalPath());
        env.setProperty("AGENT_STUB", "true");
        final boolean chain = !Boolean.getBoolean("ackchain.off");
        env.setProperty("AGENT_ACKCHAIN", String.valueOf(chain));
        final Main main = startApp(Main.class, "quickstart-assistant-1", "quickstart-assistant-1-1", env);

        final String session = UUID.randomUUID().toString();
        final AgentRequest request = AgentRequest.create();
        request.setAgentName("assistant");
        request.setSessionId(session);
        request.setTurnId("t1");
        request.setRequester("ack-chain-test");
        request.setPrompt("hold the line");
        // The engine acks an injected message when ITS transaction (T0) completes.
        final long[] t0CompletedAt = { 0 };
        main.getEngine().injectMessage(request, new com.neeve.event.IEventAcknowledger() {
            @Override
            public void ack() {
                t0CompletedAt[0] = System.nanoTime();
            }
        });

        final long deadline = System.currentTimeMillis() + 20_000;
        boolean replied = false;
        while (!replied && System.currentTimeMillis() < deadline) {
            replied = Main.published.stream().anyMatch(l -> l.startsWith("reply|" + session + "|t1|ok|"));
            if (!replied) {
                Thread.sleep(50);
            }
        }
        // Give the final AgentStored a moment to reach the connector after the reply was published.
        final long settle = System.currentTimeMillis() + 5_000;
        while (Agent.heldReleased.get() == 0 && System.currentTimeMillis() < settle) {
            Thread.sleep(50);
        }
        final long t0Wait = System.currentTimeMillis() + 5_000;
        while (t0CompletedAt[0] == 0 && System.currentTimeMillis() < t0Wait) {
            Thread.sleep(20);
        }
        System.out.println("ACKCHAIN chain=" + chain + " T0 completed " + rel(t0CompletedAt[0]) + ", first AgentStored " + rel(Agent.firstStoredAt)
                           + ", held ack released " + rel(Agent.heldReleasedAt) + " (ms after first AgentStored)");
        if (chain) { // the contrast run (-Dackchain.off=true) only observes
            assertTrue("T0 completed", t0CompletedAt[0] != 0);
            assertTrue("T0 completed only AFTER the connector released its held ack", t0CompletedAt[0] >= Agent.heldReleasedAt);
            System.out.println("ACKCHAIN storedWhileHeld=" + Agent.storedWhileHeld.get() + " heldReleased=" + Agent.heldReleased.get()
                               + " published=" + Main.published);

            assertTrue("the turn completed (no deadlock): a reply was published within 20 s", replied);
            assertEquals("the FIRST storage transaction's outbound reached the connector while T0's ack was held (no deadlock)",
                         1, Agent.storedWhileHeld.get());
            assertEquals("T0's held ack was released exactly once, by the first storage transaction's outbound",
                         1, Agent.heldReleased.get());
        }
        cleanup();
    }

    private static String rel(final long nanos) {
        return nanos == 0 ? "never" : String.format("%+.1f", (nanos - Agent.firstStoredAt) / 1e6);
    }
}
