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

import com.google.gson.JsonObject;
import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.model.HandlerDef;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.w3c.dom.Document;

/**
 * RUMI-644: a service that uses connector credentials receives them as the credential service publishes them and keeps
 * them in memory ({@code <service>.credentials.Credentials}), never in its state. {@link #useCredentials} joins the
 * service to each connector's channel and writes that cache and the {@code onCredentialUpdate} handler that feeds it.
 */
public final class CredentialUseEditor {
    static final String MARKER = "// @credentials-cache";
    private static final String SNIPPET = "/templates/maven/snippets/credentials/Credentials.java";

    private CredentialUseEditor() {
    }

    /** service -> the connectors whose credentials it uses; every service of the app when {@code service} is null. */
    public static Map<String, List<String>> listCredentialUses(Path appRoot, String service) throws IOException {
        if (service != null) {
            AppIntrospector.requireService(appRoot, service);
        }
        Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        Document config = ServiceClientEditor.loadConfig(ConnectorSupport.configPath(appRoot, tokens));
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String s : ServiceIntrospector.listServiceNames(appRoot)) {
            if (service == null || s.equals(TokenUtils.toKebabCase(service))) {
                List<String> used = CredentialConfig.joined(config, tokens, s);
                if (!used.isEmpty() || service != null) out.put(s, used);
            }
        }
        return out;
    }

    /** Makes {@code service} receive the credentials of each of {@code connectors}. */
    public static ChangeSet useCredentials(Path appRoot, String service, List<String> connectors, boolean dryRun) throws IOException {
        String kebab = TokenUtils.toKebabCase(service);
        if (!Files.isDirectory(AppIntrospector.resolveServiceModuleDir(appRoot, kebab))) {
            throw new IllegalArgumentException("service '" + service + "' not found under " + appRoot);
        }
        if (AppIntrospector.resolveServiceType(appRoot, kebab) == ServiceBuilder.ServiceType.CREDENTIAL) {
            throw new IllegalArgumentException("'" + kebab + "' is the credential service: it holds every credential already");
        }
        String policy = JavaSourceEditor.haPolicyOf(AppIntrospector.resolveMainJavaFile(appRoot, kebab));
        if (policy != null && policy.contains("EventSourcing")) {
            // an event-sourced service logs every message it receives, so every user's credential would land in its
            // transaction log on the primary and the backup (review of #66)
            throw new IllegalArgumentException("'" + kebab + "' is event-sourced: it logs every message it receives, so"
                + " credentials published to it would be written to its transaction log. Use credentials from a"
                + " state-replicated service");
        }
        if (connectors == null || connectors.isEmpty()) {
            throw new IllegalArgumentException("name the connectors whose credentials '" + kebab + "' uses");
        }
        List<String> known = new ArrayList<>();
        for (JsonObject entry : CredentialConnectorEditor.listCredentialConnectors(appRoot)) {
            known.add(entry.get("id").getAsString());
        }
        for (String connector : connectors) {
            if (!known.contains(connector)) {
                throw new IllegalArgumentException("'" + connector + "' is not a connector of the app's credential service"
                    + (known.isEmpty() ? " (it has none: add_credential_connector; CLI: rumi dev credential-connector add)" : " (" + String.join(", ", known) + ")"));
            }
        }
        Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        Path configPath = ConnectorSupport.configPath(appRoot, tokens);
        Document config = ServiceClientEditor.loadConfig(configPath);
        boolean configChanged = false;
        for (String connector : connectors) {
            configChanged |= CredentialConfig.listChannel(config, tokens, kebab, connector, true);
        }

        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, kebab);
        String servicePackage = tokens.get(TokenUtils.toToken("AppPackageName")) + "." + TokenUtils.toPackagePath(kebab);
        Path cache = mainJava.getParent().resolve("credentials").resolve("Credentials.java");
        if (Files.exists(cache) && !Files.readString(cache).contains(MARKER)) {
            throw new IllegalStateException(cache + " exists and was not generated by App Builder; move it out of the way first");
        }
        boolean handled = false;
        for (HandlerDef handler : HandlerIntrospector.listHandlers(appRoot, kebab)) {
            String type = handler.getMessageType();
            handled |= type != null && type.substring(type.lastIndexOf('.') + 1).equals("CredentialUpdate");
        }

        ChangeSet.Builder cs = ChangeSet.builder();
        if (!Files.exists(cache)) {
            cs.addCreated(cache);
            if (!dryRun) {
                Map<String, String> snippetTokens = new HashMap<>();
                snippetTokens.put("ServicePackage", servicePackage);
                snippetTokens.put("AppPackageName", tokens.get(TokenUtils.toToken("AppPackageName")));
                Files.createDirectories(cache.getParent());
                Files.writeString(cache, render(snippetTokens));
            }
        }
        if (!handled) {
            ChangeSet added = JavaSourceEditor.addHandler(appRoot, kebab, "onCredentialUpdate", "CredentialUpdate",
                "// A connector credential the credential service published, or revoked: kept in memory only.\n"
                + "Credentials.accept(message);", List.of(servicePackage + ".credentials.Credentials"), dryRun);
            for (Path p : added.getFilesModified()) cs.addModified(p);
        }
        if (configChanged) {
            if (!dryRun) CredentialConnectorEditor.save(config, configPath);
            cs.addModified(configPath);
        }
        ChangeSet built = cs.build();
        ChangeSet result = built.getFilesCreated().isEmpty() && built.getFilesModified().isEmpty()
            ? ChangeSet.noop(kebab + " already uses " + String.join(", ", connectors))
            : cs.reason(kebab + " receives the credentials of " + String.join(", ", connectors) + ": in a handler, "
                + "Credentials.get(userId, \"" + connectors.get(0) + "\") gives the user's connection (url, headers), or null"
                + " until the credential service has published it.").applied(!dryRun).build();
        return result;
    }

    /** Stops {@code service} receiving the credentials of {@code connectors}; its cache and handler stay, as its code. */
    public static ChangeSet stopUsingCredentials(Path appRoot, String service, List<String> connectors, boolean dryRun) throws IOException {
        String kebab = TokenUtils.toKebabCase(service);
        Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        Path configPath = ConnectorSupport.configPath(appRoot, tokens);
        Document config = ServiceClientEditor.loadConfig(configPath);
        boolean changed = false;
        for (String connector : connectors == null ? List.<String>of() : connectors) {
            changed |= CredentialConfig.unlistChannel(config, tokens, kebab, connector);
        }
        ChangeSet result;
        if (!changed) {
            result = ChangeSet.noop(kebab + " uses none of " + connectors);
        } else {
            if (!dryRun) CredentialConnectorEditor.save(config, configPath);
            result = ChangeSet.builder().addModified(configPath).reason(kebab + " no longer receives the credentials of "
                + String.join(", ", connectors) + "; what it holds ages out").applied(!dryRun).build();
        }
        return result;
    }

    private static String render(Map<String, String> tokens) throws IOException {
        String text;
        try (InputStream in = CredentialUseEditor.class.getResourceAsStream(SNIPPET)) {
            if (in == null) {
                throw new IOException(SNIPPET + " is missing from the App Builder SDK");
            }
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (Map.Entry<String, String> token : tokens.entrySet()) {
            text = text.replace("{{" + token.getKey() + "}}", token.getValue());
        }
        return text;
    }
}
