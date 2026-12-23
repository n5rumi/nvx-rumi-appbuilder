package com.example.demo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.function.BooleanSupplier;

import org.junit.Test;

/**
 * RUMI-591: every service in an app that has an agent can call it, with no wiring of its own. The gateway's
 * {@code /agent-calls} endpoint (added by the gate's driver) calls the assistant through its engine with the
 * generated {@code AgentCalls.ask}: the stub's 40000-character answer arrives in pieces and must come back whole,
 * and a call to an agent that does not exist must time out rather than hang.
 */
public class AgentCallerTest extends AbstractTest {

    @Test
    public void aWebserviceCallsAnAgentThroughItsEngine() throws Throwable {
        System.setProperty("demo.gateway.http.port", "18083");
        final Properties env = new Properties();
        env.setProperty("nv.ddl.profiles", "test");
        env.setProperty("AGENT_STUB", "true");
        final Object assistant = startApp(com.example.demo.assistant.Main.class, "demo-assistant-1", "demo-assistant-1-1", (Properties)env.clone());
        final com.neeve.aep.AepEngine a = engineOf(assistant);
        waitFor("the assistant is primary", a::isPrimary, 20_000);
        startApp(com.example.demo.order.processor.Main.class, "demo-order-processor-1", "demo-order-processor-1-1", (Properties)env.clone());
        startApp(com.example.demo.gateway.Main.class, "demo-gateway-1", "demo-gateway-1-1", (Properties)env.clone());
        Thread.sleep(3_000);

        final String answer = get("http://localhost:18083/agent-calls");
        assertEquals("the long answer came back whole, and the call to no agent timed out", "ok 40000 true | timeout", answer);

        // RUMI-642: the agent asks an engine. The gateway calls the assistant, whose turn asks the processor's lookupOrder
        // with ask_engine; the processor answers with sendReply, and its LookupOrderReply comes back through the agent.
        final String engine = get("http://localhost:18083/agent-engine");
        assertTrue("the engine's reply reached the agent's tool call and came back: " + engine,
                   engine.startsWith("ok engine order-processor (ok):") && engine.contains("FOUND (verbose)") && engine.contains("o7"));
    }

    private static String get(final String url) throws Exception {
        final HttpURLConnection c = (HttpURLConnection)new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(60000);
        final int code = c.getResponseCode();
        final StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(code < 400 ? c.getInputStream() : c.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line);
            }
        }
        assertEquals("GET " + url + " (body=" + sb + ")", 200, code);
        return sb.toString();
    }

    private static com.neeve.aep.AepEngine engineOf(final Object main) throws Exception {
        final java.lang.reflect.Field f = main.getClass().getDeclaredField("_engine");
        f.setAccessible(true);
        return (com.neeve.aep.AepEngine)f.get(main);
    }

    private static void waitFor(final String what, final BooleanSupplier condition, final long millis) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + millis;
        boolean met = condition.getAsBoolean();
        while (!met && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
            met = condition.getAsBoolean();
        }
        assertTrue("timed out waiting: " + what, met);
    }
}
