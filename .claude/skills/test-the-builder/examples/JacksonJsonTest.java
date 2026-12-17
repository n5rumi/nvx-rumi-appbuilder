package com.example.demo;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import org.junit.Test;

import com.example.demo.roe.JsonProbe;
import com.example.demo.roe.ProbeLeg;
import com.example.demo.roe.ProbeSide;

/**
 * RUMI-581: the Jackson a generated app RUNS, and what Rumi's JSON looks like on it.
 *
 * <p>Runs in the -system module on purpose: that module's classpath is what the XAR and the in-process runner use,
 * and it is the one RUMI-569 missed (it resolved Jersey's 2.15.3 while the webservice module showed the pin).
 * The app's parent pom now pins one Jackson for every module, which moves the Rumi kernel (it declares 2.12.7.1)
 * onto that version too, so this also checks that the kernel's JSON still reads and writes the same:
 * an exact text comparison for a message with an enum, an embedded entity, arrays and binary data, and a round
 * trip of a large binary field (Jackson 2.15+ limits the size of a string it reads).
 *
 * <p>The gate passes {@code -Dexpected.jackson.version} (the App Builder REST service's {@code jackson.version}).
 * {@code JsonProbe}, {@code ProbeLeg} and {@code ProbeSide} are added to the shared ROE model by the gate's driver.
 */
public class JacksonJsonTest {

    /**
     * JsonProbe as Rumi 4.0.669 writes it on the kernel's own Jackson (core 2.12.7, databind 2.12.7.1), captured
     * 2026-12-17. 2.12.7, Jersey's 2.15.3 and 2.18.11 produced byte-identical text. A change here is a change in what Rumi's JSON looks like to anyone
     * reading it (transaction-log tools, a REST client), so it must be a decision, never a side effect of a bump.
     */
    private static final String EXPECTED_JSON = "{\"count\":42,\"live\":true,\"side\":\"Sell\",\"probeId\":\"p-1\",\"leg\":{\"px\":101.25,\"qty\":300,\"venue\":\"XNAS\"},\"legs\":[{\"px\":101.5,\"qty\":100,\"venue\":\"ARCA\"},{\"px\":101.0,\"qty\":200,\"venue\":\"BATS\"}],\"tags\":[\"a\",\"b\"],\"blob\":\"AAEC/w==\"}";

    private static final String[] JACKSON = { "jackson-core", "jackson-annotations", "jackson-databind" };

    @Test
    public void everyJacksonModuleIsOneVersionAndThereIsOneCopyOfEach() throws IOException {
        final String expected = System.getProperty("expected.jackson.version");
        final List<String> seen = new ArrayList<>();
        for (String artifact : JACKSON) {
            final String resource = "META-INF/maven/com.fasterxml.jackson.core/" + artifact + "/pom.properties";
            final List<URL> copies = Collections.list(getClass().getClassLoader().getResources(resource));
            assertEquals(artifact + " is on the classpath " + copies.size() + " times: " + copies, 1, copies.size());
            final Properties props = new Properties();
            try (InputStream in = copies.get(0).openStream()) {
                props.load(in);
            }
            seen.add(artifact + "=" + props.getProperty("version"));
            if (expected != null) {
                assertEquals(artifact + " on the classpath of the module the XAR is built from", expected, props.getProperty("version"));
            }
        }
        System.out.println("Jackson on the -system classpath: " + seen);
        // major.minor.patch: Jackson ships databind-only micro patches (2.12.7.1 beside core 2.12.7)
        assertEquals("jackson-core, -annotations and -databind must be one version: " + seen, 1,
                     seen.stream().map(s -> s.substring(s.indexOf('=') + 1).replaceAll("^(\\d+\\.\\d+\\.\\d+).*", "$1"))
                         .distinct().count());
    }

    @Test
    public void rumiWritesTheSameJson() {
        final String json = probe(new byte[] { 0, 1, 2, (byte) 0xff }).serializeToJson();
        if (Boolean.getBoolean("jsonprobe.print")) {
            System.out.println("JSONPROBE " + json);
        }
        assertEquals(EXPECTED_JSON, json);
    }

    @Test
    public void rumiReadsBackWhatItWrote() {
        final JsonProbe written = probe(new byte[] { 0, 1, 2, (byte) 0xff });
        final String json = written.serializeToJson();
        final JsonProbe read = JsonProbe.create().deserializeFromJson(json);
        assertEquals(json, read.serializeToJson());
        assertEquals(ProbeSide.Sell, read.getSide());
        assertEquals("XNAS", read.getLeg().getVenue());
        assertEquals(2, read.getLegs().length);
        assertArrayEquals(new String[] { "a", "b" }, read.getTags());
    }

    @Test
    public void aLargeBinaryFieldRoundTrips() {
        // 16 MB goes out as about 22 million base64 characters, past Jackson 2.15+'s 20M-character limit on one
        // string. Measured 2026-12-17: Rumi reads it back intact on 2.18.11, as on the kernel's own 2.12.7.1 (the
        // limit does not apply to a binary value read this way). This keeps that true across Jackson bumps.
        final byte[] big = new byte[16 * 1024 * 1024];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) (i * 31);
        }
        final String json = probe(big).serializeToJson();
        final JsonProbe read = JsonProbe.create().deserializeFromJson(json);
        assertNotNull(read.getBlob());
        assertArrayEquals(big, read.getBlob());
    }

    private static JsonProbe probe(final byte[] blob) {
        final JsonProbe probe = JsonProbe.create();
        probe.setProbeId("p-1");
        probe.setCount(42L);
        probe.setLive(true);
        probe.setSide(ProbeSide.Sell);
        probe.setLeg(leg("XNAS", 101.25, 300));
        probe.setLegs(new ProbeLeg[] { leg("ARCA", 101.5, 100), leg("BATS", 101.0, 200) });
        probe.setTags(new String[] { "a", "b" });
        probe.setBlob(blob);
        return probe;
    }

    private static ProbeLeg leg(final String venue, final double px, final long qty) {
        final ProbeLeg leg = ProbeLeg.create();
        leg.setVenue(venue);
        leg.setPx(px);
        leg.setQty(qty);
        return leg;
    }
}
