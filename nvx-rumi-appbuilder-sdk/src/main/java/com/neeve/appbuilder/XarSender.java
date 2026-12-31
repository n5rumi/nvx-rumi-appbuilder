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

import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.google.gson.ToNumberPolicy;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import javax.net.ssl.SSLContext;

/**
 * Sends an app's built XAR to a one-time N5 Cloud upload link (RUMI-711).
 *
 * <p>A XAR cannot pass through a model as a tool argument, so N5 Cloud hands out a short-lived, single-use link
 * (its connector's {@code begin_xar_upload}) and this class PUTs the file to it, streamed from disk. N5 Cloud's
 * reply ({@code xar}, {@code system}, {@code version}, {@code size_bytes}) is returned unchanged.
 *
 * <p><b>The link is the credential.</b> It is never logged, never put in an exception message and never
 * returned: anything that describes a failure names only the link's host. The link must be https, and no
 * redirect is followed, so the file cannot be sent anywhere but the host the link names.
 */
public final class XarSender {

    /** The header N5 Cloud checks against the bytes it received. */
    static final String CHECKSUM_HEADER = "X-Content-SHA256";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    // An upload may finish after the link's expiry once it has started, so this bounds a stalled transfer, not the link.
    private static final Duration UPLOAD_TIMEOUT = Duration.ofMinutes(30);

    private final HttpClient http;

    public XarSender() {
        this(null);
    }

    /** For tests, which trust their own certificate; everything else about the client is the one used in production. */
    XarSender(final SSLContext tls) {
        final HttpClient.Builder builder = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER);
        if (tls != null) {
            builder.sslContext(tls);
        }
        this.http = builder.build();
    }

    /**
     * Sends the app's XAR to the upload link and returns N5 Cloud's reply unchanged.
     *
     * @param appRoot   the app's root directory
     * @param xarPath   the XAR to send, or null for the one the app's build wrote under its -system module's target
     * @param uploadUrl the link from N5 Cloud's {@code begin_xar_upload}
     * @throws IllegalArgumentException when the link is not an https link, or {@code xarPath} is not a XAR file
     * @throws IllegalStateException    when there is no single built XAR to send, or N5 Cloud refused it or could not
     *                                  be reached; the message says what to do next
     */
    public Map<String, Object> send(final Path appRoot, final String xarPath, final String uploadUrl)
        throws IOException, InterruptedException {
        final URI link = requireHttpsLink(uploadUrl);
        final Path xar = xarPath == null || xarPath.trim().isEmpty() ? builtXar(appRoot) : requireXarFile(xarPath);
        final String digest = sha256Hex(xar);
        final HttpRequest request = HttpRequest.newBuilder(link)
            .timeout(UPLOAD_TIMEOUT)
            .header("Content-Type", "application/octet-stream")
            .header(CHECKSUM_HEADER, digest)
            .PUT(HttpRequest.BodyPublishers.ofFile(xar))
            .build();
        HttpResponse<String> response = null;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            // The cause's message can carry the URI, so only its type is reported.
            throw new IllegalStateException("Could not send the XAR to N5 Cloud at " + link.getHost() + " ("
                                            + e.getClass().getSimpleName() + "). Try again; if the link has expired or "
                                            + "was used, call N5 Cloud's begin_xar_upload for a new one.");
        }
        return replyOf(response, link, uploadUrl);
    }

    /** Validates the link without ever putting it in a message. */
    static URI requireHttpsLink(final String uploadUrl) {
        URI link = null;
        if (uploadUrl == null || uploadUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("upload_url is required: the link N5 Cloud's begin_xar_upload returned");
        }
        try {
            link = new URI(uploadUrl.trim());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("upload_url is not a valid link: pass the upload_url N5 Cloud's "
                                               + "begin_xar_upload returned, unchanged");
        }
        if (!"https".equalsIgnoreCase(link.getScheme()) || link.getHost() == null || link.getRawUserInfo() != null) {
            throw new IllegalArgumentException("upload_url must be an https link with a host and no user name: pass the "
                                               + "upload_url N5 Cloud's begin_xar_upload returned, unchanged");
        }
        return link;
    }

    /** The one XAR under the app's -system module's target directory. */
    static Path builtXar(final Path appRoot) throws IOException {
        final ApplicationBuilder.AppParams params = AppIntrospector.loadAppParams(appRoot);
        final String systemArtifactId = params.getTokenMap().get(TokenUtils.toToken("SystemArtifactId"));
        final Path target = appRoot.resolve(systemArtifactId).resolve("target");
        final List<Path> xars = new ArrayList<>();
        if (Files.isDirectory(target)) {
            try (DirectoryStream<Path> found = Files.newDirectoryStream(target, "*.xar")) {
                for (Path xar : found) {
                    xars.add(xar);
                }
            }
        }
        Collections.sort(xars);
        if (xars.isEmpty()) {
            throw new IllegalStateException("No built XAR in " + target + ". Build the app first: run `mvn -B package "
                                            + "-DskipTests` in " + appRoot + ", then call send_xar again.");
        }
        if (xars.size() > 1) {
            throw new IllegalStateException("More than one XAR in " + target + " " + fileNames(xars)
                                            + ": pass xar_path to say which to send.");
        }
        return xars.get(0);
    }

    private static Path requireXarFile(final String xarPath) {
        final Path xar = Paths.get(xarPath.trim());
        if (!xar.isAbsolute() || !Files.isRegularFile(xar) || !xar.getFileName().toString().endsWith(".xar")) {
            throw new IllegalArgumentException("xar_path must be the absolute path of a .xar file, was " + xarPath);
        }
        return xar;
    }

    private static List<String> fileNames(final List<Path> paths) {
        final List<String> names = new ArrayList<>();
        for (Path path : paths) {
            names.add(path.getFileName().toString());
        }
        return names;
    }

    static String sha256Hex(final Path file) throws IOException {
        final StringBuilder hex = new StringBuilder(64);
        try (InputStream in = Files.newInputStream(file)) {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            final byte[] buffer = new byte[64 * 1024];
            int read = in.read(buffer);
            while (read >= 0) {
                digest.update(buffer, 0, read);
                read = in.read(buffer);
            }
            for (byte b : digest.digest()) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available in this JVM", e);
        }
        return hex.toString();
    }

    private static Map<String, Object> replyOf(final HttpResponse<String> response, final URI link, final String uploadUrl) {
        final int status = response.statusCode();
        final Map<String, Object> body = parse(response.body());
        if (status != 200 && status != 201) {
            throw new IllegalStateException(refusal(status, body, link, uploadUrl));
        }
        if (body == null) {
            throw new IllegalStateException("N5 Cloud at " + link.getHost() + " accepted the XAR (HTTP " + status
                                            + ") but its reply was not JSON");
        }
        return body;
    }

    /** What to tell the caller for a refusal: N5 Cloud's code and message, and the next step. */
    static String refusal(final int status, final Map<String, Object> body, final URI link, final String uploadUrl) {
        final String code = body == null || body.get("error") == null ? "" : String.valueOf(body.get("error"));
        // N5 Cloud's messages never carry the link; this keeps that true here even if one ever did.
        final String message = body == null || body.get("message") == null
            ? "" : String.valueOf(body.get("message")).replace(uploadUrl.trim(), "<upload link>");
        final String next;
        if ("UploadLinkExpired".equals(code)) {
            next = "The link expired or was already used. Call N5 Cloud's begin_xar_upload for a new link, then "
                   + "send_xar with it.";
        } else if ("XarTooLarge".equals(code)) {
            next = "The XAR is larger than this link allows (begin_xar_upload's max_bytes).";
        } else if ("ChecksumMismatch".equals(code)) {
            next = "What arrived differs from the file sent. Call N5 Cloud's begin_xar_upload for a new link and try "
                   + "again.";
        } else if ("InvalidRequest".equals(code)) {
            next = "N5 Cloud cannot read this XAR. Fix what the message names, build the app again, then upload "
                   + "with a new link.";
        } else if ("NotPermitted".equals(code)) {
            next = "This account can no longer deploy in that cloud account.";
        } else if (status >= 300 && status < 400) {
            next = "N5 Cloud answered with a redirect, which send_xar does not follow.";
        } else {
            next = "N5 Cloud did not accept the XAR.";
        }
        return "N5 Cloud at " + link.getHost() + " refused the upload (HTTP " + status
               + (code.isEmpty() ? "" : ", " + code) + (message.isEmpty() ? "" : ": " + message) + "). " + next;
    }

    private static Map<String, Object> parse(final String text) {
        Map<String, Object> body = null;
        try {
            // LONG_OR_DOUBLE keeps size_bytes an integer: the reply is returned unchanged.
            body = new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create()
                .fromJson(text, new TypeToken<Map<String, Object>>() { }.getType());
        } catch (JsonSyntaxException e) {
            body = null;
        }
        return body;
    }
}
