package org.rumi.quickstart;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.Test;

import org.rumi.quickstart.assistant.Main;
import org.rumi.quickstart.assistant.connector.Agent;
import org.rumi.quickstart.assistant.state.Repository;
import org.rumi.quickstart.roe.AgentRequest;

/**
 * RUMI-555 / RUMI-559, question 2 of the ack chain: when the connector receives a storage
 * transaction's outbound (AgentStored), is that transaction's state ALREADY on the backup?
 *
 * <p>Primary and backup run in this JVM. At the instant each AgentStored reaches the connector, and
 * before any ack is released, the hook reads the BACKUP's replicated Repository.storedCount. It must
 * already count that event. Also checks that only the primary opened the connector (one process).
 */
public class ClusterAckChainSpikeTest extends AbstractTest {

    @Test
    public void storedOutboundMeansTheBackupAlreadyHasTheState() throws Throwable {
        final Properties env = new Properties();
        env.setProperty("nv.ddl.profiles", "test");
        env.setProperty("AGENT_BRIDGE",
                        new File(getProjectBaseDirectory(), "../rumi-quickstart-assistant/src/main/python/agent_bridge.py").getCanonicalPath());
        env.setProperty("AGENT_STUB", "true");
        env.setProperty("AGENT_ACKCHAIN", "true");
        env.setProperty("SERVICE_CLUSTERING_ENABLED", "true");

        final Main primary = startApp(Main.class, "quickstart-assistant-1", "quickstart-assistant-1-1", (Properties)env.clone());
        waitFor("1-1 is primary", () -> primary.getEngine().isPrimary(), 20_000);
        final Main backup = startApp(Main.class, "quickstart-assistant-1", "quickstart-assistant-1-2", (Properties)env.clone());
        Thread.sleep(3_000); // let the backup join and initialize from the primary
        assertTrue("1-2 is NOT primary", !backup.getEngine().isPrimary());
        assertEquals("only the primary opened the connector, so only one agent process runs", 1, Agent.opens.get());

        // Stores persist across runs under target/testbed, so measure from a baseline, never from zero.
        final Repository before = backup.getEngine().getApplicationState(0);
        final int baseline = before == null ? 0 : before.getStoredCount();
        // At each AgentStored, before any ack: the backup's replicated count must include it AND no later one
        // (the bridge waits for each stored ack before producing the next event).
        final List<String> observations = new CopyOnWriteArrayList<String>();
        Agent.onStored = k -> {
            final Repository state = backup.getEngine().getApplicationState(0);
            final int onBackup = state == null ? -1 : state.getStoredCount();
            observations.add(k + ":" + onBackup);
        };

        final String session = UUID.randomUUID().toString();
        final AgentRequest request = AgentRequest.create();
        request.setAgentName("assistant");
        request.setSessionId(session);
        request.setTurnId("t1");
        request.setRequester("cluster-ack-chain-test");
        request.setPrompt("replicate me");
        primary.getEngine().injectMessage(request);

        waitFor("reply published", () -> Main.published.stream().anyMatch(l -> l.startsWith("reply|" + session + "|t1|ok|")), 20_000);
        waitFor("3 AgentStored observed", () -> observations.size() == 3, 5_000);
        System.out.println("CLUSTER opens=" + Agent.opens.get() + " baseline=" + baseline + " observations (k:backupStoredCount)=" + observations);

        for (String o : observations) {
            final String[] kv = o.split(":");
            assertEquals("when AgentStored #" + kv[0] + " reached the connector, the backup had exactly that many stored",
                         baseline + Integer.parseInt(kv[0]), Integer.parseInt(kv[1]));
        }
        Agent.onStored = null;
        cleanup();
    }

    private static void waitFor(final String what, final java.util.function.BooleanSupplier condition, final long millis) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + millis;
        boolean met = condition.getAsBoolean();
        while (!met && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            met = condition.getAsBoolean();
        }
        assertTrue("timed out waiting for: " + what, met);
    }
}
