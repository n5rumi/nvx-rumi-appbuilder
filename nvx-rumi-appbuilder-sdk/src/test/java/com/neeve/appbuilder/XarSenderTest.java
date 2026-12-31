/**
 * Copyright 2022 N5 Technologies, Inc
 *
 * This product includes software developed at N5 Technologies, Inc
 * (http://www.n5corp.com/) as well as software licenced to N5 Technologies,
 * Inc under one or more contributor license agreements. See the NOTICE
 * file distributed with this work for additional information regarding
 * copyright ownership.
 *
 * N5 Technologies licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at:
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.neeve.appbuilder;

import com.neeve.appbuilder.test.TestAppFactory;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** RUMI-711: send_xar PUTs the built XAR to an N5 Cloud upload link, against a real https server. */
public class XarSenderTest {
    private static final char[] PASSWORD = "changeit".toCharArray();
    private static final String TOKEN = "opaque-one-time-token";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path app;
    private Path target;
    private HttpsServer server;
    private SSLContext client;
    private final AtomicInteger redirectedHits = new AtomicInteger();

    // What the server saw on the upload path.
    private volatile String method;
    private volatile String contentType;
    private volatile String checksum;
    private volatile String authorization;
    private volatile byte[] received;
    // What it answers.
    private volatile int status = 201;
    private volatile String reply = "{\"xar\":\"sha256:ab\",\"system\":\"demo\",\"version\":\"1.0.0\",\"size_bytes\":12}";

    @Before
    public void setUp() throws Exception {
        app = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false)
            .scaffoldAt(tmp.getRoot().toPath());
        target = app.resolve(AppIntrospector.loadAppParams(app).getTokenMap().get(TokenUtils.toToken("SystemArtifactId")))
            .resolve("target");
        Files.createDirectories(target);

        Path keystore = tmp.getRoot().toPath().resolve("server.p12");
        Process keytool = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "n5", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=127.0.0.1", "-ext", "san=ip:127.0.0.1", "-storetype", "PKCS12",
            "-keystore", keystore.toString(), "-storepass", new String(PASSWORD), "-keypass", new String(PASSWORD))
            .redirectErrorStream(true).start();
        keytool.getInputStream().readAllBytes();
        assertEquals("keytool", 0, keytool.waitFor());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            ks.load(in, PASSWORD);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, PASSWORD);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext serverTls = SSLContext.getInstance("TLS");
        serverTls.init(kmf.getKeyManagers(), null, null);
        SSLContext clientTls = SSLContext.getInstance("TLS");
        clientTls.init(null, tmf.getTrustManagers(), null);

        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverTls));
        server.createContext("/api/v1/xar-uploads/", exchange -> {
            method = exchange.getRequestMethod();
            contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            checksum = exchange.getRequestHeaders().getFirst(XarSender.CHECKSUM_HEADER);
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            received = exchange.getRequestBody().readAllBytes();
            if (status == 302) {
                exchange.getResponseHeaders().add("Location", "/elsewhere/");
            }
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.createContext("/elsewhere/", exchange -> {
            redirectedHits.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        client = clientTls;
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String link() {
        return "https://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/xar-uploads/" + TOKEN;
    }

    private byte[] buildXar(String name) throws Exception {
        byte[] bytes = new byte[300_000];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i * 31);
        }
        Files.write(target.resolve(name), bytes);
        return bytes;
    }

    private RuntimeException refused() throws Exception {
        RuntimeException refusal = null;
        try {
            new XarSender(client).send(app, null, link());
            fail("the upload was not refused");
        } catch (IllegalStateException | XarSender.UploadFailedException expected) {
            refusal = expected;
        }
        assertFalse("the message carries the link: " + refusal.getMessage(), refusal.getMessage().contains(TOKEN));
        return refusal;
    }

    @Test
    public void streamsTheBuiltXarWithItsChecksumAndReturnsTheReplyUnchanged() throws Exception {
        byte[] xar = buildXar("demo-system-1.0.0.xar");
        Map<String, Object> result = new XarSender(client).send(app, null, link());
        assertEquals("PUT", method);
        assertEquals("application/octet-stream", contentType);
        assertNull("the link is the credential; no Authorization is sent", authorization);
        assertArrayEquals(xar, received);
        assertEquals(XarSender.sha256Hex(target.resolve("demo-system-1.0.0.xar")), checksum);
        assertEquals(64, checksum.length());
        assertEquals("sha256:ab", result.get("xar"));
        assertEquals("1.0.0", result.get("version"));
        assertEquals("size_bytes stays an integer", 12L, result.get("size_bytes"));
    }

    @Test
    public void anExpiredOrUsedLinkSaysToGetANewOne() throws Exception {
        buildXar("demo-system-1.0.0.xar");
        status = 410;
        reply = "{\"error\":\"UploadLinkExpired\",\"message\":\"The upload link expired or was already used\"}";
        RuntimeException refusal = refused();
        assertTrue("a refusal is its own type, so REST maps it to 422 whatever it says",
                   refusal instanceof XarSender.UploadFailedException);
        String message = refusal.getMessage();
        assertTrue(message, message.contains("HTTP 410, UploadLinkExpired"));
        assertTrue(message, message.contains("begin_xar_upload"));
    }

    @Test
    public void nCloudsMessageIsShownWithTheLinkTakenOut() throws Exception {
        buildXar("demo-system-1.0.0.xar");
        status = 400;
        reply = "{\"error\":\"InvalidRequest\",\"message\":\"no config.xml in " + link() + "\"}";
        String message = refused().getMessage();
        assertTrue(message, message.contains("InvalidRequest: no config.xml in <upload link>"));
    }

    @Test
    public void theTokenAndThePathAreTakenOutToo() throws Exception {
        // Review of #76: replacing only the whole link let a message naming the bare token through.
        buildXar("demo-system-1.0.0.xar");
        status = 400;
        reply = "{\"error\":\"InvalidRequest\",\"message\":\"token " + TOKEN + " at /api/v1/xar-uploads/" + TOKEN
                + " is not valid\"}";
        String message = refused().getMessage();
        assertTrue(message, message.contains("token <upload link> at <upload link> is not valid"));
    }

    @Test
    public void anyTwoHundredIsASuccessEvenWithNoReply() throws Exception {
        // Review of #76: a 202 or 204 means N5 Cloud kept the file and the link is used; "refused" would send the
        // caller round begin_xar_upload for nothing.
        buildXar("demo-system-1.0.0.xar");
        status = 202;
        reply = "";
        Map<String, Object> result = new XarSender(client).send(app, null, link());
        assertEquals(202, result.get("status"));
        assertTrue(String.valueOf(result.get("note")), String.valueOf(result.get("note")).contains("Do not send it again"));
    }

    @Test
    public void aXarOutsideTheAppIsRefused() throws Exception {
        // Review of #76: the file goes wherever the link points, so only this app's XARs may be named.
        Path outside = tmp.newFolder("elsewhere").toPath().resolve("other-system-1.0.0.xar");
        Files.write(outside, new byte[] {1, 2, 3});
        Path link = target.resolve("linked.xar");
        Files.createSymbolicLink(link, outside);
        for (Path path : new Path[] {outside, link, target.resolve("..").resolve("..").resolve("..").resolve("elsewhere")
                                                      .resolve("other-system-1.0.0.xar")}) {
            try {
                new XarSender(client).send(app, path.toString(), link());
                fail("sent " + path);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("inside the app"));
            }
        }
        assertNull("nothing was sent", method);
    }

    @Test
    public void aRedirectIsNotFollowed() throws Exception {
        buildXar("demo-system-1.0.0.xar");
        status = 302;
        reply = "";
        String message = refused().getMessage();
        assertTrue(message, message.contains("redirect"));
        assertEquals("the redirect was followed", 0, redirectedHits.get());
    }

    @Test
    public void anUnreachableHostIsNamedButTheLinkIsNot() throws Exception {
        buildXar("demo-system-1.0.0.xar");
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        try {
            new XarSender(client).send(app, null, "https://127.0.0.1:" + closed + "/api/v1/xar-uploads/" + TOKEN);
            fail("an unreachable host was not reported");
        } catch (XarSender.UploadFailedException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("127.0.0.1"));
            assertFalse(expected.getMessage(), expected.getMessage().contains(TOKEN));
            assertNull("a cause could carry the link", expected.getCause());
        }
    }

    @Test
    public void onlyAnHttpsLinkIsAccepted() throws Exception {
        buildXar("demo-system-1.0.0.xar");
        List<String> bad = new ArrayList<>();
        Collections.addAll(bad, "http://127.0.0.1/api/v1/xar-uploads/" + TOKEN, "ftp://host/" + TOKEN,
                           "https://user:" + TOKEN + "@host/x", "https:///" + TOKEN, "not a link " + TOKEN, " ");
        for (String link : bad) {
            try {
                new XarSender(client).send(app, null, link);
                fail("accepted " + link);
            } catch (IllegalArgumentException expected) {
                assertFalse(expected.getMessage(), expected.getMessage().contains(TOKEN));
            }
        }
        assertNull("nothing was sent", method);
    }

    @Test
    public void withNoBuiltXarItSaysToBuildFirst() throws Exception {
        String message = refused().getMessage();
        assertTrue(message, message.contains("mvn -B package"));
        assertNull("nothing was sent", method);
    }

    @Test
    public void withSeveralXarsItAsksWhichAndSendsTheOneNamed() throws Exception {
        buildXar("demo-system-1.0.0.xar");
        byte[] second = buildXar("demo-system-1.0.1.xar");
        String message = refused().getMessage();
        assertTrue(message, message.contains("xar_path") && message.contains("demo-system-1.0.1.xar"));
        new XarSender(client).send(app, target.resolve("demo-system-1.0.1.xar").toString(), link());
        assertArrayEquals(second, received);
    }

    @Test
    public void aRelativeOrMissingXarPathIsRefused() throws Exception {
        for (String path : new String[] {"demo-system-1.0.0.xar", target.resolve("absent.xar").toString()}) {
            try {
                new XarSender(client).send(app, path, link());
                fail("accepted " + path);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("xar_path"));
            }
        }
    }

    @Test
    public void theDefaultClientRefusesTheTestsCertificate() throws Exception {
        // The production client trusts only the JDK's CAs: proves the tests' trust is the test's own.
        buildXar("demo-system-1.0.0.xar");
        try {
            new XarSender().send(app, null, link());
            fail("an untrusted certificate was accepted");
        } catch (XarSender.UploadFailedException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("SSLHandshakeException"));
        }
    }
}
