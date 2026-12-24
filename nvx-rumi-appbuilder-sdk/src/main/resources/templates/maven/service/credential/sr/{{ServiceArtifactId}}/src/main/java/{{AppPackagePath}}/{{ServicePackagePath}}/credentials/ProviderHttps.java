package {{AppPackageName}}.{{ServicePackageName}}.credentials;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * One HTTPS request to a provider (a token endpoint, an MCP server's metadata), which can reach nothing but the public
 * internet (RUMI-644, ported from N5 Cloud's connector client). The host is resolved ONCE and every address must be
 * public; the connection then goes to the address that was checked, with TLS verifying the certificate against the host
 * name (sent as SNI), so a name that resolves differently a moment later cannot turn the request inward. Redirects are
 * never followed: the caller sees the 3xx. Replies are capped at 256 KB, and each request takes at most 30 s.
 *
 * <p>Only for tests, {@link #allowLocal} lets http and loopback through (the {@code CREDENTIAL_ALLOW_LOCAL} setting,
 * which only the test profile sets).
 */
public final class ProviderHttps {
    static final int TIMEOUT_MS = 10000;
    static final long TOTAL_MS = 30000;
    static final int MAX_BYTES = 256 * 1024;
    static final int MAX_HEADER_LINES = 100;

    private static volatile boolean _allowLocal;

    private ProviderHttps() {
    }

    /** From Main, when the app loads: tests reach a provider stub on loopback over http. Never in a deployment. */
    public static void allowLocal(final boolean allow) {
        _allowLocal = allow;
    }

    /** Refused before or while talking to the address; the message names the host, never a secret. */
    public static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        /** The address will never do (not https, not public): a retry cannot help. A DNS failure is not this. */
        public final boolean permanent;

        Refused(final String message, final boolean permanent) {
            super(message);
            this.permanent = permanent;
        }
    }

    /** A status, the response's headers (names lower-cased, the last value of each) and a body. */
    public static final class Reply {
        public final int status;
        public final byte[] body;
        public final Map<String, String> headers;

        Reply(final int status, final byte[] body, final Map<String, String> headers) {
            this.status = status;
            this.body = body;
            this.headers = headers;
        }

        public String header(final String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        public String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /** Sends one request. {@code headers} must not hold CR or LF; {@code body} may be null. */
    public static Reply request(final URI url, final String method, final Map<String, String> headers, final byte[] body,
                                final String accept) throws Refused, IOException {
        final long until = System.currentTimeMillis() + TOTAL_MS;
        final boolean local = _allowLocal;
        final boolean https = url != null && "https".equalsIgnoreCase(url.getScheme());
        if (url == null || url.getHost() == null || url.getRawUserInfo() != null
            || !(https || (local && "http".equalsIgnoreCase(url.getScheme())))) {
            throw new Refused("the address must be an https URL with no user name or password", true);
        }
        final String host = url.getHost();
        final int port = url.getPort() < 0 ? (https ? 443 : 80) : url.getPort();
        InetAddress address = null;
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (!local && !isPublic(a)) {
                    throw new Refused("the address " + host + " is not on the public internet", true);
                }
                address = address == null ? a : address;
            }
        }
        catch (java.net.UnknownHostException unknown) {
            throw new Refused("the host could not be found: " + host, false);
        }
        if (address == null) {
            throw new Refused("the host could not be found: " + host, false);
        }
        final String path = (url.getRawPath() == null || url.getRawPath().isEmpty() ? "/" : url.getRawPath())
                            + (url.getRawQuery() == null ? "" : "?" + url.getRawQuery());
        final StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            .append("Host: ").append(url.getPort() < 0 ? host : host + ":" + port).append("\r\n")
            .append("User-Agent: rumi-credential-service\r\nAccept: ").append(accept)
            .append("\r\nAccept-Encoding: identity\r\nConnection: close\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                if (h.getKey().matches(".*[\\r\\n].*") || h.getValue().matches("(?s).*[\\r\\n].*")) {
                    throw new Refused("a header holds a line break", true);
                }
                head.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
            }
        }
        if (body != null) {
            head.append("Content-Length: ").append(body.length).append("\r\n");
        }
        head.append("\r\n");
        Reply reply;
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(address, port), TIMEOUT_MS);
            plain.setSoTimeout(TIMEOUT_MS);
            if (https) {
                try (SSLSocket tls = (SSLSocket)((SSLSocketFactory)SSLSocketFactory.getDefault()).createSocket(plain, host, port, true)) {
                    final SSLParameters params = tls.getSSLParameters();
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                    params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                    tls.setSSLParameters(params);
                    tls.startHandshake();
                    reply = exchange(tls.getOutputStream(), tls.getInputStream(), head, body, until);
                }
            }
            else {
                reply = exchange(plain.getOutputStream(), plain.getInputStream(), head, body, until);
            }
        }
        return reply;
    }

    private static Reply exchange(final OutputStream out, final InputStream in, final StringBuilder head, final byte[] body,
                                  final long until) throws IOException, Refused {
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body != null) {
            out.write(body);
        }
        out.flush();
        return readResponse(in, until);
    }

    /**
     * Whether an address is on the public internet: not loopback, link-local, private, shared, multicast, reserved or
     * unspecified, and for IPv6 global unicast only (so NAT64, 6to4, Teredo and IPv4-compatible addresses, through which
     * a private IPv4 could be reached, are out).
     */
    public static boolean isPublic(final InetAddress x) {
        boolean ok = !(x.isAnyLocalAddress() || x.isLoopbackAddress() || x.isLinkLocalAddress() || x.isSiteLocalAddress()
                       || x.isMulticastAddress());
        if (x instanceof Inet4Address) {
            final int b0 = x.getAddress()[0] & 0xff;
            final int b1 = x.getAddress()[1] & 0xff;
            ok = ok && b0 != 0 && b0 < 240 && !(b0 == 100 && b1 >= 64 && b1 < 128) && !(b0 == 192 && b1 == 0)
                 && !(b0 == 198 && (b1 == 18 || b1 == 19));
        }
        else if (x instanceof Inet6Address) {
            final byte[] b = x.getAddress();
            final int w0 = ((b[0] & 0xff) << 8) | (b[1] & 0xff);
            final int w1 = ((b[2] & 0xff) << 8) | (b[3] & 0xff);
            ok = ok && (b[0] & 0xe0) == 0x20 && w0 != 0x2002 && !(w0 == 0x2001 && (w1 == 0 || w1 == 0x0db8));
        }
        return ok;
    }

    /** A minimal HTTP/1.1 response reader: the status, and a body by length, chunks or close, capped. */
    static Reply readResponse(final InputStream in, final long deadline) throws IOException, Refused {
        final String status = readLine(in, deadline);
        final String[] parts = status.split(" ", 3);
        final int code = parts.length >= 2 && parts[1].matches("\\d{3}") ? Integer.parseInt(parts[1]) : -1;
        long length = -1;
        boolean chunked = false;
        final Map<String, String> headers = new HashMap<String, String>();
        String line = readLine(in, deadline);
        int lines = 0;
        while (!line.isEmpty()) {
            if (++lines > MAX_HEADER_LINES) {
                throw new IOException("the response has too many header lines");
            }
            final int colon = line.indexOf(':');
            if (colon > 0) {
                final String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                final String value = line.substring(colon + 1).trim();
                headers.put(name, value);
                if ("content-length".equals(name) && value.matches("\\d{1,12}")) {
                    length = Long.parseLong(value);
                }
                else if ("transfer-encoding".equals(name) && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                    chunked = true;
                }
            }
            line = readLine(in, deadline);
        }
        if (length > MAX_BYTES) {
            throw new Refused("the response is larger than " + MAX_BYTES + " bytes", false);
        }
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (code >= 200 && code != 204 && code != 304 && !(code >= 300 && code < 400)) {
            if (chunked) {
                long size = Long.parseLong(readLine(in, deadline).split(";", 2)[0].trim(), 16);
                while (size > 0) {
                    copy(in, body, size, deadline);
                    readLine(in, deadline);
                    size = Long.parseLong(readLine(in, deadline).split(";", 2)[0].trim(), 16);
                }
            }
            else {
                copy(in, body, length, deadline);
            }
        }
        return new Reply(code, body.toByteArray(), Collections.unmodifiableMap(headers));
    }

    private static void copy(final InputStream in, final ByteArrayOutputStream out, final long n, final long deadline)
        throws IOException, Refused {
        final byte[] buf = new byte[65536];
        long left = n < 0 ? Long.MAX_VALUE : n;
        int read = 0;
        while (left > 0 && read >= 0) {
            pastDeadline(deadline);
            read = in.read(buf, 0, (int)Math.min(buf.length, left));
            if (read > 0) {
                out.write(buf, 0, read);
                left -= read;
                if (out.size() > MAX_BYTES) {
                    throw new Refused("the response is larger than " + MAX_BYTES + " bytes", false);
                }
            }
        }
        if (n >= 0 && left > 0) {
            throw new IOException("the response ended early");
        }
    }

    private static void pastDeadline(final long deadline) throws IOException {
        if (System.currentTimeMillis() > deadline) {
            throw new IOException("the response took longer than " + TOTAL_MS / 1000 + " s");
        }
    }

    private static String readLine(final InputStream in, final long deadline) throws IOException {
        final ByteArrayOutputStream line = new ByteArrayOutputStream();
        pastDeadline(deadline);
        int c = in.read();
        while (c >= 0 && c != '\n') {
            pastDeadline(deadline);
            if (c != '\r') {
                line.write(c);
            }
            if (line.size() > 16384) {
                throw new IOException("a header line is too long");
            }
            c = in.read();
        }
        return new String(line.toByteArray(), StandardCharsets.ISO_8859_1);
    }
}
