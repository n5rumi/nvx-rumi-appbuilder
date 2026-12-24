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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RUMI-644: which connectors an agent's turns may use, and how (Girish: the agent's configuration lists the connectors
 * and their tools, which replaces a separate read-only setting). Each turn gets its USER's connections to these
 * connectors, from the credentials the credential service publishes; a user who has not connected one has no tool for it.
 *
 * <p>Writes the agent's {@code src/main/resources/agent/<agent>/connectors.txt}, one line per connector:
 * {@code crm: GET, POST} for a REST connector (the HTTP methods its {@code call_crm} tool may use) or
 * {@code sybill: search_calls, get_call} for an MCP connector (its tools; {@code *} for all), and makes the agent use those
 * connectors' credentials ({@link CredentialUseEditor}).
 */
public final class AgentConnectionsEditor {
    private static final List<String> METHODS = Arrays.asList("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
    private static final String TOOL = "[A-Za-z0-9_-]{1,64}";

    private AgentConnectionsEditor() {
    }

    static String listFile(String agentKebab) {
        return "src/main/resources/agent/" + agentKebab + "/connectors.txt";
    }

    /** connector -> what the agent may do with it; empty when none. */
    public static Map<String, List<String>> getAgentConnections(Path appRoot, String agent) throws IOException {
        AppIntrospector.requireService(appRoot, agent);
        Path list = AppIntrospector.resolveServiceModuleDir(appRoot, agent).resolve(listFile(TokenUtils.toKebabCase(agent)));
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (Files.exists(list)) {
            for (String line : Files.readAllLines(list, StandardCharsets.UTF_8)) {
                String l = line.trim();
                int colon = l.indexOf(':');
                if (!l.isEmpty() && !l.startsWith("#") && colon > 0) {
                    List<String> allowed = new ArrayList<>();
                    for (String item : l.substring(colon + 1).split(",")) {
                        if (!item.isBlank()) allowed.add(item.trim());
                    }
                    out.put(l.substring(0, colon).trim(), allowed);
                }
            }
        }
        return out;
    }

    /** Sets exactly which connectors the agent's turns may use, and what they may do with each. An empty map allows none. */
    public static ChangeSet setAgentConnections(Path appRoot, String agent, Map<String, List<String>> connections, boolean dryRun)
            throws IOException {
        if (AppIntrospector.resolveServiceType(appRoot, agent) != ServiceBuilder.ServiceType.AGENT) {
            throw new IllegalArgumentException("service '" + agent + "' is not an agent service");
        }
        String kebab = TokenUtils.toKebabCase(agent);
        Map<String, String> kinds = new LinkedHashMap<>();
        for (JsonObject entry : CredentialConnectorEditor.listCredentialConnectors(appRoot)) {
            kinds.put(entry.get("id").getAsString(), entry.get("kind").getAsString());
        }
        Map<String, List<String>> wanted = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : (connections == null ? Map.<String, List<String>>of() : connections).entrySet()) {
            String kind = kinds.get(e.getKey());
            if (kind == null) {
                throw new IllegalArgumentException("'" + e.getKey() + "' is not a connector of the app's credential service"
                    + (kinds.isEmpty() ? " (add_credential_connector; CLI: rumi dev credential-connector add)" : " (" + String.join(", ", kinds.keySet()) + ")"));
            }
            List<String> allowed = new ArrayList<>();
            for (String item : e.getValue() == null ? List.<String>of() : e.getValue()) {
                String a = "rest".equals(kind) ? item.trim().toUpperCase(java.util.Locale.ROOT) : item.trim();
                boolean ok = "rest".equals(kind) ? METHODS.contains(a) : ("*".equals(a) || a.matches(TOOL));
                if (!ok) {
                    throw new IllegalArgumentException(e.getKey() + ": " + ("rest".equals(kind)
                        ? "a REST connector allows HTTP methods (" + String.join(", ", METHODS) + ")"
                        : "an MCP connector allows its tools by name, or * for all") + ", not '" + item + "'");
                }
                if (!allowed.contains(a)) allowed.add(a);
            }
            if (allowed.isEmpty()) {
                throw new IllegalArgumentException(e.getKey() + ": list what the agent may do with it (for a REST connector, e.g."
                    + " [\"GET\"]; for an MCP connector, its tools or [\"*\"])");
            }
            wanted.put(e.getKey(), allowed);
        }
        Map<String, List<String>> current = getAgentConnections(appRoot, agent);
        ChangeSet result;
        if (wanted.equals(current)) {
            result = ChangeSet.noop(kebab + " already has exactly those connections");
        } else {
            ChangeSet.Builder cs = ChangeSet.builder();
            if (!wanted.isEmpty()) {
                merge(cs, CredentialUseEditor.useCredentials(appRoot, kebab, new ArrayList<>(wanted.keySet()), dryRun));
            }
            List<String> dropped = new ArrayList<>();
            for (String connector : current.keySet()) {
                if (!wanted.containsKey(connector)) dropped.add(connector);
            }
            if (!dropped.isEmpty()) {
                merge(cs, CredentialUseEditor.stopUsingCredentials(appRoot, kebab, dropped, dryRun));
            }
            Path list = AppIntrospector.resolveServiceModuleDir(appRoot, agent).resolve(listFile(kebab));
            if (!dryRun) {
                StringBuilder text = new StringBuilder("# The connectors this agent's turns may use, and what they may do with each"
                    + " (RUMI-644).\n# REST: HTTP methods. MCP: tools, or * for all. Written by App Builder: set it with"
                    + " set_agent_connections.\n");
                for (Map.Entry<String, List<String>> e : wanted.entrySet()) {
                    text.append(e.getKey()).append(": ").append(String.join(", ", e.getValue())).append('\n');
                }
                Files.createDirectories(list.getParent());
                Files.writeString(list, text.toString(), StandardCharsets.UTF_8);
            }
            cs.addModified(list);
            result = cs.reason("Each turn gets its user's connections to " + (wanted.isEmpty() ? "no connector" : String.join(", ",
                wanted.keySet())) + " at its next build: an MCP connector as an MCP server with the allowed tools, a REST one as a"
                + " call_<connector> tool limited to the allowed methods. A user who has not connected one has no tool for it.")
                .applied(!dryRun).build();
        }
        return result;
    }

    private static void merge(ChangeSet.Builder cs, ChangeSet done) {
        for (Path p : done.getFilesCreated()) cs.addCreated(p);
        for (Path p : done.getFilesModified()) cs.addModified(p);
        for (Path p : done.getFilesDeleted()) cs.addDeleted(p);
    }
}
