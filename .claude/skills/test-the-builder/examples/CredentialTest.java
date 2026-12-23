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
        // a stub token endpoint on loopback (the test profile lets the credential service reach it over http)
        final com.sun.net.httpserver.HttpServer provider = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 18099), 0);
        final String good = "Basic " + java.util.Base64.getEncoder().encodeToString("app:s3cret".getBytes(StandardCharsets.US_ASCII));
        provider.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            final boolean ok = good.equals(exchange.getRequestHeaders().getFirst("Authorization"));
            final byte[] body = (ok ? "{\"access_token\":\"cc-1\",\"token_type\":\"bearer\",\"expires_in\":3600}"
                                    : "{\"error\":\"invalid_client\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(ok ? 200 : 401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        provider.start();
        try {
            System.setProperty("demo.gateway.http.port", "18084");
            final Properties env = new Properties();
            env.setProperty("nv.ddl.profiles", "test");
            env.setProperty("AGENT_STUB", "true");
            startApp(com.example.demo.vault.Main.class, "demo-vault-1", "demo-vault-1-1", (Properties)env.clone());
            startApp(com.example.demo.assistant.Main.class, "demo-assistant-1", "demo-assistant-1-1", (Properties)env.clone());
            startApp(com.example.demo.gateway.Main.class, "demo-gateway-1", "demo-gateway-1-1", (Properties)env.clone());
            Thread.sleep(3_000);

            // a key the user enters: stored, held by the gateway as a header, never in the status, given to the agent's
            // turn by header name only, and dropped on delete
            assertEquals("connected header=true statusHasNoSecret=true agent=true dropped=true", get("http://localhost:18084/credentials"));
            // client credentials: the provider's token held as a header; a reconnect with a wrong secret is refused and
            // the working token kept
            assertEquals("connected token=true wrongSecret=refused kept=true", get("http://localhost:18084/credentials-oauth"));
        }
        finally {
            provider.stop(0);
        }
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
