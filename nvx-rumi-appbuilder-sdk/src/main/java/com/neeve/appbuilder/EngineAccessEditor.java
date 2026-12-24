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

import com.neeve.appbuilder.model.ApiOperationDef;
import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.model.FieldDef;
import com.neeve.appbuilder.model.HandlerDef;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which engines an agent may call, and with which messages (RUMI-642). An <em>engine</em> is any service with no agent
 * in it. The list is decided by whoever builds the app, Sutra with the user, and is the agent's only access to engines:
 * its {@code list_engines} tool shows exactly these, and {@code ask_engine}/{@code send_engine} refuse anything else.
 *
 * <p>Setting it writes three things, so that nothing an agent is told can drift from the code:
 * <ol>
 *   <li>{@code src/main/resources/agent/<agent>/engines.txt} in the agent's module (under the agent's own name: several
 *       agents can share one classloader, in-process and in tests), one line per engine:
 *       {@code engine: MessageA, MessageB};
 *   <li>request-reply between the agent and each allowed engine ({@link RequestReplyEditor}), enabled for one newly
 *       allowed and disabled for one no longer allowed;
 *   <li>copy steps in the agent's pom, between {@code @agent-engines} markers: at every build, each allowed engine's
 *       purpose ({@link ServicePurposeEditor}) and api.xml, and the ROE model, go into the agent's resources, where its
 *       {@code list_engines} and {@code describe_engine} read them. A build always copies the current files.
 * </ol>
 *
 * <p>A message is allowed only if it is in the shared ROE model and the engine takes it: the request of one of its
 * api.xml operations (asked with {@code ask_engine}), or a message one of its handlers takes (sent one way with
 * {@code send_engine}).
 */
public final class EngineAccessEditor {
    private EngineAccessEditor() {}

    /** The agent's list, under its own name: agents' jars can share one classloader (review of #64). */
    static String listFile(String agentKebab) {
        return "src/main/resources/agent/" + agentKebab + "/engines.txt";
    }
    static final String POM_BEGIN = "<!-- @agent-engines-begin: written by App Builder (RUMI-642); set_allowed_engines rewrites it -->";
    static final String POM_END = "<!-- @agent-engines-end -->";

    /**
     * Allow {@code agent} to call exactly {@code engines}: engine name to the messages it may send it. An empty map
     * allows none.
     */
    public static ChangeSet setAllowedEngines(Path appRoot, String agent, Map<String, List<String>> engines, boolean dryRun)
            throws IOException {
        if (AppIntrospector.resolveServiceType(appRoot, agent) != ServiceBuilder.ServiceType.AGENT) {
            throw new IllegalArgumentException("service '" + agent + "' is not an agent service; only an agent calls engines");
        }
        String agentKebab = TokenUtils.toKebabCase(agent);
        Map<String, List<String>> wanted = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : (engines == null ? Map.<String, List<String>>of() : engines).entrySet()) {
            String engine = TokenUtils.toKebabCase(e.getKey());
            requireEngine(appRoot, agentKebab, engine);
            wanted.put(engine, requireMessages(appRoot, engine, e.getValue()));
        }
        Map<String, List<String>> current = getAllowedEngines(appRoot, agent);

        ChangeSet result;
        if (wanted.equals(current)) {
            result = ChangeSet.noop(agentKebab + " already has exactly those engines");
        } else {
            ChangeSet.Builder cs = ChangeSet.builder();
            // every refusal request-reply can raise (a partitioned engine, a clashing name...) is met before anything
            // is written, or the agent would list an engine it has no bus to (review of #64)
            for (String engine : wanted.keySet()) {
                RequestReplyEditor.enableRequestReplyWith(appRoot, agentKebab, engine, true);
            }
            Path module = AppIntrospector.resolveServiceModuleDir(appRoot, agent);
            Path list = module.resolve(listFile(agentKebab));
            if (!dryRun) {
                Files.createDirectories(list.getParent());
                Files.writeString(list, render(appRoot, wanted), StandardCharsets.UTF_8);
            }
            cs.addModified(list);
            Path pom = module.resolve("pom.xml");
            String pomText = Files.readString(pom, StandardCharsets.UTF_8);
            String updated = withCopySteps(pomText, appRoot, module, agentKebab, wanted.keySet());
            if (!updated.equals(pomText)) {
                if (!dryRun) Files.writeString(pom, updated, StandardCharsets.UTF_8);
                cs.addModified(pom);
            }
            for (String engine : wanted.keySet()) {
                merge(cs, RequestReplyEditor.enableRequestReplyWith(appRoot, agentKebab, engine, dryRun));
            }
            for (String engine : current.keySet()) {
                if (!wanted.containsKey(engine)) {
                    merge(cs, RequestReplyEditor.disableRequestReplyWith(appRoot, agentKebab, engine, true, dryRun));
                }
            }
            List<String> unexplained = new ArrayList<>();
            for (String engine : wanted.keySet()) {
                if (ServicePurposeEditor.getPurpose(appRoot, engine) == null) unexplained.add(engine);
            }
            result = cs.reason(unexplained.isEmpty() ? "The agent's list_engines shows these at its next build."
                : "The agent's list_engines shows these at its next build. WARNING: " + String.join(", ", unexplained)
                + " has no purpose, so the agent is told only its operations and messages: set one with set_service_purpose"
                + " (CLI: rumi dev service purpose <service> --set).")
                .applied(!dryRun).build();
        }
        return result;
    }

    /** The engines {@code agent} may call, with their messages; empty when none. */
    public static Map<String, List<String>> getAllowedEngines(Path appRoot, String agent) throws IOException {
        AppIntrospector.requireService(appRoot, agent);
        Path list = AppIntrospector.resolveServiceModuleDir(appRoot, agent).resolve(listFile(TokenUtils.toKebabCase(agent)));
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (Files.exists(list)) {
            for (String line : Files.readAllLines(list, StandardCharsets.UTF_8)) {
                String l = line.trim();
                int colon = l.indexOf(':');
                if (!l.isEmpty() && !l.startsWith("#") && colon > 0) {
                    List<String> messages = new ArrayList<>();
                    for (String m : l.substring(colon + 1).split(",")) {
                        String name = m.contains("->") ? m.substring(0, m.indexOf("->")) : m;
                        if (!name.isBlank()) messages.add(name.trim());
                    }
                    out.put(l.substring(0, colon).trim(), messages);
                }
            }
        }
        return out;
    }

    /** An engine's api.xml operations, request to reply, by simple name. */
    private static Map<String, String> operationsOf(Path appRoot, String engine) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (Files.exists(AppIntrospector.resolveApiXmlFile(appRoot, engine))) {
            for (ApiOperationDef op : ApiIntrospector.listOperations(appRoot, engine)) {
                if (op.getOutMessage() != null) out.put(simple(op.getInMessage()), simple(op.getOutMessage()));
            }
        }
        return out;
    }

    private static void requireEngine(Path appRoot, String agentKebab, String engine) throws IOException {
        if (engine.equals(agentKebab)) {
            throw new IllegalArgumentException("an agent does not call itself as an engine");
        }
        if (!Files.isDirectory(AppIntrospector.resolveServiceModuleDir(appRoot, engine))) {
            throw new IllegalArgumentException("service '" + engine + "' not found under " + appRoot);
        }
        if (AppIntrospector.resolveServiceType(appRoot, engine) == ServiceBuilder.ServiceType.AGENT) {
            throw new IllegalArgumentException("'" + engine + "' is an agent, not an engine: agents ask each other with"
                + " ask_peer, which needs no configuration");
        }
    }

    /** The messages, each in ROE and taken by the engine (an operation's request, or a handler's message). */
    private static List<String> requireMessages(Path appRoot, String engine, List<String> messages) throws IOException {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("list the messages the agent may send to '" + engine + "'");
        }
        Set<String> taken = new LinkedHashSet<>();
        if (Files.exists(AppIntrospector.resolveApiXmlFile(appRoot, engine))) {
            for (ApiOperationDef op : ApiIntrospector.listOperations(appRoot, engine)) taken.add(simple(op.getInMessage()));
        }
        // what App Builder's own wiring handles is never the engine's to be sent by a model: the agent messages, the
        // request-reply timeout, and the replies to the engine's own requests (review of #64: a forged reply or timeout)
        Set<String> wiring = new LinkedHashSet<>();
        for (String[] shared : ServiceBuilder.SHARED_AGENT_MESSAGES) wiring.add(shared[0]);
        wiring.add(RequestReplyEditor.TIMEOUT_MESSAGE);
        for (com.neeve.appbuilder.model.RequestReplyTargetDef t : RequestReplyEditor.listRequestReplyTargets(appRoot, engine)) {
            wiring.addAll(operationsOf(appRoot, t.getTarget()).values());
        }
        for (HandlerDef h : HandlerIntrospector.listHandlers(appRoot, engine)) {
            if (h.getMessageType() != null && !wiring.contains(simple(h.getMessageType()))) taken.add(simple(h.getMessageType()));
        }
        List<String> out = new ArrayList<>();
        for (String m : messages) {
            String name = simple(m.trim());
            if (MessageIntrospector.getMessage(appRoot, null, name, FieldEditor.ModelScope.ROE_MESSAGES) == null) {
                throw new IllegalArgumentException(name + " is not in the shared ROE model, so an agent cannot send it");
            }
            // the user on an engine message is the turn's, filled as a long: a userId of any other type would keep what
            // the model wrote (review of #64)
            for (FieldDef f : MessageIntrospector.getMessage(appRoot, null, name, FieldEditor.ModelScope.ROE_MESSAGES).getFields()) {
                if (f.getName().equals("userId") && !"long".equalsIgnoreCase(f.getType())) {
                    throw new IllegalArgumentException(name + " has a userId of type " + f.getType() + ": an agent fills"
                        + " userId with the turn's user, a Long, so make that field a Long before allowing the message");
                }
            }
            if (!taken.contains(name)) {
                throw new IllegalArgumentException("'" + engine + "' takes no " + name + ": it is neither the request of one"
                    + " of its api.xml operations nor a message one of its handlers takes");
            }
            if (!out.contains(name)) out.add(name);
        }
        return out;
    }

    private static String render(Path appRoot, Map<String, List<String>> engines) throws IOException {
        StringBuilder s = new StringBuilder("# The engines this agent may call, and the messages it may send each (RUMI-642).\n"
            + "# A request names its reply (Request -> Reply): the agent sends it only with ask_engine, never one way.\n"
            + "# Written by App Builder: set it with set_allowed_engines, not by hand.\n");
        for (Map.Entry<String, List<String>> e : engines.entrySet()) {
            Map<String, String> ops = operationsOf(appRoot, e.getKey());
            List<String> entries = new ArrayList<>();
            for (String m : e.getValue()) entries.add(ops.containsKey(m) ? m + " -> " + ops.get(m) : m);
            s.append(e.getKey()).append(": ").append(String.join(", ", entries)).append('\n');
        }
        return s.toString();
    }

    /** The pom with the copy steps for {@code engines} between the markers, replacing any there. */
    static String withCopySteps(String pom, Path appRoot, Path agentModule, String agentKebab, Set<String> engines) throws IOException {
        String without = pom;
        int b = pom.indexOf(POM_BEGIN);
        int e = pom.indexOf(POM_END);
        if (b >= 0 && e > b) {
            int lineStart = pom.lastIndexOf('\n', b) + 1;
            int lineEnd = pom.indexOf('\n', e);
            without = pom.substring(0, lineStart) + pom.substring(lineEnd + 1);
        }
        String out = without;
        if (!engines.isEmpty()) {
            Path roe = AppIntrospector.resolveRoeMessagesXmlFile(appRoot);
            StringBuilder steps = new StringBuilder();
            steps.append("            ").append(POM_BEGIN).append('\n')
                .append("            <plugin>\n")
                .append("                <groupId>org.apache.maven.plugins</groupId>\n")
                .append("                <artifactId>maven-resources-plugin</artifactId>\n")
                .append("                <executions>\n");
            steps.append(copy("agent-engines-roe", rel(agentModule, roe.getParent()), "messages.xml", "agent/" + agentKebab + "/engines/roe"));
            for (String engine : engines) {
                Path engineModule = AppIntrospector.resolveServiceModuleDir(appRoot, engine);
                steps.append(copy("agent-engine-" + engine + "-purpose", rel(agentModule, engineModule.resolve("src/main")),
                    "purpose.txt", "agent/" + agentKebab + "/engines/" + engine));
                steps.append(copy("agent-engine-" + engine + "-api", rel(agentModule,
                    AppIntrospector.resolveApiXmlFile(appRoot, engine).getParent()), "api.xml", "agent/" + agentKebab + "/engines/" + engine));
            }
            steps.append("                </executions>\n")
                .append("            </plugin>\n")
                .append("            ").append(POM_END).append('\n');
            int plugins = without.indexOf("</plugins>");
            if (plugins < 0) throw new IllegalStateException("the agent's pom.xml has no <plugins> to add the engine copy steps to");
            int lineStart = without.lastIndexOf('\n', plugins) + 1;
            out = without.substring(0, lineStart) + steps + without.substring(lineStart);
        }
        return out;
    }

    private static String copy(String id, String fromDir, String file, String toDir) {
        return "                    <execution>\n"
            + "                        <id>" + id + "</id>\n"
            + "                        <phase>generate-resources</phase>\n"
            + "                        <goals><goal>copy-resources</goal></goals>\n"
            + "                        <configuration>\n"
            + "                            <outputDirectory>${project.build.outputDirectory}/" + toDir + "</outputDirectory>\n"
            + "                            <resources><resource>\n"
            + "                                <directory>${project.basedir}/" + fromDir + "</directory>\n"
            + "                                <includes><include>" + file + "</include></includes>\n"
            + "                            </resource></resources>\n"
            + "                        </configuration>\n"
            + "                    </execution>\n";
    }

    private static String rel(Path from, Path to) {
        return from.toAbsolutePath().normalize().relativize(to.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private static String simple(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }

    private static void merge(ChangeSet.Builder cs, ChangeSet done) {
        for (Path p : done.getFilesCreated()) cs.addCreated(p);
        for (Path p : done.getFilesModified()) cs.addModified(p);
        for (Path p : done.getFilesDeleted()) cs.addDeleted(p);
    }
}
