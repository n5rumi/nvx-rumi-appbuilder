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
public class CredentialTest extends AbstractTest {

    /**
     * RUMI-644: the credential service stores user 42's bearer token through its API (the gateway's client), publishes
     * it at once on the connector's channel, and the gateway, which uses the connector, holds it in memory as a header.
     * The status read never carries the secret. A delete is published as a revocation and the gateway drops it.
     */
    @Test
    public void aCredentialReachesTheServicesThatUseItAndNeverTheStatus() throws Throwable {
        System.setProperty("demo.gateway.http.port", "18084");
        final Properties env = new Properties();
        env.setProperty("nv.ddl.profiles", "test");
        env.setProperty("AGENT_STUB", "true");
        startApp(com.example.demo.vault.Main.class, "demo-vault-1", "demo-vault-1-1", (Properties)env.clone());
        startApp(com.example.demo.assistant.Main.class, "demo-assistant-1", "demo-assistant-1-1", (Properties)env.clone());
        startApp(com.example.demo.gateway.Main.class, "demo-gateway-1", "demo-gateway-1-1", (Properties)env.clone());
        Thread.sleep(3_000);

        final String answer = get("http://localhost:18084/credentials");
        assertEquals("stored, held as a header, never in the status, given to the agent's turn by name only, dropped on delete",
                     "connected header=true statusHasNoSecret=true agent=true dropped=true", answer);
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
