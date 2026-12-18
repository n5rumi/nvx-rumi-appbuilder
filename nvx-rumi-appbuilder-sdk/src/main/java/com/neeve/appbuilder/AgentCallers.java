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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.model.HandlerDef;

/**
 * Every service in an app that has an agent can call the agents (RUMI-591). There is no operation for it: it is a
 * side effect of adding and removing services, decided by Girish (2026-12-18).
 *
 * <ul>
 * <li>Adding the app's first agent joins every other service; a service added to an app that has an agent joins
 *     when it is created; removing the app's last agent takes the joins out again.</li>
 * <li>A service joins the {@code <app>-agents} bus with the {@code agent-replies} channel, filtered to replies
 *     addressed to it ({@code requester=<service>}). It sends requests on the {@code agents} channel, which it lists
 *     (an app may use only the channels it lists) with {@code join="false"}: joining it would deliver every agent's
 *     requests to it.</li>
 * <li>It gets a generated {@code <service>.agents.AgentCalls} helper (send, stop, joining long payloads, timeouts,
 *     and for a webservice's REST code {@code ask}, which goes through the engine) and handlers in {@code Main}
 *     that pass the agents' messages to it.</li>
 * </ul>
 * The helper and handlers are the developer's once written: never overwritten, and left in place when the last
 * agent goes (the shared {@code Agent*} messages they use stay in the ROE model, so they still compile).
 */
final class AgentCallers {
    private AgentCallers() {}

    static final String MARKER = "// @agent-calls";
    private static final String SNIPPET = "/templates/maven/snippets/agents/AgentCalls.java";

    /** True when the app has an agent service other than {@code except} (null for none). */
    static boolean appHasAgent(Path appRoot, String except) throws IOException {
        boolean found = false;
        for (String service : ServiceIntrospector.listServiceNames(appRoot)) {
            found |= !service.equals(except) && isAgent(appRoot, service);
        }
        return found;
    }

    /**
     * Refuses, before anything is written, when a service cannot be joined: its Main must parse, or adding the agent
     * would stop halfway, with the agent scaffolded and only some services joined (review of #52).
     */
    static void requireJoinable(Path appRoot, String except) throws IOException {
        for (String service : ServiceIntrospector.listServiceNames(appRoot)) {
            if (!service.equals(except) && !isAgent(appRoot, service)) {
                try {
                    HandlerIntrospector.listHandlers(appRoot, service);
                }
                catch (RuntimeException | IOException unreadable) {
                    throw new IllegalStateException("cannot add an agent: every service in the app joins the agents' bus, and "
                                                    + "service '" + service + "' has a Main.java App Builder cannot read ("
                                                    + unreadable.getMessage() + "); fix it first");
                }
            }
        }
    }

    /** Joins every service in the app that is not an agent and has not joined yet. */
    static void joinAll(Path appRoot, boolean dryRun, ChangeSet.Builder changes) throws IOException {
        for (String service : ServiceIntrospector.listServiceNames(appRoot)) {
            if (!isAgent(appRoot, service)) {
                join(appRoot, service, dryRun, changes);
            }
        }
    }

    /** Joins one service: the bus in its configuration, the helper, and the handlers in its Main. */
    static void join(Path appRoot, String service, boolean dryRun, ChangeSet.Builder changes) throws IOException {
        final ApplicationBuilder.AppParams app = AppIntrospector.loadAppParams(appRoot);
        final Map<String, String> tokens = app.getTokenMap();
        final String kebab = TokenUtils.toKebabCase(service);
        final Path configPath = ConnectorSupport.configPath(appRoot, tokens);
        final Document config = load(configPath);
        if (joinBus(config, tokens, kebab)) {
            changes.addModified(configPath);
            if (!dryRun) {
                save(config, configPath);
            }
        }

        final Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, service);
        final String servicePackage = tokens.get(TokenUtils.toToken("AppPackageName")) + "." + TokenUtils.toPackagePath(kebab);
        final Path helper = mainJava.getParent().resolve("agents").resolve("AgentCalls.java");
        if (!Files.exists(helper)) {
            final Map<String, String> helperTokens = new HashMap<String, String>();
            helperTokens.put("ServicePackage", servicePackage);
            helperTokens.put("AppPackageName", tokens.get(TokenUtils.toToken("AppPackageName")));
            helperTokens.put("AppTokenName", tokens.get(TokenUtils.toToken("AppTokenName")));
            helperTokens.put("RequesterName", kebab);
            changes.addCreated(helper);
            if (!dryRun) {
                Files.createDirectories(helper.getParent());
                Files.writeString(helper, render(helperTokens));
            }
        }

        final List<String> handled = new ArrayList<String>();
        for (HandlerDef handler : HandlerIntrospector.listHandlers(appRoot, service)) {
            final String type = handler.getMessageType();
            if (type != null) {
                handled.add(type.substring(type.lastIndexOf('.') + 1));
            }
        }
        final List<String> imports = List.of(servicePackage + ".agents.AgentCalls");
        final String calls = "AgentCalls.of(_engine, _messageSender)";
        addHandler(appRoot, service, handled, "onAgentNotification", "AgentNotification",
                   "final AgentCalls.Event event = " + calls + ".onNotification(message);\n"
                   + "if (event != null) {\n"
                   + "    // Progress from an agent this service called, with a long payload joined: event.getKind(),\n"
                   + "    // event.getText(), event.getSessionId(), event.getTurnId().\n"
                   + "}", imports, dryRun, changes);
        addHandler(appRoot, service, handled, "onAgentReply", "AgentReply",
                   "final AgentCalls.Event reply = " + calls + ".onReply(message);\n"
                   + "if (reply != null) {\n"
                   + "    // The answer to a call this service made: reply.getKind() is the status (ok, error, stopped, busy,\n"
                   + "    // invalid), reply.getText() the whole text, reply.isComplete() false if a failover lost its start.\n"
                   + "}", imports, dryRun, changes);
        addHandler(appRoot, service, handled, "onAgentCallTimeout", "AgentCallTimeout",
                   "final AgentCalls.Event timedOut = " + calls + ".onTimeout(message);\n"
                   + "if (timedOut != null) {\n"
                   + "    // No reply in time: the agent may not exist, or this service was not yet on its bus.\n"
                   + "}", imports, dryRun, changes);
        if (AppIntrospector.resolveServiceType(appRoot, service) == ServiceBuilder.ServiceType.WEBSERVICE) {
            addHandler(appRoot, service, handled, "onAgentRequest", "AgentRequest",
                       "// A call from this webservice's REST code (AgentCalls.ask), sent on from the engine thread.\n"
                       + calls + ".forward(message);", imports, dryRun, changes);
        }
    }

    /** Takes every service's join out of the configuration, once the app has no agent left. Code is left alone. */
    static void leaveAll(Path appRoot, boolean dryRun, ChangeSet.Builder changes) throws IOException {
        final Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        final Path configPath = ConnectorSupport.configPath(appRoot, tokens);
        final Document config = load(configPath);
        final String busName = agentsBus(tokens);
        final List<Element> joins = new ArrayList<Element>();
        for (Element app : elements(config, "app")) {
            final Element messaging = child(app, "messaging", null);
            final Element bus = messaging == null ? null : child(messaging, "bus", busName);
            if (bus != null && isCallerJoin(bus)) {
                joins.add(bus);
            }
        }
        if (!joins.isEmpty()) {
            changes.addModified(configPath);
            if (!dryRun) {
                for (Element bus : joins) {
                    XmlDomUtils.removeElement(bus);
                }
                save(config, configPath);
            }
        }
    }

    /** Adds the agents bus, replies only, to the service's app template. False when it is already there. */
    private static boolean joinBus(Document config, Map<String, String> tokens, String kebab) {
        final String template = ConnectorSupport.serviceFullName(tokens, kebab) + "-template";
        boolean changed = false;
        for (Element app : elements(config, "app")) {
            final Element messaging = template.equals(app.getAttribute("name")) ? child(app, "messaging", null) : null;
            final Element existing = messaging == null ? null : child(messaging, "bus", agentsBus(tokens));
            if (existing != null) {
                changed |= ensureSendChannel(config, existing);
            }
            else if (messaging != null) {
                final String ns = messaging.getNamespaceURI();
                final Element bus = config.createElementNS(ns, "bus");
                bus.setAttribute("name", agentsBus(tokens));
                final Element channels = config.createElementNS(ns, "channels");
                // Listed so the service can SEND on it (an app may use only the channels it lists), not joined, or
                // every agent's requests would be delivered to it.
                final Element requests = config.createElementNS(ns, "channel");
                requests.setAttribute("name", "agents");
                requests.setAttribute("join", "false");
                channels.appendChild(requests);
                final Element replies = config.createElementNS(ns, "channel");
                replies.setAttribute("name", "agent-replies");
                replies.setAttribute("join", "true");
                final Element filter = config.createElementNS(ns, "filter");
                filter.setTextContent("requester=" + kebab);
                replies.appendChild(filter);
                channels.appendChild(replies);
                bus.appendChild(channels);
                messaging.appendChild(bus);
                changed = true;
            }
        }
        return changed;
    }

    /** A join written by hand may not list the agents channel, and could not send: list it, unjoined. */
    private static boolean ensureSendChannel(Document config, Element bus) {
        Element channels = child(bus, "channels", null);
        boolean changed = false;
        if (channels == null) {
            channels = config.createElementNS(bus.getNamespaceURI(), "channels");
            bus.appendChild(channels);
        }
        if (child(channels, "channel", "agents") == null) {
            final Element requests = config.createElementNS(bus.getNamespaceURI(), "channel");
            requests.setAttribute("name", "agents");
            requests.setAttribute("join", "false");
            channels.insertBefore(requests, channels.getFirstChild());
            changed = true;
        }
        return changed;
    }

    /**
     * A join this class wrote: the agents bus with exactly {@code agents} (not joined) and {@code agent-replies}. An
     * agent's own join also has {@code agent-broadcast} and joins {@code agents}, so it is never taken for one.
     */
    private static boolean isCallerJoin(Element bus) {
        final Element channels = child(bus, "channels", null);
        final List<Element> list = channels == null ? List.of() : children(channels, "channel");
        return list.size() == 2
            && "agents".equals(list.get(0).getAttribute("name")) && "false".equals(list.get(0).getAttribute("join"))
            && "agent-replies".equals(list.get(1).getAttribute("name"));
    }

    private static void addHandler(Path appRoot, String service, List<String> handled, String method, String message, String body,
                                   List<String> imports, boolean dryRun, ChangeSet.Builder changes) throws IOException {
        if (handled.contains(message)) {
            return; // a handler for this message is already there, under some name: never a second one
        }
        final ChangeSet added = JavaSourceEditor.addHandler(appRoot, service, method, message, body, imports, dryRun);
        for (Path file : added.getFilesModified()) {
            changes.addModified(file);
        }
    }

    private static boolean isAgent(Path appRoot, String service) throws IOException {
        return AppIntrospector.resolveServiceType(appRoot, service) == ServiceBuilder.ServiceType.AGENT;
    }

    private static String agentsBus(Map<String, String> tokens) {
        return tokens.get(TokenUtils.toToken("AppTokenName")) + "-agents";
    }

    private static String render(Map<String, String> tokens) throws IOException {
        String text;
        try (java.io.InputStream in = AgentCallers.class.getResourceAsStream(SNIPPET)) {
            if (in == null) {
                throw new IOException(SNIPPET + " is missing from the App Builder SDK");
            }
            text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        for (Map.Entry<String, String> token : tokens.entrySet()) {
            text = text.replace("{{" + token.getKey() + "}}", token.getValue());
        }
        return text;
    }

    private static Document load(Path configPath) throws IOException {
        try {
            return XmlDomUtils.parseXmlDocument(configPath);
        }
        catch (Exception e) {
            throw new IOException("failed to parse " + configPath, e);
        }
    }

    private static void save(Document config, Path configPath) throws IOException {
        try {
            XmlDomUtils.saveXmlDocument(config, configPath);
        }
        catch (Exception e) {
            throw new IOException("failed to write " + configPath, e);
        }
    }

    private static List<Element> elements(Document doc, String localName) {
        final List<Element> out = new ArrayList<Element>();
        final NodeList nodes = doc.getElementsByTagNameNS("*", localName);
        for (int i = 0; i < nodes.getLength(); i++) {
            out.add((Element)nodes.item(i));
        }
        return out;
    }

    private static List<Element> children(Element parent, String localName) {
        final List<Element> out = new ArrayList<Element>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element && localName.equals(name(node))) {
                out.add((Element)node);
            }
        }
        return out;
    }

    /** The first child of that name, and when {@code nameAttribute} is given, with that name attribute. */
    private static Element child(Element parent, String localName, String nameAttribute) {
        Element found = null;
        for (Element child : children(parent, localName)) {
            if (found == null && (nameAttribute == null || nameAttribute.equals(child.getAttribute("name")))) {
                found = child;
            }
        }
        return found;
    }

    private static String name(Node node) {
        return node.getLocalName() != null ? node.getLocalName() : node.getNodeName();
    }
}
