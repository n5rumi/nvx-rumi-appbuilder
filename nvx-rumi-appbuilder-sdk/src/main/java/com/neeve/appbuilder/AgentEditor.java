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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.neeve.appbuilder.model.ChangeSet;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Reads and updates what an agent service is configured to be (RUMI-561): its model, how many model turns it may
 * take per request, the tools it may use without asking, the purpose it tells its peers, and its system prompt.
 *
 * <p>Where each lives in a generated app, and why the editor reads it from there rather than assuming it:
 * <ul>
 * <li><b>model, maxTurns, allowedTools</b>: settings on the agent's connector bus descriptor in {@code config.xml}, as
 *     {@code agent_model=${<key>::<default>}}. The key and its default are read from that descriptor; the value is the
 *     global {@code <env>} entry for the key when there is one, else the default. An update writes the global
 *     {@code <env>} entry, nested by the key's dots, and leaves the descriptor alone. A profile's own {@code <env>}
 *     still wins over it, as it does for every DDL variable.</li>
 * <li><b>purpose</b>: the {@code AGENT_PURPOSE} constant in the service's {@code Main.java}.</li>
 * <li><b>systemPrompt</b>: {@code src/main/resources/agent/<agent>/system_prompt.md} in the service's module
 *     ({@code agent/system_prompt.md} in an agent generated before 1.0.38, RUMI-671).</li>
 * </ul>
 * A value that would not work is refused with {@link IllegalArgumentException}, naming the rule, before anything is
 * written.
 */
public final class AgentEditor {
    /** The system prompt's file name, in the agent's own resources (AppIntrospector.agentResource). */
    static final String SYSTEM_PROMPT_FILE = "system_prompt.md";

    static final int MAX_TURNS_LIMIT = 1000;
    static final int MAX_PURPOSE_CHARS = 500;
    static final int MAX_SYSTEM_PROMPT_CHARS = 200_000;
    static final int MAX_TOOL_CHARS = 200;

    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,199}");
    /**
     * Characters that would break the connector descriptor the value is substituted into, or the list itself (% + and #
     * mean something in a URL-style descriptor). A space is fine, and is common: {@code Bash(git status:*)}. The release
     * gate passes such a tool to a running agent and checks what its process receives.
     */
    private static final Pattern TOOL_FORBIDDEN = Pattern.compile("[,&=${}\"<>%+#\\r\\n]");
    private static final Pattern PURPOSE_CONSTANT = Pattern.compile("(static final String AGENT_PURPOSE = )\"((?:[^\"\\\\\\n]|\\\\.)*)\";");

    private AgentEditor() {
    }

    /** What an agent service is configured to be. */
    public static final class AgentConfig {
        private final String model;
        private final int maxTurns;
        private final List<String> allowedTools;
        private final String purpose;
        private final String systemPrompt;

        AgentConfig(final String model, final int maxTurns, final List<String> allowedTools, final String purpose, final String systemPrompt) {
            this.model = model;
            this.maxTurns = maxTurns;
            this.allowedTools = Collections.unmodifiableList(new ArrayList<String>(allowedTools));
            this.purpose = purpose;
            this.systemPrompt = systemPrompt;
        }

        public String getModel() { return model; }
        public int getMaxTurns() { return maxTurns; }
        /** The tools the agent may use without asking; empty means none (its peer tools are always allowed). */
        public List<String> getAllowedTools() { return allowedTools; }
        public String getPurpose() { return purpose; }
        public String getSystemPrompt() { return systemPrompt; }
    }

    /** The agent service's configuration, as the running service would see it. */
    public static AgentConfig getAgentConfig(final Path appRoot, final String serviceName) throws IOException {
        final Layout layout = Layout.of(appRoot, serviceName);
        final Document config = parse(layout.configFile);
        final String model = layout.setting(config, "agent_model");
        final String maxTurns = layout.setting(config, "agent_max_turns");
        final String tools = layout.setting(config, "agent_allowed_tools");
        return new AgentConfig(model, parseMaxTurns(maxTurns), toolList(tools), readPurpose(layout.mainJava),
                               Files.readString(layout.systemPrompt, StandardCharsets.UTF_8));
    }

    /**
     * Updates the given parts of an agent service's configuration; a null argument leaves that part as it is. Every
     * value is checked before anything is written, so a refused update changes nothing.
     *
     * @param allowedTools the tools the agent may use without asking; an empty list means none
     */
    public static ChangeSet updateAgentConfig(final Path appRoot, final String serviceName, final String model, final Integer maxTurns,
                                              final List<String> allowedTools, final String purpose, final String systemPrompt,
                                              final boolean dryRun) throws IOException {
        if (model == null && maxTurns == null && allowedTools == null && purpose == null && systemPrompt == null) {
            throw new IllegalArgumentException("nothing to update: give at least one of model, maxTurns, allowedTools, purpose, systemPrompt");
        }
        final Layout layout = Layout.of(appRoot, serviceName);
        checkModel(model);
        checkMaxTurns(maxTurns);
        checkTools(allowedTools);
        checkPurpose(purpose);
        checkSystemPrompt(systemPrompt);

        final ChangeSet.Builder changes = ChangeSet.builder();
        final List<String> changed = new ArrayList<String>();
        final Document config = parse(layout.configFile);
        boolean configChanged = false;
        if (model != null && !model.equals(layout.setting(config, "agent_model"))) {
            layout.set(config, "agent_model", model);
            configChanged = true;
            changed.add("model");
        }
        if (maxTurns != null && !String.valueOf(maxTurns).equals(layout.setting(config, "agent_max_turns"))) {
            layout.set(config, "agent_max_turns", String.valueOf(maxTurns));
            configChanged = true;
            changed.add("maxTurns");
        }
        if (allowedTools != null && !allowedTools.equals(toolList(layout.setting(config, "agent_allowed_tools")))) {
            layout.set(config, "agent_allowed_tools", allowedTools.isEmpty() ? "none" : String.join(",", allowedTools));
            configChanged = true;
            changed.add("allowedTools");
        }
        // Every file's new content is worked out, and every read that can fail is done, before anything is written:
        // a refused update changes nothing.
        String updatedJava = null;
        if (purpose != null && !purpose.equals(readPurpose(layout.mainJava))) {
            final String java = Files.readString(layout.mainJava, StandardCharsets.UTF_8);
            final Matcher constant = PURPOSE_CONSTANT.matcher(java);
            constant.find();
            updatedJava = java.substring(0, constant.start()) + constant.group(1) + javaLiteral(purpose) + ";"
                          + java.substring(constant.end());
            changes.addModified(layout.mainJava);
            changed.add("purpose");
        }
        final boolean promptChanged = systemPrompt != null
                                      && !systemPrompt.equals(Files.readString(layout.systemPrompt, StandardCharsets.UTF_8));
        if (promptChanged) {
            changes.addModified(layout.systemPrompt);
            changed.add("systemPrompt");
        }
        if (configChanged) {
            changes.addModified(layout.configFile);
        }
        if (!dryRun && configChanged) {
            save(config, layout.configFile);
        }
        if (!dryRun && updatedJava != null) {
            Files.writeString(layout.mainJava, updatedJava, StandardCharsets.UTF_8);
        }
        if (!dryRun && promptChanged) {
            Files.writeString(layout.systemPrompt, systemPrompt, StandardCharsets.UTF_8);
        }
        return changed.isEmpty()
            ? ChangeSet.noop("agent " + layout.serviceName + " already has this configuration")
            : changes.reason("updated " + String.join(", ", changed) + " of agent " + layout.serviceName).applied(!dryRun).build();
    }

    // --- validation ---------------------------------------------------------

    private static void checkModel(final String model) {
        if (model != null && !MODEL.matcher(model).matches()) {
            throw new IllegalArgumentException("model '" + model + "' is not a model id: use letters, digits and . _ : / @ -, "
                                               + "at most 200 characters, for example claude-opus-5-5");
        }
    }

    private static void checkMaxTurns(final Integer maxTurns) {
        if (maxTurns != null && (maxTurns < 1 || maxTurns > MAX_TURNS_LIMIT)) {
            throw new IllegalArgumentException("maxTurns must be between 1 and " + MAX_TURNS_LIMIT + "; got " + maxTurns);
        }
    }

    private static void checkTools(final List<String> tools) {
        if (tools != null) {
            for (String tool : tools) {
                if (tool == null || tool.isBlank() || !tool.equals(tool.trim())) {
                    throw new IllegalArgumentException("allowedTools has an empty tool name, or one with spaces around it: '" + tool + "'");
                }
                if (tool.length() > MAX_TOOL_CHARS || TOOL_FORBIDDEN.matcher(tool).find()) {
                    throw new IllegalArgumentException("tool '" + tool + "' cannot be allowed: a tool name is at most " + MAX_TOOL_CHARS
                                                       + " characters, with none of , & = $ { } \" < > % + # or a line break "
                                                       + "(it is passed to the agent inside its connector's settings)");
                }
            }
        }
    }

    private static void checkPurpose(final String purpose) {
        if (purpose != null && (purpose.isBlank() || purpose.length() > MAX_PURPOSE_CHARS || purpose.contains("\n") || purpose.contains("\r"))) {
            throw new IllegalArgumentException("purpose must be one line of 1 to " + MAX_PURPOSE_CHARS + " characters: other agents "
                                               + "read it to decide whether to ask this one for help");
        }
    }

    private static void checkSystemPrompt(final String systemPrompt) {
        if (systemPrompt != null && (systemPrompt.isBlank() || systemPrompt.length() > MAX_SYSTEM_PROMPT_CHARS)) {
            throw new IllegalArgumentException("systemPrompt must be 1 to " + MAX_SYSTEM_PROMPT_CHARS + " characters, and not blank");
        }
    }

    // --- reading and writing ------------------------------------------------

    private static int parseMaxTurns(final String value) {
        int turns = 0;
        try {
            turns = Integer.parseInt(value);
        }
        catch (NumberFormatException notANumber) {
            throw new IllegalStateException("the agent's max turns setting is not a number: '" + value + "'");
        }
        return turns;
    }

    private static List<String> toolList(final String value) {
        final List<String> tools = new ArrayList<String>();
        if (value != null && !value.isBlank() && !"none".equals(value) && !"auto".equals(value)) {
            for (String tool : Arrays.asList(value.split(","))) {
                if (!tool.isBlank()) {
                    tools.add(tool.trim());
                }
            }
        }
        return tools;
    }

    private static String readPurpose(final Path mainJava) throws IOException {
        final Matcher constant = PURPOSE_CONSTANT.matcher(Files.readString(mainJava, StandardCharsets.UTF_8));
        if (!constant.find()) {
            throw new IllegalStateException(mainJava + " has no AGENT_PURPOSE constant (static final String AGENT_PURPOSE = \"...\";), "
                                            + "so its purpose cannot be read or changed here");
        }
        return unescape(constant.group(2));
    }

    /** A Java string literal for one line of text. */
    static String javaLiteral(final String text) {
        final StringBuilder literal = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') {
                literal.append('\\').append(c);
            }
            else if (c < 0x20) {
                literal.append(String.format("\\u%04x", (int)c));
            }
            else {
                literal.append(c);
            }
        }
        return literal.append('"').toString();
    }

    static String unescape(final String literal) {
        final StringBuilder text = new StringBuilder();
        int i = 0;
        while (i < literal.length()) {
            final char c = literal.charAt(i);
            if (c == '\\' && i + 1 < literal.length()) {
                final char next = literal.charAt(i + 1);
                if (next == 'u' && i + 5 < literal.length()) {
                    text.append((char)Integer.parseInt(literal.substring(i + 2, i + 6), 16));
                    i += 6;
                }
                else {
                    text.append(next == 'n' ? '\n' : next == 't' ? '\t' : next == 'r' ? '\r' : next);
                    i += 2;
                }
            }
            else {
                text.append(c);
                i++;
            }
        }
        return text.toString();
    }

    private static Document parse(final Path configFile) throws IOException {
        Document document = null;
        try {
            document = XmlDomUtils.parseXmlDocument(configFile);
        }
        catch (Exception unreadable) {
            throw new IOException("could not read " + configFile + ": " + unreadable.getMessage(), unreadable);
        }
        return document;
    }

    private static void save(final Document config, final Path configFile) throws IOException {
        try {
            XmlDomUtils.saveXmlDocument(config, configFile);
        }
        catch (Exception unwritable) {
            throw new IOException("could not write " + configFile + ": " + unwritable.getMessage(), unwritable);
        }
    }

    /**
     * The global env entries this editor writes for an agent (model, max turns, allowed tools), as they are in this
     * config, so removing the service can take them with it: left behind, a later agent of the same name would
     * inherit them instead of its template's defaults. Empty when the agent's bus or a setting is not there.
     */
    static List<Element> configEntries(final Document config, final String busName) {
        final Layout layout = new Layout(null, null, null, null, busName);
        final List<Element> entries = new ArrayList<Element>();
        for (String name : new String[] { "agent_model", "agent_max_turns", "agent_allowed_tools" }) {
            final String key = layout.keyOrNull(config, name);
            final Element entry = key == null ? null : Layout.envEntry(config, key);
            if (entry != null) {
                entries.add(entry);
            }
        }
        return entries;
    }

    /** Where one agent service's configuration lives. */
    private static final class Layout {
        /** {@code name=${key::default}} in a connector descriptor. */
        private static final String SETTING = "(?:^|&)%s=\\$\\{([^:}]+)::([^}]*)\\}";

        final String serviceName;
        final Path configFile;
        final Path mainJava;
        final Path systemPrompt;
        final String busName;

        private Layout(final String serviceName, final Path configFile, final Path mainJava, final Path systemPrompt, final String busName) {
            this.serviceName = serviceName;
            this.configFile = configFile;
            this.mainJava = mainJava;
            this.systemPrompt = systemPrompt;
            this.busName = busName;
        }

        static Layout of(final Path appRoot, final String serviceName) throws IOException {
            final ServiceBuilder.ServiceType type = AppIntrospector.resolveServiceType(appRoot, serviceName);
            if (type != ServiceBuilder.ServiceType.AGENT) {
                throw new IllegalArgumentException("service '" + serviceName + "' is a " + type.getName() + " service, not an agent service");
            }
            final String kebab = TokenUtils.toKebabCase(serviceName);
            final String appToken = AppIntrospector.loadAppParams(appRoot).getAppTokenName();
            return new Layout(kebab, ConfigFragmentEditor.resolveConfigPath(appRoot), AppIntrospector.resolveMainJavaFile(appRoot, serviceName),
                              AppIntrospector.agentResource(AppIntrospector.resolveServiceModuleDir(appRoot, serviceName),
                                                            serviceName, SYSTEM_PROMPT_FILE),
                              appToken + "-" + kebab + "-agent");
        }

        /** The setting's effective value: its global env entry, else the descriptor's default. */
        String setting(final Document config, final String name) {
            final String[] keyAndDefault = keyAndDefault(config, name);
            final Element entry = envEntry(config, keyAndDefault[0]);
            return entry != null ? entry.getTextContent().trim() : keyAndDefault[1];
        }

        void set(final Document config, final String name, final String value) {
            final String key = keyAndDefault(config, name)[0];
            Element entry = envEntry(config, key);
            if (entry == null) {
                entry = ConfigFragmentEditor.navigateOrCreate(config.getDocumentElement(), envPath(key));
            }
            entry.setTextContent(value);
        }

        /** The env entry for a dotted key, nested ({@code <a><b><c>}) or written with the dots ({@code <a.b.c>}). */
        private static Element envEntry(final Document config, final String key) {
            final Element env = ConfigFragmentEditor.navigate(config.getDocumentElement(), List.of("env"));
            Element entry = null;
            if (env != null) {
                entry = ConfigFragmentEditor.navigate(env, List.of(key));
                if (entry == null) {
                    entry = ConfigFragmentEditor.navigate(env, Arrays.asList(key.split("\\.")));
                }
            }
            return entry;
        }

        private static List<String> envPath(final String key) {
            final List<String> path = new ArrayList<String>();
            path.add("env");
            path.addAll(Arrays.asList(key.split("\\.")));
            return path;
        }

        /** The env key a setting reads, or null when the bus or the setting is not there. */
        String keyOrNull(final Document config, final String name) {
            String key = null;
            try {
                key = keyAndDefault(config, name)[0];
            }
            catch (IllegalStateException absent) {
                key = null;
            }
            return key;
        }

        private String[] keyAndDefault(final Document config, final String name) {
            final String descriptor = descriptor(config);
            final Matcher setting = Pattern.compile(String.format(SETTING, Pattern.quote(name))).matcher(descriptor);
            if (!setting.find()) {
                throw new IllegalStateException("the " + busName + " bus descriptor has no " + name + "=${...} setting, so it cannot be "
                                                + "read or changed here: " + descriptor);
            }
            return new String[] { setting.group(1), setting.group(2) };
        }

        private String descriptor(final Document config) {
            String descriptor = null;
            final NodeList buses = config.getElementsByTagNameNS("*", "bus");
            for (int i = 0; i < buses.getLength() && descriptor == null; i++) {
                final Node bus = buses.item(i);
                final Element element = (Element)bus;
                if (busName.equals(element.getAttribute("name")) && element.hasAttribute("descriptor")) {
                    descriptor = element.getAttribute("descriptor");
                }
            }
            if (descriptor == null) {
                throw new IllegalStateException("config.xml declares no bus named " + busName + ", the agent's connector bus");
            }
            return descriptor;
        }
    }
}
