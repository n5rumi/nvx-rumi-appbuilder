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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neeve.appbuilder.model.ChangeSet;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.w3c.dom.Document;

/**
 * RUMI-644: the connectors the app's credential service sources credentials for. A connector here is an external API
 * or MCP server the app's users connect to (Slack, Sybill, Q2), not App Builder's {@code connector} service type.
 *
 * <p>Each is an entry of the credential service's {@code src/main/resources/credentials/<service>/connectors.json},
 * which holds no secret: an OAuth app's own client id and secret are named by environment variable. Adding one also
 * declares its channel, {@code credentials-<connector>} on the {@code <app>-credentials} bus, which the credential
 * service sends on and the services using it join ({@link CredentialUseEditor}).
 *
 * <p>An entry, as JSON:
 * <pre>
 * { "id": "crm", "name": "CRM", "kind": "rest", "url": "https://api.crm.example/v2",
 *   "auth": { "type": "bearer" } }
 * </pre>
 * {@code kind} is {@code rest} (a base URL) or {@code mcp} (an MCP server URL). {@code auth.type}: {@code header}
 * (with {@code auth.header}, the header's name), {@code bearer}, {@code basic}, {@code none},
 * {@code oauth_client_credentials} ({@code tokenUrl}, optional {@code scopes}, {@code recipe} "q2" or
 * {@code tokenStyle} "svs"; with q2, {@code scopeExtras}, the last of which carries the bank), {@code oauth_user} ({@code authorizeUrl}, {@code tokenUrl}, optional {@code revokeUrl},
 * {@code scopes}, {@code clientIdEnv}, optional {@code clientSecretEnv}) or {@code oauth_dcr} (an MCP server that
 * registers clients itself: discovered at sign-in; {@code kind} mcp). {@code fields}: what the user enters beyond the
 * type's own (Q2's bank name), each {@code {name, label, type: text|secret|choice|scopes, required, goesTo, choices}}.
 */
public final class CredentialConnectorEditor {
    static final Set<String> AUTH_TYPES = new TreeSet<>(Arrays.asList(
        "header", "bearer", "basic", "none", "oauth_client_credentials", "oauth_user", "oauth_dcr"));
    private static final String ID = "[a-z][a-z0-9-]{0,31}";
    private static final String ENV_NAME = "[A-Z_][A-Z0-9_]{0,63}";
    private static final String FIELD_NAME = "[a-z][a-z0-9_]{0,31}";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private CredentialConnectorEditor() {
    }

    /** The catalog file of the app's credential service. */
    static Path catalogFile(Path appRoot, String credentialService) throws IOException {
        return AppIntrospector.resolveServiceModuleDir(appRoot, credentialService)
            .resolve(AppIntrospector.CREDENTIAL_CATALOG_DIR).resolve(TokenUtils.toKebabCase(credentialService)).resolve("connectors.json");
    }

    /** The connectors of the app's credential service, each as its JSON object; empty when the app has none. */
    public static List<JsonObject> listCredentialConnectors(Path appRoot) throws IOException {
        String service = CredentialConfig.credentialService(appRoot);
        List<JsonObject> out = new ArrayList<>();
        if (service != null) {
            for (JsonElement e : read(catalogFile(appRoot, service))) {
                out.add(e.getAsJsonObject());
            }
        }
        return out;
    }

    /** Adds (or replaces, by id) a connector of the app's credential service, from its JSON entry. */
    public static ChangeSet addCredentialConnector(Path appRoot, String entryJson, boolean dryRun) throws IOException {
        String service = requireService(appRoot);
        JsonObject entry = checked(entryJson);
        String id = entry.get("id").getAsString();
        Path catalog = catalogFile(appRoot, service);
        JsonArray connectors = read(catalog);
        JsonArray updated = new JsonArray();
        boolean replaced = false;
        boolean same = false;
        for (JsonElement e : connectors) {
            if (id.equals(e.getAsJsonObject().get("id").getAsString())) {
                same = e.equals(entry);
                updated.add(entry);
                replaced = true;
            } else {
                updated.add(e);
            }
        }
        if (!replaced) {
            updated.add(entry);
        }
        Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        Path configPath = ConnectorSupport.configPath(appRoot, tokens);
        Document config = ServiceClientEditor.loadConfig(configPath);
        boolean configChanged = CredentialConfig.ensureChannel(config, tokens, id);
        configChanged |= CredentialConfig.listChannel(config, tokens, service, id, false);

        ChangeSet result;
        if (same && !configChanged) {
            result = ChangeSet.noop("connector '" + id + "' is already in " + TokenUtils.possessive(service) + " catalog, as given");
        } else {
            ChangeSet.Builder cs = ChangeSet.builder();
            if (!same) {
                if (!dryRun) write(catalog, updated);
                cs.addModified(catalog);
            }
            if (configChanged) {
                if (!dryRun) save(config, configPath);
                cs.addModified(configPath);
            }
            result = cs.reason((replaced ? "replaced" : "added") + " connector '" + id + "' in " + TokenUtils.possessive(service)
                + " catalog; it is published on " + CredentialConfig.busName(tokens) + "/" + CredentialConfig.channel(id)
                + ". A service that calls it needs enable_credentials (CLI: rumi dev credential-use add <service> " + id + "); its users connect it through the credential service's"
                + " API (setCredential, or startConnect for a sign-in).").applied(!dryRun).build();
        }
        return result;
    }

    /** Removes a connector; refused while a service uses its credentials. */
    public static ChangeSet removeCredentialConnector(Path appRoot, String id, boolean dryRun) throws IOException {
        String service = requireService(appRoot);
        Path catalog = catalogFile(appRoot, service);
        JsonArray connectors = read(catalog);
        JsonArray kept = new JsonArray();
        for (JsonElement e : connectors) {
            if (!id.equals(e.getAsJsonObject().get("id").getAsString())) kept.add(e);
        }
        ChangeSet result;
        if (kept.size() == connectors.size()) {
            result = ChangeSet.noop("connector '" + id + "' is not in " + TokenUtils.possessive(service) + " catalog");
        } else {
            Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
            Path configPath = ConnectorSupport.configPath(appRoot, tokens);
            Document config = ServiceClientEditor.loadConfig(configPath);
            List<String> users = new ArrayList<>();
            for (String other : ServiceIntrospector.listServiceNames(appRoot)) {
                if (CredentialConfig.joined(config, tokens, other).contains(id)) users.add(other);
            }
            if (!users.isEmpty()) {
                throw new IllegalStateException("cannot remove connector '" + id + "': " + String.join(", ", users)
                    + (users.size() == 1 ? " uses" : " use") + " its credentials (disable_credentials first; CLI: rumi dev credential-use"
                    + " remove <service> " + id + ")");
            }
            CredentialConfig.unlistChannel(config, tokens, service, id);
            CredentialConfig.removeChannel(config, tokens, id);
            if (!dryRun) {
                write(catalog, kept);
                save(config, configPath);
            }
            result = ChangeSet.builder().addModified(catalog).addModified(configPath)
                .reason("removed connector '" + id + "'. Credentials users stored for it stay in the credential service's"
                    + " state until they delete them; none is published any more.").applied(!dryRun).build();
        }
        return result;
    }

    private static String requireService(Path appRoot) throws IOException {
        String service = CredentialConfig.credentialService(appRoot);
        if (service == null) {
            throw new IllegalArgumentException("the app has no credential service: add one first (add_service type=credential; CLI: rumi dev service add <name> -t credential)");
        }
        return service;
    }

    /** Parses and checks an entry: everything that can be wrong is refused here, naming the field, before anything is written. */
    static JsonObject checked(String entryJson) {
        JsonObject entry;
        try {
            entry = JsonParser.parseString(entryJson == null ? "" : entryJson).getAsJsonObject();
        } catch (RuntimeException notAnObject) {
            throw new IllegalArgumentException("a connector is a JSON object, e.g. {\"id\":\"crm\",\"kind\":\"rest\",\"url\":"
                + "\"https://api.crm.example\",\"auth\":{\"type\":\"bearer\"}}");
        }
        String id = text(entry, "id");
        if (id == null || !id.matches(ID)) {
            throw new IllegalArgumentException("id must match " + ID + " (it names the connector's channel and its tools)");
        }
        if (text(entry, "name") != null && text(entry, "name").length() > 60) {
            throw new IllegalArgumentException("name is at most 60 characters");
        }
        String kind = text(entry, "kind");
        if (!"rest".equals(kind) && !"mcp".equals(kind)) {
            throw new IllegalArgumentException("kind is rest (a base URL) or mcp (an MCP server URL)");
        }
        requireUrl(entry, "url");
        JsonObject auth = entry.has("auth") && entry.get("auth").isJsonObject() ? entry.getAsJsonObject("auth") : null;
        String type = auth == null ? null : text(auth, "type");
        if (type == null || !AUTH_TYPES.contains(type)) {
            throw new IllegalArgumentException("auth.type is one of " + AUTH_TYPES);
        }
        if ("header".equals(type) && (text(auth, "header") == null
            || !text(auth, "header").matches("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,64}") || "authorization".equalsIgnoreCase(text(auth, "header")))) {
            throw new IllegalArgumentException("auth.header names the header the key goes in (an HTTP header name; for"
                + " Authorization use bearer or basic)");
        }
        if ("oauth_client_credentials".equals(type) || "oauth_user".equals(type)) {
            requireUrl(auth, "tokenUrl");
        }
        if ("oauth_user".equals(type)) {
            requireUrl(auth, "authorizeUrl");
            if (auth.has("revokeUrl")) requireUrl(auth, "revokeUrl");
            requireEnv(auth, "clientIdEnv", true);
            requireEnv(auth, "clientSecretEnv", false);
        }
        if ("oauth_dcr".equals(type) && !"mcp".equals(kind)) {
            throw new IllegalArgumentException("oauth_dcr is how an MCP server signs users in: kind must be mcp");
        }
        String recipe = text(auth, "recipe");
        if (recipe != null && !("q2".equals(recipe) && "oauth_client_credentials".equals(type))) {
            throw new IllegalArgumentException("auth.recipe is q2, for oauth_client_credentials only");
        }
        String style = text(auth, "tokenStyle");
        if (style != null && !("svs".equals(style) && "oauth_client_credentials".equals(type))) {
            throw new IllegalArgumentException("auth.tokenStyle is svs, for oauth_client_credentials only");
        }
        if (auth.has("scopes")) {
            for (JsonElement scope : auth.getAsJsonArray("scopes")) {
                if (!scope.getAsString().matches("[\\x21-\\x7e]{1,200}")) {
                    throw new IllegalArgumentException("each scope is 1-200 printable characters with no spaces");
                }
            }
        }
        if (entry.has("fields")) {
            Set<String> names = new TreeSet<>();
            for (JsonElement f : entry.getAsJsonArray("fields")) {
                JsonObject field = f.getAsJsonObject();
                String name = text(field, "name");
                if (name == null || !name.matches(FIELD_NAME) || !names.add(name)) {
                    throw new IllegalArgumentException("each field has a unique name matching " + FIELD_NAME);
                }
                String fieldType = text(field, "type") == null ? "text" : text(field, "type");
                if (!Arrays.asList("text", "secret", "choice", "scopes").contains(fieldType)) {
                    throw new IllegalArgumentException("field " + name + ": type is text, secret, choice or scopes");
                }
                if ("recipe".equals(text(field, "goesTo")) && "secret".equals(fieldType)) {
                    throw new IllegalArgumentException("field " + name + ": a recipe input travels in the scope string, so it"
                        + " cannot be secret");
                }
            }
        }
        if ("q2".equals(recipe)) {
            // the bank goes on the LAST extra scope (<extra>:<bank>): without extras it would be silently dropped (review of #66)
            JsonArray extras = auth.has("scopeExtras") && auth.get("scopeExtras").isJsonArray() ? auth.getAsJsonArray("scopeExtras") : null;
            if (extras == null || extras.size() == 0) {
                throw new IllegalArgumentException("the q2 recipe needs auth.scopeExtras: the scopes Q2 adds, the last of which"
                    + " carries the bank (<scope>:<bank_name>)");
            }
            for (JsonElement extra : extras) {
                if (!extra.getAsString().matches("[\\x21-\\x7e]{1,200}")) {
                    throw new IllegalArgumentException("each of auth.scopeExtras is 1-200 printable characters with no spaces");
                }
            }
            List<String> needed = Arrays.asList("bank_name", "environment_scope");
            for (String name : needed) {
                boolean has = false;
                for (JsonElement f : entry.has("fields") ? entry.getAsJsonArray("fields") : new JsonArray()) {
                    has |= name.equals(text(f.getAsJsonObject(), "name"));
                }
                if (!has) {
                    throw new IllegalArgumentException("the q2 recipe needs a field " + name + " (goesTo recipe)");
                }
            }
        }
        return entry;
    }

    private static void requireUrl(JsonObject object, String name) {
        String url = text(object, name);
        boolean ok = false;
        try {
            URI uri = url == null ? null : new URI(url);
            String host = uri == null ? null : uri.getHost();
            ok = host != null && uri.getUserInfo() == null
                && ("https".equals(uri.getScheme())
                    || ("http".equals(uri.getScheme()) && ("localhost".equals(host) || "127.0.0.1".equals(host))));
        } catch (java.net.URISyntaxException bad) {
            ok = false;
        }
        if (!ok) {
            throw new IllegalArgumentException(name + " must be an https URL (http only to localhost, for tests), with no"
                + " user or password in it");
        }
    }

    private static void requireEnv(JsonObject auth, String name, boolean required) {
        String value = text(auth, name);
        if ((value == null && required) || (value != null && !value.matches(ENV_NAME))) {
            throw new IllegalArgumentException("auth." + name + " names the environment variable that holds the OAuth app's"
                + (name.contains("Secret") ? " client secret" : " client id") + " (" + ENV_NAME + "); the value itself is"
                + " never in the catalog");
        }
    }

    private static String text(JsonObject object, String name) {
        JsonElement e = object == null ? null : object.get(name);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    private static JsonArray read(Path catalog) throws IOException {
        JsonArray out = new JsonArray();
        if (Files.exists(catalog)) {
            JsonElement parsed = JsonParser.parseString(new String(Files.readAllBytes(catalog), StandardCharsets.UTF_8));
            if (parsed.isJsonObject() && parsed.getAsJsonObject().has("connectors")) {
                out = parsed.getAsJsonObject().getAsJsonArray("connectors");
            }
        }
        return out;
    }

    private static void write(Path catalog, JsonArray connectors) throws IOException {
        JsonObject root = new JsonObject();
        root.add("connectors", connectors);
        Files.createDirectories(catalog.getParent());
        Files.write(catalog, (GSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    static void save(Document config, Path configPath) throws IOException {
        try {
            XmlDomUtils.saveXmlDocument(config, configPath);
        } catch (Exception e) {
            throw new IOException("failed to write " + configPath, e);
        }
    }
}
