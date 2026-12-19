package com.example.demo;

import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

import com.neeve.aep.AepEngine;

/**
 * RUMI-597. Runs an event-sourced app: the ledger processor as a primary and a backup, and the gateway webservice.
 *
 * <p>In both modes the gateway calls the ledger's lookupAccount operation through the ledger's client: the operation,
 * its handler (which takes the message only) and the client were all added by builder operations.
 *
 * <p>With samples (-Dexpect.samples=true) it also calls both sample echoes, each counting in plain Java state, and then
 * reads the BACKUP's own count. Event sourcing replicates the inbound messages, not the state, so the backup's count
 * matches the primary's only if it processed the same messages: the whole of the model, in one assertion.
 */
public class EventSourcingTest extends AbstractTest {

    @Test
    public void eventSourcedServicesRunAndTheBackupReplays() throws Throwable {
        final boolean samples = Boolean.getBoolean("expect.samples");
        System.setProperty("demo.gateway.http.port", "18084");
        final Properties env = new Properties();
        env.put("nv.ddl.profiles", "test");
        final Properties clustered = (Properties) env.clone();
        clustered.setProperty("SERVICE_CLUSTERING_ENABLED", "true");

        final Object primary = startApp(com.example.demo.ledger.Main.class, "demo-ledger-1", "demo-ledger-1-1", (Properties) clustered.clone());
        waitFor("ledger 1-1 is the primary", () -> engineOf(primary).isPrimary(), 20_000);
        final Object backup = startApp(com.example.demo.ledger.Main.class, "demo-ledger-1", "demo-ledger-1-2", (Properties) clustered.clone());
        Thread.sleep(3_000); // let the backup join and initialise
        assertFalse("ledger 1-2 is the backup", engineOf(backup).isPrimary());
        startApp(com.example.demo.gateway.Main.class, "demo-gateway-1", "demo-gateway-1-1", env);
        Thread.sleep(3_000); // let the embedded HTTP server bind

        final String account = get("http://localhost:18084/accounts/a1");
        assertTrue("the builder-added handler answered through the client: " + account, account.contains("\"status\":\"OPEN\""));
        assertTrue(account, account.contains("\"accountId\":\"a1\""));

        final Field echoCount = echoCountField();
        assertEquals("the sample's state field is in the samples scaffold only", samples, echoCount != null);
        if (samples) {
            final String g1 = get("http://localhost:18084/gateway/echo?text=hi");
            final String g2 = get("http://localhost:18084/gateway/echo?text=there");
            assertTrue(g2, g2.contains("\"echo\":\"there\""));
            assertEquals("the webservice counts in its own state", countOf(g1) + 1, countOf(g2));

            long last = 0;
            for (int i = 1; i <= 3; i++) {
                final String l = get("http://localhost:18084/ledger/echo?text=x" + i);
                assertTrue(l, l.contains("\"echo\":\"x" + i + "\""));
                last = countOf(l);
                assertEquals("the ledger counts its calls", i, last);
            }
            final long expected = last;
            assertEquals("the primary's own count", expected, echoCount.getLong(primary));
            waitFor("the backup replayed every call (" + expected + ")", () -> echoCount.getLong(backup) == expected, 10_000);
        }
    }

    private static Field echoCountField() {
        Field field = null;
        try {
            field = com.example.demo.ledger.Main.class.getDeclaredField("_echoCount");
            field.setAccessible(true);
        } catch (NoSuchFieldException absent) {
            field = null;
        }
        return field;
    }

    private static AepEngine engineOf(final Object app) throws Exception {
        final Field f = app.getClass().getDeclaredField("_engine");
        f.setAccessible(true);
        return (AepEngine) f.get(app);
    }

    private static void waitFor(final String what, final Callable<Boolean> condition, final long millis) throws Exception {
        final long deadline = System.currentTimeMillis() + millis;
        boolean met = Boolean.TRUE.equals(condition.call());
        while (!met && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
            met = Boolean.TRUE.equals(condition.call());
        }
        assertTrue("timed out waiting for: " + what, met);
    }

    private static String get(final String url) throws Exception {
        final HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(5000);
        c.setReadTimeout(35000);
        final int code = c.getResponseCode();
        final StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(code < 400 ? c.getInputStream() : c.getErrorStream()))) {
            String l;
            while ((l = r.readLine()) != null) sb.append(l);
        }
        assertEquals("HTTP 200 from " + url + " (body=" + sb + ")", 200, code);
        return sb.toString();
    }

    private static long countOf(final String json) {
        final Matcher m = Pattern.compile("\"count\"\\s*:\\s*(\\d+)").matcher(json);
        assertTrue("count present in " + json, m.find());
        return Long.parseLong(m.group(1));
    }
}
