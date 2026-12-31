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
import com.neeve.appbuilder.model.MessageDef;
import com.neeve.appbuilder.model.RequestReplyTargetDef;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Prepares a service for asynchronous request-reply with another service, and undoes it (RUMI-666). It is the
 * service-to-service counterpart of {@link ServiceClientEditor}, which gives a webservice a BLOCKING client for its
 * HTTP threads. Here nothing blocks: a handler sends a request with the handler's transaction, and the reply arrives
 * later as a message to another handler. It is Rumi's own request-reply, proven on 4.0.669 (RUMI-642):
 *
 * <ul>
 *   <li>the target answers each request with {@code sendReply(request, response)}, as it would an external client;
 *   <li>the requester stamps the request's metadata with a request id and its own engine name as requestor id, and
 *       sends it on a bus of its own, {@code <requester>-to-<target>}: {@code requests} (id 1, Guaranteed, keyed by
 *       the target's ENGINE name) and {@code responses} (id 2, Guaranteed, key {@code ${clientId}}, joined with the
 *       filter {@code clientId=<requester engine>}), at the target's client bus address with
 *       {@code sma_metadata_version=3}.
 * </ul>
 *
 * <p>Each setting fails silently or worse if it is wrong, which is why this is generated rather than written by hand:
 * without metadata version 3 the request carries no request id and the TARGET engine stops at its first
 * {@code sendReply} ("not a request message"); keyed with the bare service name the request reaches no one and
 * nothing is logged; and two Solace buses in one engine need distinct client names. The target needs its client bus
 * ({@code <engine>_client_bus}), or {@code sendReply} throws; it is declared here when missing.
 *
 * <p>Enabling writes, in the requester: {@code requests/RequestReply.java} (once, shared by its targets),
 * {@code requests/<Target>Requests.java} with a method per operation in the target's api.xml, a handler in
 * {@code Main} for each operation's reply type (unless it has one) and for {@code RequestReplyTimeout}; the shared
 * ROE message {@code RequestReplyTimeout}; and the configuration above. Operations must use messages of the shared
 * ROE model, which every service builds against. Adds are idempotent. Disabling removes the target class and the
 * configuration, never the handlers (they are the app's code by then), and is refused while other code uses the
 * class, unless forced. Both support {@code dryRun}.
 */
public final class RequestReplyEditor {
    private RequestReplyEditor() {}

    static final String SUPPORT_MARKER = "// @request-reply-support";
    static final String TARGET_MARKER = "// @request-reply target=";
    private static final Pattern TARGET_LINE = Pattern.compile("// @request-reply target=(\\S+) bus=(\\S+)");
    static final String DESCRIPTOR_VAR = "REQUEST_REPLY_BUS_DESCRIPTOR";
    private static final String GENERATED_DESCRIPTOR = "${" + DESCRIPTOR_VAR + "}";
    static final String METADATA_V3 = "sma_metadata_version=3";
    private static final String SOLACE_CLIENT_ID = "use_default_queue_name_as_default_client_id=true";
    /** A descriptor that is one variable, {@code ${NAME}} or {@code ${NAME::default}}. */
    private static final Pattern VARIABLE_ONLY = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_.]*)(?:::([^}]*))?\\}");
    static final String TIMEOUT_MESSAGE = "RequestReplyTimeout";
    private static final String[] TIMEOUT_FIELDS = {"bus", "targetEngine", "operation", "forRequest:Long", "timeoutMillis:Long", "send:Long"};
    private static final String SNIPPETS = "/templates/maven/snippets/requests/";

    /**
     * Prepare {@code requester} for asynchronous request-reply with {@code target}.
     *
     * @return the files written; the reason says how to send and where the replies arrive.
     */
    public static ChangeSet enableRequestReplyWith(Path appRoot, String requester, String target, boolean dryRun)
            throws IOException {
        Plan plan = plan(appRoot, requester, target);

        // everything that can refuse has run: write
        ChangeSet.Builder cs = ChangeSet.builder();
        boolean anything = false;
        if (plan.needTimeoutMessage) {
            MessageEditor.addMessage(appRoot, requester, FieldEditor.ModelScope.ROE_MESSAGES, TIMEOUT_MESSAGE,
                timeoutFields(), dryRun);
            cs.addModified(AppIntrospector.resolveRoeMessagesXmlFile(appRoot));
            anything = true;
        }
        if (!Files.exists(plan.supportFile)) {
            if (!dryRun) write(plan.supportFile, render("RequestReply.java", plan.supportTokens()));
            cs.addCreated(plan.supportFile);
            anything = true;
        }
        if (!Files.exists(plan.targetFile)) {
            if (!dryRun) write(plan.targetFile, render("TargetRequests.java", plan.targetTokens()));
            cs.addCreated(plan.targetFile);
            anything = true;
        } else {
            String updated = plan.withMissingOperations(Files.readString(plan.targetFile));
            if (updated != null) {
                if (!dryRun) Files.writeString(plan.targetFile, updated);
                cs.addModified(plan.targetFile);
                anything = true;
            }
        }
        if (plan.configChanged) {
            if (!dryRun) ServiceClientEditor.saveConfig(plan.config, plan.configPath);
            cs.addModified(plan.configPath);
            anything = true;
        }
        anything |= addHandlers(appRoot, plan, dryRun, cs);
        anything |= addBusConfigurer(appRoot, plan, dryRun, cs);

        ChangeSet result = anything
            ? cs.reason(plan.usage()).applied(!dryRun).build()
            : ChangeSet.noop(plan.requesterKebab + " is already enabled for request-reply with " + plan.targetKebab
                + ". " + plan.usage());
        return result;
    }

    /**
     * Undo {@link #enableRequestReplyWith}: remove the target class and the requester's bus for {@code target}, and
     * the profiles' descriptor once no such bus is left. The handlers, the shared support class, the ROE message and
     * the target's client bus stay. Refused while code other than {@code Main} uses the target class, unless
     * {@code force}. A no-op when the requester is not enabled for the target.
     */
    public static ChangeSet disableRequestReplyWith(Path appRoot, String requester, String target, boolean force,
                                                    boolean dryRun) throws IOException {
        Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        String requesterKebab = TokenUtils.toKebabCase(requester);
        String targetKebab = TokenUtils.toKebabCase(target);
        Path requestsDir = AppIntrospector.resolveMainJavaFile(appRoot, requester).getParent().resolve("requests");
        Path targetFile = requestsDir.resolve(className(targetKebab) + ".java");
        Path configPath = ConnectorSupport.configPath(appRoot, tokens);
        Document config = ServiceClientEditor.loadConfig(configPath);
        String bus = busName(requesterKebab, targetKebab);
        boolean generated = Files.exists(targetFile) && Files.readString(targetFile).contains(TARGET_MARKER);
        boolean configured = busElement(config, bus) != null;

        ChangeSet result;
        if (!generated && !configured) {
            result = ChangeSet.noop(requesterKebab + " is not enabled for request-reply with " + targetKebab);
        } else {
            if (generated && !force) {
                List<String> users = usersOf(requestsDir.getParent(), className(targetKebab), targetFile);
                if (!users.isEmpty()) {
                    throw new IllegalStateException("cannot disable " + TokenUtils.possessive(requesterKebab) + " request-reply with "
                        + targetKebab + ": " + className(targetKebab) + " is still used by " + String.join(", ", users)
                        + " (change those first, or force it: force=true, CLI --force)");
                }
            }
            ChangeSet.Builder cs = ChangeSet.builder();
            if (generated) {
                if (!dryRun) Files.delete(targetFile);
                cs.addDeleted(targetFile);
            }
            if (removeBus(config, tokens, requesterKebab, bus)) {
                if (!dryRun) ServiceClientEditor.saveConfig(config, configPath);
                cs.addModified(configPath);
            }
            result = cs.reason("The reply handlers in " + TokenUtils.possessive(requesterKebab) + " Main were left: they are the app's code."
                + " Remove them with remove_handler (CLI: rumi dev handler remove) if nothing else sends those requests.").applied(!dryRun).build();
        }
        return result;
    }

    /** The targets {@code requester} is enabled for, or every requester's targets when it is null. */
    public static List<RequestReplyTargetDef> listRequestReplyTargets(Path appRoot, String requester) throws IOException {
        // a requester that does not exist is refused, never listed as one that asks no one (RUMI-684: a typo read as "none")
        if (requester != null) {
            AppIntrospector.requireService(appRoot, requester);
        }
        List<String> requesters = requester == null
            ? ServiceIntrospector.listServiceNames(appRoot)
            : Collections.singletonList(requester);
        Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        String appPackage = tokens.get(TokenUtils.toToken("AppPackageName"));
        List<RequestReplyTargetDef> out = new ArrayList<>();
        for (String name : requesters) {
            String requesterKebab = TokenUtils.toKebabCase(name);
            Path requestsDir = AppIntrospector.resolveMainJavaFile(appRoot, name).getParent().resolve("requests");
            if (Files.isDirectory(requestsDir)) {
                try (Stream<Path> files = Files.list(requestsDir)) {
                    for (Path file : (Iterable<Path>) files.sorted()::iterator) {
                        boolean candidate = Files.isRegularFile(file)
                            && file.getFileName().toString().endsWith("Requests.java");
                        Matcher m = TARGET_LINE.matcher(candidate ? Files.readString(file) : "");
                        if (m.find()) {
                            String simple = file.getFileName().toString().replace(".java", "");
                            String targetKebab = targetOf(m.group(2), requesterKebab);
                            out.add(new RequestReplyTargetDef(requesterKebab, targetKebab, m.group(1), m.group(2),
                                appPackage + "." + TokenUtils.toPackagePath(requesterKebab) + ".requests." + simple,
                                file, operationsOf(appRoot, targetKebab)));
                        }
                    }
                }
            }
        }
        return out;
    }

    // --- planning: everything that can refuse, before anything is written ---------------------

    private static Plan plan(Path appRoot, String requester, String target) throws IOException {
        if (requester == null || requester.isBlank() || target == null || target.isBlank()) {
            throw new IllegalArgumentException("requester and target are both required");
        }
        Plan plan = new Plan();
        plan.tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        plan.requesterKebab = TokenUtils.toKebabCase(requester);
        plan.targetKebab = TokenUtils.toKebabCase(target);
        if (plan.requesterKebab.equals(plan.targetKebab)) {
            throw new IllegalArgumentException("a service needs no request-reply with itself: a handler can act"
                + " directly, and a webservice's REST code calls its own engine with injectRequestAndWaitForReply");
        }
        for (String service : new String[] {requester, target}) {
            if (!Files.isDirectory(AppIntrospector.resolveServiceModuleDir(appRoot, service))) {
                throw new IllegalArgumentException("service '" + service + "' not found under " + appRoot);
            }
        }
        if (!Files.exists(AppIntrospector.resolveApiXmlFile(appRoot, target))) {
            throw new IllegalArgumentException("service '" + target + "' has no api.xml, so it declares no operations"
                + " to send; request-reply pairs are declared as operations there (add_operation; CLI: rumi dev operation add)");
        }
        plan.configPath = ConnectorSupport.configPath(appRoot, plan.tokens);
        plan.config = ServiceClientEditor.loadConfig(plan.configPath);
        plan.targetEngine = singleEngine(plan.config, plan.tokens, plan.targetKebab, "answers");
        plan.requesterEngine = singleEngine(plan.config, plan.tokens, plan.requesterKebab, "sends");
        plan.roeNamespace = roeNamespace(appRoot);
        plan.appPackage = plan.tokens.get(TokenUtils.toToken("AppPackageName"));
        plan.servicePackage = plan.appPackage + "." + TokenUtils.toPackagePath(plan.requesterKebab);
        plan.bus = busName(plan.requesterKebab, plan.targetKebab);
        plan.className = className(plan.targetKebab);

        for (ApiOperationDef op : ApiIntrospector.listOperations(appRoot, target)) {
            if (op.getOutMessage() != null && !op.getOutMessage().isBlank()) {
                plan.operations.put(op.getName(), new String[] {
                    roeType(appRoot, target, op.getName(), op.getInMessage(), plan.roeNamespace),
                    roeType(appRoot, target, op.getName(), op.getOutMessage(), plan.roeNamespace)});
            } else {
                plan.oneWay.add(op.getName());
            }
        }

        Path requestsDir = AppIntrospector.resolveMainJavaFile(appRoot, requester).getParent().resolve("requests");
        plan.supportFile = requestsDir.resolve("RequestReply.java");
        plan.targetFile = requestsDir.resolve(plan.className + ".java");
        requireOurs(plan.supportFile, SUPPORT_MARKER, plan.servicePackage);
        requireOurs(plan.targetFile, TARGET_MARKER, plan.servicePackage);

        MessageDef timeout = MessageIntrospector.getMessage(appRoot, null, TIMEOUT_MESSAGE, FieldEditor.ModelScope.ROE_MESSAGES);
        plan.needTimeoutMessage = timeout == null;
        if (timeout != null) {
            List<String> has = new ArrayList<>();
            for (FieldDef f : timeout.getFields()) has.add(f.getName());
            for (FieldDef f : timeoutFields()) {
                if (!has.contains(f.getName())) {
                    throw new IllegalArgumentException("the ROE model already has a message " + TIMEOUT_MESSAGE
                        + " without the field '" + f.getName() + "' that request-reply uses; rename or remove that"
                        + " message, or add the field");
                }
            }
        }
        planHandlers(appRoot, plan);
        Path main = AppIntrospector.resolveMainJavaFile(appRoot, requester);
        String mainSource = Files.readString(main);
        if (!mainSource.contains(BUSES_MARKER) && !mainSource.contains("@AppInjectionPoint")) {
            throw new IllegalStateException(main + " has no @AppInjectionPoint to place the request-reply bus"
                + " configuration beside; it is not a Main App Builder generated");
        }
        plan.configChanged = wireConfig(plan);
        return plan;
    }

    /** True when {@code service} runs as several partitions, which request-reply does not support yet. */
    static boolean isPartitioned(Path appRoot, String service) throws IOException {
        Map<String, String> tokens = AppIntrospector.loadAppParams(appRoot).getTokenMap();
        Document config = ServiceClientEditor.loadConfig(ConnectorSupport.configPath(appRoot, tokens));
        boolean partitioned;
        try {
            ServiceClientEditor.engineName(config, tokens, TokenUtils.toKebabCase(service));
            partitioned = false;
        } catch (IllegalArgumentException several) {
            partitioned = true;
        }
        return partitioned;
    }

    /** Java source with its line and block comments removed, for telling a real call from one a comment mentions. */
    static String withoutComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\\n]*", " ");
    }

    /** The one engine serving {@code kebab}: a partitioned service has several, and a requester or target has one. */
    private static String singleEngine(Document config, Map<String, String> tokens, String kebab, String role) {
        String engine;
        try {
            engine = ServiceClientEditor.engineName(config, tokens, kebab);
        } catch (IllegalArgumentException partitioned) {
            throw new IllegalArgumentException("service '" + kebab + "' runs as several partitions, and request-reply"
                + " pairs one engine that " + role + " with one engine; partitioned services are not supported yet", partitioned);
        }
        return engine;
    }

    /** The fully qualified class of an operation's message, which must be in the shared ROE model. */
    private static String roeType(Path appRoot, String target, String operation, String message, String roeNamespace)
            throws IOException {
        // against ROE itself, never the target's model first: a same-named message of the target's own model must not
        // hide the ROE message the operation uses
        boolean qualifiedElsewhere = message.contains(".") && !message.equals(roeNamespace + "." + simpleName(message));
        boolean inRoe = MessageIntrospector.getMessage(appRoot, null, simpleName(message),
            FieldEditor.ModelScope.ROE_MESSAGES) != null;
        String fqn = roeNamespace + "." + simpleName(message);
        if (qualifiedElsewhere || !inRoe) {
            throw new IllegalArgumentException("operation '" + operation + "' of " + target + " uses " + message
                + ", which is not in the shared ROE model; a requester builds against ROE, not against the target's own"
                + " model, so declare request-reply messages in ROE (add_message with scope ROE)");
        }
        return fqn;
    }

    private static String roeNamespace(Path appRoot) throws IOException {
        String ns;
        try {
            Element root = XmlDomUtils.parseXmlDocument(AppIntrospector.resolveRoeMessagesXmlFile(appRoot)).getDocumentElement();
            ns = root.getAttribute("namespace").trim();
        } catch (Exception e) {
            throw new IOException("could not read the ROE model's namespace", e);
        }
        return ns;
    }

    private static void requireOurs(Path file, String marker, String servicePackage) throws IOException {
        if (Files.exists(file) && !Files.readString(file).contains(marker)) {
            throw new IllegalStateException(file + " exists and was not generated by App Builder; move it out of the "
                + servicePackage + ".requests package, which holds generated code");
        }
    }

    // --- configuration ---------------------------------------------------------------------------

    /**
     * The target's client bus, the profiles' request-reply descriptor, the requester's bus and its join.
     *
     * @return true if anything changed.
     */
    private static boolean wireConfig(Plan plan) {
        Document doc = plan.config;
        ServiceClientEditor.ClientBus clientBus = ServiceClientEditor.ensureClientBus(doc, plan.tokens, plan.targetEngine);
        boolean changed = clientBus.changed;

        // the requester connects at the target's client bus address, with request-reply metadata
        String descriptor;
        if (clientBus.generated) {
            descriptor = GENERATED_DESCRIPTOR;
            for (Element env : ServiceClientEditor.profileEnvsWithAppBus(doc)) {
                if (ServiceClientEditor.directChild(env, DESCRIPTOR_VAR) == null) {
                    Element client = ServiceClientEditor.directChild(env, ServiceClientEditor.CLIENT_BUS_VAR);
                    Element rr = doc.createElementNS(env.getNamespaceURI(), DESCRIPTOR_VAR);
                    rr.setTextContent(withRequestReply(client.getTextContent().trim()));
                    env.insertBefore(rr, client.getNextSibling());
                    changed = true;
                }
            }
        } else {
            Matcher var = VARIABLE_ONLY.matcher(clientBus.descriptor.trim());
            if (var.matches()) {
                // a declared bus whose address is a variable: its value is per profile, so is ours (and only a value
                // shows whether it is Solace, which needs a client name of its own)
                String perBus = busVar(plan.bus);
                descriptor = "${" + perBus + "}";
                for (Element env : ServiceClientEditor.profileEnvsWithAppBus(doc)) {
                    Element source = ServiceClientEditor.directChild(env, var.group(1));
                    if (source == null) {
                        Element global = ServiceClientEditor.directChild(doc.getDocumentElement(), "env");
                        source = global == null ? null : ServiceClientEditor.directChild(global, var.group(1));
                    }
                    String value = source != null ? source.getTextContent().trim() : var.group(2);
                    if (value == null || value.isEmpty()) {
                        throw new IllegalStateException("the client bus of " + plan.targetEngine + " takes its address"
                            + " from " + var.group(1) + ", which neither a profile nor the global <env> sets; set it first");
                    }
                    if (ServiceClientEditor.directChild(env, perBus) == null) {
                        Element rr = doc.createElementNS(env.getNamespaceURI(), perBus);
                        rr.setTextContent(withRequestReply(value));
                        env.appendChild(rr);
                        changed = true;
                    }
                }
            } else {
                descriptor = withRequestReply(clientBus.descriptor);
            }
        }
        String requestsKey = clientBus.requestsKey == null ? plan.targetEngine : clientBus.requestsKey;

        Element root = doc.getDocumentElement();
        String ns = root.getNamespaceURI();
        Element buses = XmlDomUtils.getOrCreateChild(root, "buses");
        Element existing = ServiceClientEditor.childNamed(buses, "bus", plan.bus);
        if (existing != null && !requestsKey.equals(requestsKeyOf(existing))) {
            throw new IllegalStateException("config.xml already has a bus named " + plan.bus + " whose requests go to "
                + requestsKeyOf(existing) + ", not " + requestsKey + ": two service pairs give the same name. Rename one of"
                + " the services, or disable the other pair's request-reply first");
        }
        // Replies come back on one bus per requester, whichever target sent them: on loopback the replies topic is the
        // same for every target, so a responses channel joined on each target's bus delivers each reply once per bus.
        // A target whose client bus is at an address of its own (a developer's declared bus) is answered on its own bus.
        boolean ownReplies = !GENERATED_DESCRIPTOR.equals(descriptor);
        if (existing == null) {
            Element bus = doc.createElementNS(ns, "bus");
            bus.setAttribute("name", plan.bus);
            bus.setAttribute("descriptor", descriptor);
            Element channels = doc.createElementNS(ns, "channels");
            channels.appendChild(channel(doc, ns, "requests", "1", requestsKey));
            if (ownReplies) channels.appendChild(channel(doc, ns, "responses", "2", "${clientId}"));
            bus.appendChild(channels);
            buses.appendChild(bus);
            changed = true;
        }
        String repliesBus = repliesBus(plan.requesterKebab);
        if (!ownReplies && ServiceClientEditor.childNamed(buses, "bus", repliesBus) == null) {
            Element bus = doc.createElementNS(ns, "bus");
            bus.setAttribute("name", repliesBus);
            bus.setAttribute("descriptor", GENERATED_DESCRIPTOR);
            Element channels = doc.createElementNS(ns, "channels");
            channels.appendChild(channel(doc, ns, "responses", "2", "${clientId}"));
            bus.appendChild(channels);
            buses.appendChild(bus);
            changed = true;
        }

        String template = ConnectorSupport.serviceFullName(plan.tokens, plan.requesterKebab) + "-template";
        boolean found = false;
        for (Element app : apps(doc)) {
            Element messaging = template.equals(app.getAttribute("name"))
                ? ServiceClientEditor.directChild(app, "messaging") : null;
            found |= messaging != null;
            if (messaging != null && ServiceClientEditor.childNamed(messaging, "bus", plan.bus) == null) {
                Element join = doc.createElementNS(ns, "bus");
                join.setAttribute("name", plan.bus);
                Element channels = doc.createElementNS(ns, "channels");
                // listed so the requester can SEND on it (a service sends only on channels it lists), not joined
                Element requests = doc.createElementNS(ns, "channel");
                requests.setAttribute("name", "requests");
                requests.setAttribute("join", "false");
                channels.appendChild(requests);
                if (ownReplies) channels.appendChild(repliesJoin(doc, ns, plan.requesterEngine));
                join.appendChild(channels);
                messaging.appendChild(join);
                changed = true;
            }
            if (messaging != null && !ownReplies && ServiceClientEditor.childNamed(messaging, "bus", repliesBus) == null) {
                Element join = doc.createElementNS(ns, "bus");
                join.setAttribute("name", repliesBus);
                Element channels = doc.createElementNS(ns, "channels");
                channels.appendChild(repliesJoin(doc, ns, plan.requesterEngine));
                join.appendChild(channels);
                messaging.appendChild(join);
                changed = true;
            }
        }
        if (!found) {
            throw new IllegalStateException("config.xml has no <app name=\"" + template + "\"> with a <messaging> block,"
                + " so there is nowhere to join " + plan.requesterKebab + " to its replies");
        }
        return changed;
    }

    /** The key a bus's requests channel is configured with, or null. */
    private static String requestsKeyOf(Element bus) {
        String key = null;
        Element channels = ServiceClientEditor.directChild(bus, "channels");
        if (channels != null) {
            for (Element channel : ServiceClientEditor.elementChildren(channels)) {
                Element k = ServiceClientEditor.directChild(channel, "key");
                if ("requests".equals(channel.getAttribute("name")) && k != null) key = k.getTextContent().trim();
            }
        }
        return key;
    }

    /** The requester's replies, joined and filtered to its own engine name. */
    private static Element repliesJoin(Document doc, String ns, String requesterEngine) {
        Element responses = doc.createElementNS(ns, "channel");
        responses.setAttribute("name", "responses");
        responses.setAttribute("join", "true");
        Element filter = doc.createElementNS(ns, "filter");
        filter.setTextContent("clientId=" + requesterEngine);
        responses.appendChild(filter);
        return responses;
    }

    static String repliesBus(String requesterKebab) {
        return requesterKebab + "-replies";
    }

    /** A client bus address plus request-reply metadata, and on Solace a client name of its own. */
    static String withRequestReply(String descriptor) {
        String out = descriptor;
        if (!out.contains(METADATA_V3)) out = out + "&" + METADATA_V3;
        if (out.startsWith("solace://") && !out.contains(SOLACE_CLIENT_ID)) out = out + "&" + SOLACE_CLIENT_ID;
        return out;
    }

    private static Element channel(Document doc, String ns, String name, String id, String key) {
        Element channel = doc.createElementNS(ns, "channel");
        channel.setAttribute("name", name);
        channel.setAttribute("id", id);
        Element qos = doc.createElementNS(ns, "qos");
        qos.setTextContent("Guaranteed");
        channel.appendChild(qos);
        Element keyElement = doc.createElementNS(ns, "key");
        keyElement.setTextContent(key);
        channel.appendChild(keyElement);
        return channel;
    }

    /** Remove the requester's bus and join; the profiles' descriptor goes with the last such bus. */
    private static boolean removeBus(Document doc, Map<String, String> tokens, String requesterKebab, String busName) {
        boolean changed = false;
        Element bus = busElement(doc, busName);
        if (bus != null) {
            XmlDomUtils.removeElement(bus);
            changed = true;
        }
        String template = ConnectorSupport.serviceFullName(tokens, requesterKebab) + "-template";
        for (Element app : apps(doc)) {
            Element messaging = template.equals(app.getAttribute("name"))
                ? ServiceClientEditor.directChild(app, "messaging") : null;
            Element join = messaging == null ? null : ServiceClientEditor.childNamed(messaging, "bus", busName);
            if (join != null) {
                XmlDomUtils.removeElement(join);
                changed = true;
            }
        }
        // the replies bus goes with this requester's last bus to a target
        boolean otherTargets = false;
        Element allBuses = XmlDomUtils.getElementByPath(doc.getDocumentElement(), Collections.singletonList("buses"));
        if (allBuses != null) {
            for (Element b : ServiceClientEditor.elementChildren(allBuses)) {
                otherTargets |= b.getAttribute("name").startsWith(requesterKebab + "-to-");
            }
        }
        if (!otherTargets) {
            Element replies = busElement(doc, repliesBus(requesterKebab));
            if (replies != null) {
                XmlDomUtils.removeElement(replies);
                changed = true;
            }
            for (Element app : apps(doc)) {
                Element messaging = template.equals(app.getAttribute("name"))
                    ? ServiceClientEditor.directChild(app, "messaging") : null;
                Element join = messaging == null ? null
                    : ServiceClientEditor.childNamed(messaging, "bus", repliesBus(requesterKebab));
                if (join != null) {
                    XmlDomUtils.removeElement(join);
                    changed = true;
                }
            }
        }
        String perBus = busVar(busName);
        for (Element env : ServiceClientEditor.profileEnvsWithAppBus(doc)) {
            Element var = ServiceClientEditor.directChild(env, perBus);
            if (var != null) {
                XmlDomUtils.removeElement(var);
                changed = true;
            }
        }
        if (changed && !anyGeneratedBusLeft(doc)) {
            for (Element env : ServiceClientEditor.profileEnvsWithAppBus(doc)) {
                Element var = ServiceClientEditor.directChild(env, DESCRIPTOR_VAR);
                if (var != null) XmlDomUtils.removeElement(var);
            }
        }
        return changed;
    }

    private static boolean anyGeneratedBusLeft(Document doc) {
        Element buses = XmlDomUtils.getElementByPath(doc.getDocumentElement(), Collections.singletonList("buses"));
        boolean left = false;
        if (buses != null) {
            for (Element b : ServiceClientEditor.elementChildren(buses)) {
                left |= GENERATED_DESCRIPTOR.equals(b.getAttribute("descriptor"));
            }
        }
        return left;
    }

    private static Element busElement(Document doc, String busName) {
        Element buses = XmlDomUtils.getElementByPath(doc.getDocumentElement(), Collections.singletonList("buses"));
        return buses == null ? null : ServiceClientEditor.childNamed(buses, "bus", busName);
    }

    private static List<Element> apps(Document doc) {
        List<Element> out = new ArrayList<>();
        org.w3c.dom.NodeList list = doc.getElementsByTagNameNS("*", "app");
        for (int i = 0; i < list.getLength(); i++) out.add((Element) list.item(i));
        return out;
    }

    // --- code ------------------------------------------------------------------------------------

    /**
     * Which handlers to add: a reply handler per operation and one timeout handler, each typed to the ROE message
     * (fully qualified, so a same-named message of the requester's own model is never taken for it), skipped when
     * Main already handles that exact type, and named {@code on<Reply>} or, if a method already has that name,
     * {@code on<Reply>From<Target>}. Worked out before anything is written; refused if neither name is free.
     */
    /** The target a generated reply handler's comment names (RequestReplyEditor writes "... sent to <target>: ..."). */
    private static final java.util.regex.Pattern SENT_TO = java.util.regex.Pattern.compile("sent to ([a-z0-9][a-z0-9-]*):");

    private static void planHandlers(Path appRoot, Plan plan) throws IOException {
        List<String> handled = new ArrayList<>();
        // handlers that already pass their reply to RequestReply (the ones an earlier enable generated): no warning for them
        List<String> wired = new ArrayList<>();
        List<String> methods = new ArrayList<>();
        // RUMI-715: the reply types the requester's OTHER targets answer with. A handler that already passes a reply to
        // RequestReply was "written for another target" only if one of them replies with its type; read from the
        // generated comment alone, a handler whose comment was lost (every app of 1.0.36 and 1.0.37) was always one.
        final java.util.Set<String> otherReplies = new java.util.HashSet<>();
        for (RequestReplyTargetDef other : listRequestReplyTargets(appRoot, plan.requesterKebab)) {
            if (!other.getTarget().equals(plan.targetKebab)) {
                for (String operation : other.getOperations()) {
                    final int arrow = operation.lastIndexOf(" -> ");
                    if (arrow >= 0) {
                        otherReplies.add(operation.substring(arrow + 4).trim());
                    }
                }
            }
        }
        for (HandlerDef handler : HandlerIntrospector.listHandlers(appRoot, plan.requesterKebab, true)) {
            String type = handler.getMessageType();
            if (type != null) {
                String fqn = type.contains(".") ? type : JavaSourceEditor.resolveMessageFqn(appRoot, plan.requesterKebab, type);
                handled.add(fqn == null ? type : fqn);
                String body = handler.getBody() == null ? "" : handler.getBody();
                // the CALL is looked for in the code, never in a comment (a TODO quoting the old warning is not a call;
                // review of #72); the target the generated handler names is in its comment, so that is read from the whole body
                String code = withoutComments(body);
                boolean calls = code.contains("RequestReply.of(") && code.contains(".onReply(");
                // Whom it was generated for: its comment names the target ("sent to <target>:"). A handler whose
                // comment was lost (1.0.36, 1.0.37) is another target's only if one of them replies with its type;
                // a comment naming another target is believed even when that target's api.xml cannot be read
                // (review of #79).
                java.util.regex.Matcher named = SENT_TO.matcher(body);
                String namedTarget = named.find() ? named.group(1) : null;
                boolean forThisTarget = namedTarget != null ? namedTarget.equals(plan.targetKebab)
                                                            : !otherReplies.contains(simpleName(type));
                if (calls && forThisTarget) {
                    wired.add(fqn == null ? type : fqn);
                }
                else if (calls) {
                    plan.alsoReceives.add(fqn == null ? type : fqn);
                }
            }
            methods.add(handler.getMethodName());
        }
        for (Map.Entry<String, String[]> op : plan.operations.entrySet()) {
            String fqn = op.getValue()[1];
            String local = JavaSourceEditor.resolveMessageFqn(appRoot, plan.requesterKebab, simpleName(fqn));
            if (local != null && !local.equals(fqn)) {
                // Main imports single types: a handler for the ROE type beside the requester's own same-named one
                // would put two imports of one simple name in Main, which does not compile
                throw new IllegalStateException(TokenUtils.possessive(plan.requesterKebab) + " own model also has a message named "
                    + simpleName(fqn) + ", the reply type of " + TokenUtils.possessive(plan.targetKebab) + " " + op.getKey() + " ("
                    + fqn + "); rename one of them before enabling request-reply");
            }
            if (handled.contains(fqn)) {
                // RUMI-691: only a handler that does not already call RequestReply's onReply is worth a warning
                if (plan.alsoReceives.contains(fqn)) {
                    // it already calls onReply (generated for another target): it now gets this target's replies too
                    if (!plan.sharedWiredReplies.contains(simpleName(fqn))) plan.sharedWiredReplies.add(simpleName(fqn));
                }
                else if (!wired.contains(fqn) && !plan.sharedReplies.contains(simpleName(fqn))) {
                    plan.sharedReplies.add(simpleName(fqn));
                }
            } else {
                String method = freeMethod(methods, "on" + simpleName(fqn), plan);
                plan.replyHandlers.add(new String[] {method, fqn, op.getKey()});
                handled.add(fqn);
                methods.add(method);
            }
        }
        String timeout = plan.roeNamespace + "." + TIMEOUT_MESSAGE;
        if (!handled.contains(timeout)) {
            plan.timeoutHandler = freeMethod(methods, "on" + TIMEOUT_MESSAGE, plan);
        }
    }

    private static String freeMethod(List<String> taken, String name, Plan plan) {
        String alternative = name + "From" + TokenUtils.toPascalCase(plan.targetKebab);
        String free = !taken.contains(name) ? name : (!taken.contains(alternative) ? alternative : null);
        if (free == null) {
            throw new IllegalStateException(TokenUtils.possessive(plan.requesterKebab) + " Main already has methods named " + name + " and "
                + alternative + " that handle other messages; rename one so a handler can be added");
        }
        return free;
    }

    /** Adds the handlers {@link #planHandlers} chose. */
    private static boolean addHandlers(Path appRoot, Plan plan, boolean dryRun, ChangeSet.Builder cs) throws IOException {
        // RequestReply, never the target's class: a reply type can be shared by several targets, and disabling one
        // target deletes its class but must leave Main compiling
        String calls = "RequestReply.of(_engine, _messageSender)";
        List<String> imports = List.of(plan.servicePackage + ".requests.RequestReply");
        boolean changed = false;
        // an agent's engine asks (RUMI-642) are answered by its generated Main, which records the reply with the turn
        // An agent's Main with answerEngineReply (RUMI-642) takes the replies to its turns' ask_engine first; any other
        // reply is to a request the agent's own code sent (enable_request_reply_with serves agents too), so it goes on to
        // RequestReply as in any service (review of #64). An agent generated earlier has no answerEngineReply.
        boolean agent = AppIntrospector.resolveServiceType(appRoot, plan.requesterKebab) == ServiceBuilder.ServiceType.AGENT
            && Files.readString(AppIntrospector.resolveMainJavaFile(appRoot, plan.requesterKebab)).contains("boolean answerEngineReply(");
        for (String[] handler : plan.replyHandlers) {
            changed |= addHandler(appRoot, plan.requesterKebab, handler[0], handler[1],
                (agent
                 ? "// A reply to an ask_engine of one of this agent's turns is recorded with the turn and passed to the tool call.\n"
                   + "if (!answerEngineReply(message, repository) && " + calls + ".onReply(message.getRequestId())) {\n"
                 : "if (" + calls + ".onReply(message.getRequestId())) {\n")
                  + "    // The reply to a " + handler[2] + " request this service sent to " + plan.targetKebab
                  + ": find the context you\n"
                  + "    // stored for it by message.getRequestId(), act on it, and remove it.\n"
                  + "}", imports, dryRun, cs);
        }
        if (plan.timeoutHandler != null) {
            changed |= addHandler(appRoot, plan.requesterKebab, plan.timeoutHandler, plan.roeNamespace + "." + TIMEOUT_MESSAGE,
                "if (" + calls + ".onTimeout(message)) {\n"
                + "    // No reply in time to request message.getForRequest() (message.getOperation(), to\n"
                + "    // message.getTargetEngine()). If you still hold a context for it, give up or send it again.\n"
                + "}", imports, dryRun, cs);
        }
        return changed;
    }

    static final String BUSES_MARKER = "// @request-reply-buses";

    /**
     * An injection point in Main that gives each request-reply bus its own loopback connection
     * ({@code RequestReply.configureBuses}), once per requester, before Main's first injection point.
     */
    private static boolean addBusConfigurer(Path appRoot, Plan plan, boolean dryRun, ChangeSet.Builder cs) throws IOException {
        Path main = AppIntrospector.resolveMainJavaFile(appRoot, plan.requesterKebab);
        String source = Files.readString(main);
        boolean added = false;
        int at = source.indexOf("@AppInjectionPoint");
        if (!source.contains(BUSES_MARKER) && at >= 0) {
            int lineStart = source.lastIndexOf('\n', at) + 1;
            String indent = source.substring(lineStart, at);
            String method = indent + BUSES_MARKER + ": each request-reply bus connects on its own on loopback (see"
                + " RequestReply.configureBuses)\n"
                + indent + "@AppInjectionPoint\n"
                + indent + "public void configureRequestReplyBuses(final com.neeve.aep.AepEngineDescriptor descriptor) {\n"
                + indent + "    " + plan.servicePackage + ".requests.RequestReply.configureBuses(descriptor);\n"
                + indent + "}\n\n";
            if (!dryRun) Files.writeString(main, source.substring(0, lineStart) + method + source.substring(lineStart));
            cs.addModified(main);
            added = true;
        }
        return added;
    }

    private static boolean addHandler(Path appRoot, String service, String method, String message, String body,
                                      List<String> imports, boolean dryRun, ChangeSet.Builder cs) throws IOException {
        ChangeSet added = JavaSourceEditor.addHandler(appRoot, service, method, message, body, imports, dryRun);
        if (added.isNoop()) {
            throw new IllegalStateException("could not add " + method + " to " + TokenUtils.possessive(service) + " Main: " + added.getReason());
        }
        for (Path file : added.getFilesModified()) cs.addModified(file);
        return true;
    }

    /**
     * Files in the service's code tree, other than the class itself, that name the class. Main counts: the app sends
     * from its handlers. The generated reply handlers name only {@code RequestReply}, which disabling leaves.
     */
    private static List<String> usersOf(Path serviceSourceDir, String className, Path classFile) throws IOException {
        List<String> users = new ArrayList<>();
        Pattern word = Pattern.compile("\\b" + Pattern.quote(className) + "\\b");
        try (Stream<Path> files = Files.walk(serviceSourceDir)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                if (!f.equals(classFile) && word.matcher(Files.readString(f)).find()) users.add(f.getFileName().toString());
            }
        }
        return users;
    }

    private static List<String> operationsOf(Path appRoot, String targetKebab) {
        List<String> out = new ArrayList<>();
        try {
            for (ApiOperationDef op : ApiIntrospector.listOperations(appRoot, targetKebab)) {
                out.add(op.getName() + "(" + simpleName(op.getInMessage()) + ")"
                    + (op.getOutMessage() == null || op.getOutMessage().isBlank() ? "" : " -> " + simpleName(op.getOutMessage())));
            }
        } catch (IOException | RuntimeException unreadable) {
            out = new ArrayList<>(); // the target was removed or its api.xml is unreadable: list the class without them
        }
        return out;
    }

    private static List<FieldDef> timeoutFields() {
        List<FieldDef> fields = new ArrayList<>();
        for (String field : TIMEOUT_FIELDS) {
            String[] nameType = field.split(":");
            fields.add(new FieldDef(nameType[0], nameType.length > 1 ? nameType[1] : "String", Collections.emptyMap()));
        }
        return fields;
    }

    /** The per-profile variable holding the address of a bus to a declared client bus, e.g. CALLER_TO_ORDERS_BUS_DESCRIPTOR. */
    static String busVar(String busName) {
        return busName.toUpperCase(java.util.Locale.ROOT).replace('-', '_') + "_BUS_DESCRIPTOR";
    }

    static String busName(String requesterKebab, String targetKebab) {
        return requesterKebab + "-to-" + targetKebab;
    }

    static String className(String targetKebab) {
        return TokenUtils.toPascalCase(targetKebab) + "Requests";
    }

    private static String targetOf(String bus, String requesterKebab) {
        String prefix = requesterKebab + "-to-";
        return bus.startsWith(prefix) ? bus.substring(prefix.length()) : bus;
    }

    private static String simpleName(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }

    private static String render(String snippet, Map<String, String> tokens) throws IOException {
        String text;
        try (InputStream in = RequestReplyEditor.class.getResourceAsStream(SNIPPETS + snippet)) {
            if (in == null) throw new IOException(SNIPPETS + snippet + " is missing from the App Builder SDK");
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (Map.Entry<String, String> token : tokens.entrySet()) {
            text = text.replace("{{" + token.getKey() + "}}", token.getValue());
        }
        return text;
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    /** What an enable will do, worked out before anything is written. */
    private static final class Plan {
        Map<String, String> tokens;
        String requesterKebab;
        String targetKebab;
        String requesterEngine;
        String targetEngine;
        String roeNamespace;
        String appPackage;
        String servicePackage;
        String bus;
        String className;
        Path configPath;
        Document config;
        Path supportFile;
        Path targetFile;
        boolean needTimeoutMessage;
        boolean configChanged;
        /** Request-reply operations: name -> {request class, reply class}. */
        final Map<String, String[]> operations = new LinkedHashMap<>();
        final List<String> oneWay = new ArrayList<>();
        /** Reply types Main already handled: those handlers must call RequestReply.onReply themselves. */
        final List<String> sharedReplies = new ArrayList<>();
        /** Reply types whose handler, generated for another target, already calls onReply: it now gets this target's too. */
        final List<String> sharedWiredReplies = new ArrayList<>();
        /** Handled types whose handler calls onReply but was generated for another target. */
        final List<String> alsoReceives = new ArrayList<>();
        /** Reply handlers to add: {method, reply class, operation}. */
        final List<String[]> replyHandlers = new ArrayList<>();
        /** The timeout handler's method name, or null when Main handles RequestReplyTimeout already. */
        String timeoutHandler;

        Map<String, String> supportTokens() {
            Map<String, String> t = new HashMap<>();
            t.put("ServicePackage", servicePackage);
            t.put("AppPackageName", appPackage);
            t.put("AppTokenName", tokens.get(TokenUtils.toToken("AppTokenName")));
            t.put("ServicePackageName", TokenUtils.toPackagePath(requesterKebab));
            t.put("RequesterEngine", requesterEngine);
            t.put("RoeNamespace", roeNamespace);
            t.put("RequesterService", requesterKebab);
            return t;
        }

        Map<String, String> targetTokens() {
            Map<String, String> t = new HashMap<>();
            t.put("ServicePackage", servicePackage);
            t.put("TargetEngine", targetEngine);
            t.put("TargetService", targetKebab);
            t.put("BusName", bus);
            t.put("ClassName", className);
            StringBuilder imports = new StringBuilder();
            StringBuilder methods = new StringBuilder();
            List<String> imported = new ArrayList<>();
            for (Map.Entry<String, String[]> op : operations.entrySet()) {
                for (String type : op.getValue()) {
                    if (!imported.contains(type)) {
                        imports.append("import ").append(type).append(";\n");
                        imported.add(type);
                    }
                }
                methods.append(methodsFor(op.getKey(), op.getValue()));
            }
            t.put("Imports", imports.toString().trim());
            t.put("Operations", methods.toString());
            return t;
        }

        /**
         * The target class with a method pair added for each operation it lacks, and the imports those need; null when
         * it lacks none. A method the developer renamed or removed is added again only if its name is free.
         */
        String withMissingOperations(String source) {
            StringBuilder methods = new StringBuilder();
            List<String> imports = new ArrayList<>();
            for (Map.Entry<String, String[]> op : operations.entrySet()) {
                if (!source.contains(" " + op.getKey() + "(final ")) {
                    methods.append(methodsFor(op.getKey(), op.getValue()));
                    for (String type : op.getValue()) {
                        if (!source.contains("import " + type + ";") && !imports.contains(type)) imports.add(type);
                    }
                }
            }
            String out = null;
            int end = source.lastIndexOf('}');
            if (methods.length() > 0 && end > 0) {
                String body = source.substring(0, end) + methods.toString().replaceFirst("^\n", "") + source.substring(end);
                StringBuilder lines = new StringBuilder();
                for (String type : imports) lines.append("import ").append(type).append(";\n");
                int firstImport = body.indexOf("\nimport ");
                out = imports.isEmpty() || firstImport < 0
                    ? body
                    : body.substring(0, firstImport + 1) + lines + body.substring(firstImport + 1);
            }
            return out;
        }

        /** The two send methods for one operation: a fresh request id, or one the caller reuses. */
        private String methodsFor(String operation, String[] types) {
            String request = simpleName(types[0]);
            String reply = simpleName(types[1]);
            return "\n    /**\n     * Sends a {@code " + request + "} to " + TokenUtils.possessive(targetKebab) + " " + operation + " operation; its {@code "
                + reply + "} arrives later at this service's handler for it.\n     *\n"
                + "     * @return the request id: store your context under it, in this transaction\n     */\n"
                + "    public long " + operation + "(final " + request + " request, final long timeoutMillis) {\n"
                + "        return " + operation + "(request, _requests.nextRequestId(), timeoutMillis);\n"
                + "    }\n"
                + "\n    /** As above with a request id of your own: a re-sent request reuses the id it was first sent with. */\n"
                + "    public long " + operation + "(final " + request + " request, final long requestId, final long timeoutMillis) {\n"
                + "        return _requests.send(BUS, TARGET_ENGINE, \"" + operation + "\", request, requestId, timeoutMillis);\n"
                + "    }\n";
        }

        String usage() {
            StringBuilder s = new StringBuilder();
            s.append("From a handler in ").append(requesterKebab).append(": ").append(className)
                .append(".of(_engine, _messageSender).<operation>(request, timeoutMillis) sends without waiting and returns the")
                .append(" request id; store your context under it in the same transaction. The reply arrives at ")
                .append(TokenUtils.possessive(requesterKebab)).append(" handler for the reply type, with the same message.getRequestId(), and a")
                .append(" missing reply at onRequestReplyTimeout. ").append(targetKebab)
                .append(" answers each request with _messageSender.sendReply(request, response).");
            if (operations.isEmpty()) {
                s.append(" ").append(targetKebab).append(" has no request-reply operations yet (add_operation with a")
                    .append(" response; CLI: rumi dev operation add), so ").append(className).append(" has no methods.");
            }
            if (!sharedReplies.isEmpty()) {
                s.append(" Main already handled ").append(String.join(", ", sharedReplies)).append(", so no handler was added")
                    .append(" for it: that handler must call RequestReply.of(_engine, _messageSender).onReply(message.getRequestId())")
                    .append(" and act only when it returns true, or every such reply also times out.");
            }
            if (!sharedWiredReplies.isEmpty()) {
                s.append(" Main's handler for ").append(String.join(", ", sharedWiredReplies)).append(", written for another")
                    .append(" target, now also receives ").append(TokenUtils.possessive(targetKebab)).append(" replies: it already passes them to")
                    .append(" RequestReply, so tell them apart by message.getRequestId() in the context you stored.");
            }
            if (!oneWay.isEmpty()) {
                s.append(" Operations without a response are one-way and get no method: ").append(String.join(", ", oneWay))
                    .append(".");
            }
            return s.toString();
        }
    }
}
