package com.example.demo;

import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;

import org.junit.Test;

import com.neeve.aep.AepEngine;

import com.example.demo.caller.RequestLog;
import com.example.demo.roe.StartLookups;

/**
 * RUMI-666: a service sends requests to other services without blocking, with Rumi's own request-reply, through what
 * enable_request_reply_with generated. The caller's handler sends three lookupOrder requests to the processor and a
 * charge to billing in one transaction, and returns; the processor answers two with sendReply and never answers
 * "silent". Each reply must reach the caller's generated reply handler exactly once, carrying the request id it was
 * sent with, and "silent" must time out. The caller has two targets and is a target itself (billing may call it), so
 * its engine holds four connections to one loopback namespace, which start only because each request-reply bus
 * has a user name of its own. Run in a JVM of its own (RUMI-460).
 */
public class RequestReplyTest extends AbstractTest {

    @Test
    public void aServiceSendsRequestsToTwoTargetsWithoutBlockingAndGetsTheRepliesAndATimeout() throws Throwable {
        final Properties env = new Properties();
        env.put("nv.ddl.profiles", "test");
        startApp(com.example.demo.order.processor.Main.class, "demo-order-processor-1", "demo-order-processor-1-1",
                 (Properties) env.clone());
        startApp(com.example.demo.billing.Main.class, "demo-billing-1", "demo-billing-1-1", (Properties) env.clone());
        final Object caller = startApp(com.example.demo.caller.Main.class, "demo-caller-1", "demo-caller-1-1",
                                       (Properties) env.clone());
        final AepEngine engine = engineOf(caller);
        waitFor("the caller is the primary", engine::isPrimary, 20_000);
        Thread.sleep(2_000); // let both engines join their buses

        final StartLookups start = StartLookups.create();
        start.setOrderIds("a1,a2,silent");
        engine.injectMessage(start);

        waitFor("four requests sent to two targets, three replies and one timeout: " + RequestLog.EVENTS,
                () -> count("sent ") == 3 && count("charging ") == 1 && count("reply ") == 2 && count("charged ") == 1
                    && count("timeout ") == 1, 20_000);
        Thread.sleep(1_000);
        assertEquals("each reply arrives once, though the caller has a bus to each of two targets: " + RequestLog.EVENTS,
                     2, count("reply "));
        assertEquals(1, count("charged "));

        final Map<String, String> sentIds = new HashMap<String, String>();
        for (String event : RequestLog.EVENTS) {
            final String[] p = event.split(" ");
            if (p[0].equals("sent")) {
                sentIds.put(p[1], p[2]);
            }
        }
        assertEquals("each request got an id of its own: " + sentIds, 3, new java.util.HashSet<String>(sentIds.values()).size());
        String chargeId = null;
        for (String event : RequestLog.EVENTS) {
            final String[] p = event.split(" ");
            if (p[0].equals("charging")) {
                chargeId = p[2];
            }
        }
        for (String event : RequestLog.EVENTS) {
            final String[] p = event.split(" ");
            if (p[0].equals("charged")) {
                assertEquals("billing's reply carries the charge's id", chargeId, p[2]);
            }
            if (p[0].equals("reply")) {
                assertEquals("the reply to " + p[1] + " carries the id its request went out with", sentIds.get(p[1]), p[2]);
                assertEquals("FOUND", p[3]);
                assertFalse("the processor never answers silent", p[1].equals("silent"));
            }
            if (p[0].equals("timeout")) {
                assertEquals("the timed-out request is silent's", sentIds.get("silent"), p[1]);
                assertEquals("lookupOrder", p[2]);
            }
        }
    }

    private static int count(final String prefix) {
        int n = 0;
        for (String event : new ArrayList<String>(RequestLog.EVENTS)) {
            if (event.startsWith(prefix)) {
                n++;
            }
        }
        return n;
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
}
