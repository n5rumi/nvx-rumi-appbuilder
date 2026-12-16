package org.rumi.quickstart;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.junit.Test;


/**
 * RUMI-556 spike: two agents in one app, addressed by name over the bus.
 *
 * <ul>
 * <li>Each agent learns the other (name and purpose) from AgentBroadcast.</li>
 * <li>Each asks the other over the "agents" channel; each receives ONLY the request addressed to it.</li>
 * <li>Notifications and the reply come back ONLY to the agent that asked ("agent-replies", keyed by requester).</li>
 * </ul>
 */
public class AgentRoutingSpikeTest extends AbstractTest {

    @Test
    public void agentsReceiveOnlyWhatIsAddressedToThem() throws Throwable {
        System.setProperty("agent.broadcast.millis", "500");
        final Properties env = new Properties();
        env.setProperty("nv.ddl.profiles", "test");
        env.setProperty("AGENT_BRIDGE",
                        new File(getProjectBaseDirectory(), "../rumi-quickstart-assistant/src/main/python/agent_bridge.py").getCanonicalPath());
        env.setProperty("AGENT_STUB", "true");
        for (String trace : new String[] { "nv.aep.msg.trace", "nv.aep.sno.trace" }) { // core's diagnostics
            if (System.getProperty(trace) != null) {
                env.setProperty("x.env." + trace, System.getProperty(trace));
                env.setProperty(trace, System.getProperty(trace));
            }
        }
        if (System.getProperty("dupcheck") != null) {
            env.setProperty("SERVICE_PERFORM_DUP_CHECKING", System.getProperty("dupcheck"));
        }

        final org.rumi.quickstart.assistant.Main assistant =
            startApp(org.rumi.quickstart.assistant.Main.class, "quickstart-assistant-1", "quickstart-assistant-1-1", (Properties)env.clone());
        final org.rumi.quickstart.researcher.Main researcher =
            startApp(org.rumi.quickstart.researcher.Main.class, "quickstart-researcher-1", "quickstart-researcher-1-1", (Properties)env.clone());

        System.out.println("SNO-AFTER-START assistant out=" + assistant.getEngine().getStats().getOutboundSequenceNumber()
                           + " stable=" + assistant.getEngine().getStats().getOutboundStableSequenceNumber());
        Thread.sleep(2_000);
        System.out.println("FIRSTMSG assistant " + org.rumi.quickstart.assistant.Main.events + " | researcher " + org.rumi.quickstart.researcher.Main.events);
        System.out.println("DUPS dropped as duplicates after 2 s: assistant=" + assistant.getEngine().getStats().getNumDupMsgsRcvd()
                           + " researcher=" + researcher.getEngine().getStats().getNumDupMsgsRcvd());
        // 1. Discovery by AgentBroadcast.
        waitFor("each agent learned the other from AgentBroadcast",
                () -> org.rumi.quickstart.assistant.Main.peers.containsKey("researcher")
                      && org.rumi.quickstart.researcher.Main.peers.containsKey("assistant"), 10_000);

        // 2. Each asks the other, over the bus.
        assistant.getEngine().injectMessage(ask(org.rumi.quickstart.assistant.messages.AskPeer.create(), "researcher", "r1", "what changed in 4.0?"));
        researcher.getEngine().injectMessage(askR(org.rumi.quickstart.researcher.messages.AskPeer.create(), "assistant", "a1", "summarise it"));

        waitFor("assistant got the researcher's reply to r1",
                () -> has(org.rumi.quickstart.assistant.Main.events, "gotReply|researcher|r1|ok|"), 20_000);
        waitFor("researcher got the assistant's reply to a1",
                () -> has(org.rumi.quickstart.researcher.Main.events, "gotReply|assistant|a1|ok|"), 20_000);
        Thread.sleep(500); // let any stray message arrive before asserting its absence

        final List<String> a = List.copyOf(org.rumi.quickstart.assistant.Main.events);
        final List<String> r = List.copyOf(org.rumi.quickstart.researcher.Main.events);
        System.out.println("ROUTING assistant events=" + a);
        System.out.println("ROUTING researcher events=" + r);
        System.out.println("ROUTING peers: assistant knows " + org.rumi.quickstart.assistant.Main.peers
                           + ", researcher knows " + org.rumi.quickstart.researcher.Main.peers);

        assertEquals("the assistant received exactly the one request addressed to it",
                     List.of("received|a1|from=researcher"), only(a, "received|"));
        assertEquals("the researcher received exactly the one request addressed to it",
                     List.of("received|r1|from=assistant"), only(r, "received|"));
        assertTrue("nothing misrouted to the assistant", only(a, "misrouted|").isEmpty());
        assertTrue("nothing misrouted to the researcher", only(r, "misrouted|").isEmpty());
        assertTrue("the assistant got replies only for what IT asked (r1)",
                   only(a, "gotReply|").stream().allMatch(e -> e.startsWith("gotReply|researcher|r1|")));
        assertTrue("the researcher got replies only for what IT asked (a1)",
                   only(r, "gotReply|").stream().allMatch(e -> e.startsWith("gotReply|assistant|a1|")));
        assertEquals("the asker also got the turn's two notifications", 2, only(a, "gotNotification|researcher|r1|").size());
        System.out.println("SNO-BEFORE-STOP assistant out=" + assistant.getEngine().getStats().getOutboundSequenceNumber()
                           + " stable=" + assistant.getEngine().getStats().getOutboundStableSequenceNumber()
                           + " | researcher last broadcast sno received from assistant=" + org.rumi.quickstart.researcher.Main.lastBroadcastSnoReceived);
        cleanup();
    }

    private static org.rumi.quickstart.assistant.messages.AskPeer ask(final org.rumi.quickstart.assistant.messages.AskPeer ask,
                                                                     final String peer, final String turnId, final String prompt) {
        ask.setPeerName(peer);
        ask.setSessionId(UUID.randomUUID().toString());
        ask.setTurnId(turnId);
        ask.setPrompt(prompt);
        return ask;
    }

    private static org.rumi.quickstart.researcher.messages.AskPeer askR(final org.rumi.quickstart.researcher.messages.AskPeer ask,
                                                                       final String peer, final String turnId, final String prompt) {
        ask.setPeerName(peer);
        ask.setSessionId(UUID.randomUUID().toString());
        ask.setTurnId(turnId);
        ask.setPrompt(prompt);
        return ask;
    }

    private static boolean has(final java.util.Collection<String> events, final String prefix) {
        return events.stream().anyMatch(e -> e.startsWith(prefix));
    }

    private static List<String> only(final List<String> events, final String prefix) {
        return events.stream().filter(e -> e.startsWith(prefix)).collect(Collectors.toList());
    }

    private static void waitFor(final String what, final BooleanSupplier condition, final long millis) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + millis;
        boolean met = condition.getAsBoolean();
        while (!met && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            met = condition.getAsBoolean();
        }
        assertTrue("timed out waiting for: " + what, met);
    }
}
