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
import java.nio.file.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.neeve.appbuilder.model.FieldDef;

public class ServiceBuilder {
    public enum ServiceType {
        DRIVER("driver", false),
        CONNECTOR("connector", false),
        PROCESSOR("processor", true),
        WEBSERVICE("webservice", true),
        /** An AI agent (Claude Agent SDK) driven by Rumi messages (RUMI-554/557). State-replicated only. */
        AGENT("agent", true);

        private final String name;
        private final boolean clusterable;

        ServiceType(String name, boolean clusterable) {
            this.name = name;
            this.clusterable = clusterable;
        }

        public String getName() {
            return name;
        }

        public boolean isClusterable() {
            return clusterable;
        }

        public static ServiceType fromString(String value) {
            for (ServiceType type : ServiceType.values()) {
                if (type.name.equalsIgnoreCase(value)) {
                    return type;
                }
            }
            throw new IllegalArgumentException("Unsupported service type: " + value);
        }
    }

    public enum ServiceHAModel {
        STATE_REPLICATION("sr"),
        EVENT_SOURCING("es");

        private final String name;

        ServiceHAModel(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        /**
         * Resolve an HA model from any of the spellings it appears in, case
         * insensitively: the enum constant ({@code STATE_REPLICATION}), the
         * policy name the generated {@code @AppHAPolicy} carries
         * ({@code StateReplication}), or the short template name ({@code sr}).
         *
         * <p>All three are spellings a caller legitimately arrives at — the
         * middle one by reading generated code, which is the most likely place
         * to look. Accepting only one of them made the other two a failed call
         * whose error named a constant nobody had typed.
         */
        public static ServiceHAModel fromString(String value) {
            if (value != null) {
                String normalized = value.trim().replace("_", "");
                for (ServiceHAModel model : ServiceHAModel.values()) {
                    if (model.name.equalsIgnoreCase(value.trim())
                        || model.name().replace("_", "").equalsIgnoreCase(normalized)) {
                        return model;
                    }
                }
            }
            StringBuilder accepted = new StringBuilder();
            for (ServiceHAModel model : ServiceHAModel.values()) {
                if (accepted.length() > 0) accepted.append(", ");
                accepted.append(model.name()).append(" (or '").append(model.name).append("')");
            }
            throw new IllegalArgumentException("Unsupported service HA model: '" + value
                + "'. Accepted: " + accepted + ", case insensitive.");
        }
    }

    public static class ServiceParams {
        private final ApplicationBuilder.AppParams appParams;
        private final String serviceName;
        private final ServiceType serviceType;
        private final ServiceHAModel serviceHAModel;
        private final boolean clustered;
        private final int numPartitions;
        /** Null means "inherit whatever mode the app was scaffolded in". */
        private final Boolean includeSamples;
        private final Map<String, String> tokenMap;

        public ServiceParams(String appRoot,
                             String serviceName,
                             ServiceType serviceType,
                             ServiceHAModel serviceHAModel,
                             boolean clustered,
                             int numPartitions) throws IOException {
            this(appRoot, serviceName, serviceType, serviceHAModel, clustered, numPartitions, null);
        }

        /**
         * @param includeSamples whether this service's scaffold carries worked
         *                       example code, or null to inherit the mode
         *                       recorded in the app's {@code .rumi} descriptor.
         *                       Inheriting is what makes an app scaffolded
         *                       sample-free stay that way as services are added.
         */
        public ServiceParams(String appRoot,
                             String serviceName,
                             ServiceType serviceType,
                             ServiceHAModel serviceHAModel,
                             boolean clustered,
                             int numPartitions,
                             Boolean includeSamples) throws IOException {
            if (appRoot == null || appRoot.isEmpty()) {
                throw new IllegalArgumentException("app root cannot be null or empty");
            }
            if (serviceName == null || serviceName.isEmpty()) {
                throw new IllegalArgumentException("service name cannot be null or empty");
            }
            if (numPartitions <= 0) {
                throw new IllegalArgumentException("num partitions cannot be negative");
            }
            this.appParams = ApplicationBuilder.AppParams.read(Paths.get(appRoot));
            this.serviceName = serviceName;
            this.serviceType = serviceType != null ? serviceType : ServiceType.PROCESSOR;
            this.serviceHAModel = serviceHAModel;
            if (this.serviceType.isClusterable() && this.serviceHAModel == null) {
                throw new IllegalArgumentException("service HA model must be specified for the '" + this.serviceType.getName() + "' service type.");
            }
            if (this.serviceType == ServiceType.AGENT && this.serviceHAModel != ServiceHAModel.STATE_REPLICATION) {
                // Its conversations live in replicated state and are pushed to a fresh agent process on failover;
                // event sourcing would replay the agent's (non-deterministic) turns instead (docs/design/agent-service.md).
                throw new IllegalArgumentException("the 'agent' service type supports only the STATE_REPLICATION HA model.");
            }
            if (this.serviceType == ServiceType.AGENT && numPartitions != 1) {
                // Every partition would join the agents channel on the same name and answer every request:
                // two model turns, two replies, one workspace.
                throw new IllegalArgumentException("an 'agent' service has exactly one partition (it may be clustered for HA).");
            }
            this.clustered = clustered;
            if (!this.serviceType.isClusterable() && this.clustered) {
                throw new IllegalArgumentException("the '" + this.serviceType.getName() + "' service type is not clusterable.");
            }
            this.numPartitions = numPartitions;
            this.includeSamples = includeSamples;
            this.tokenMap = toTokenMap();
        }

        private Map<String, String> toTokenMap() {
            Map<String, String> map = new HashMap<>(appParams.getTokenMap());
            String kebabCase = TokenUtils.toKebabCase(serviceName);
            String slashCase = TokenUtils.toSlashCase(kebabCase);
            String dottedCase = TokenUtils.toPackagePath(kebabCase);
            String parentArtifactId = map.get(TokenUtils.toToken("ParentArtifactId"));
            String serviceArtifactId = parentArtifactId + "-" + kebabCase;
            map.put(TokenUtils.toToken("ServiceDisplayName"), TokenUtils.forDisplay(serviceName));
            map.put(TokenUtils.toToken("ServiceTokenName"), kebabCase);     // e.g., "order-processor"
            map.put(TokenUtils.toToken("ServiceClassPrefix"), classPrefix(kebabCase)); // e.g., "OrderProcessor"
            map.put(TokenUtils.toToken("ServiceName"), map.get(TokenUtils.toToken("AppTokenName")) + "-" + kebabCase); // e.g., "tradingsystem-order-processor"
            map.put(TokenUtils.toToken("ServicePackageName"), dottedCase);  // e.g., "order.processor"
            map.put(TokenUtils.toToken("ServicePackagePath"), slashCase);      // e.g., "order/processor"
            map.put(TokenUtils.toToken("ServiceType"), serviceType.getName());
            map.put(TokenUtils.toToken("ServiceHAModel"), serviceHAModel == null || serviceHAModel == ServiceHAModel.STATE_REPLICATION ? "StateReplication" : "EventSourcing");
            map.put(TokenUtils.toToken("ServiceArtifactId"), serviceArtifactId);
            // Default HTTP port for webservice services. The generated config
            // exposes this as an overridable env property; multi-instance
            // deployments must override it to avoid port collisions.
            map.put(TokenUtils.toToken("ServiceHttpPort"), "8080");
            return map;
        }

        public String getServiceName() {
            return serviceName;
        }

        public ApplicationBuilder.AppParams getAppParams() {
            return appParams;
        }

        public ServiceType getServiceType() {
            return serviceType;
        }

        public ServiceHAModel getServiceHAModel() {
            return serviceHAModel;
        }

        public boolean isClustered() {
            return clustered;
        }

        public int getNumPartitions() {
            return numPartitions;
        }

        /**
         * Whether this service's scaffold carries worked example code, falling
         * back to the mode the app itself was scaffolded in.
         */
        public boolean isIncludeSamples() {
            return includeSamples != null ? includeSamples : appParams.isIncludeSamples();
        }

        public Map<String, String> getTokenMap() {
            return tokenMap;
        }
    }

    private void updateParentPom(Path appRoot, ServiceParams params) throws IOException {
        // resolve pom to be updated
        Path pomPath = appRoot.resolve("pom.xml");

        // get the token map
        Map<String, String> tokens = params.getTokenMap();

        // prepare service module line to be added
        String serviceModuleLine = "        <module>" + tokens.get(TokenUtils.toToken("ServiceArtifactId")) + "</module>";

        // prepare system module line that serves as position where the new module line needs to be added
        String systemModuleLine = "<module>" + tokens.get(TokenUtils.toToken("SystemArtifactId")) + "</module>";

        // read the pom
        List<String> lines = Files.readAllLines(pomPath);

        // skip if it's already present
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().equals(serviceModuleLine.trim())) {
                return;
            }
        }

        // find the line to insert before
        int insertIndex = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().equals(systemModuleLine.trim())) {
                insertIndex = i;
                break;
            }
        }

        // insert
        if (insertIndex != -1) {
            lines.add(insertIndex, serviceModuleLine);
            Files.write(pomPath, lines);
        } 
        else {
            throw new IOException("Could not find system module in pom.xml");
        }
    }

    /**
     * The Jackson every module of a generated app resolves (RUMI-581). Equal to the parent template's
     * {@code jackson.version} and the App Builder REST service's; {@code TemplatePinSyncTest} checks both.
     */
    static final String JACKSON_VERSION = "2.18.11";

    private static final String JACKSON_BOM_IMPORT =
          "            <!-- Added by App Builder (RUMI-581): one Jackson for every module of the app. First,\n"
        + "                 because when two imported BOMs manage the same artifact the first one wins. -->\n"
        + "            <dependency>\n"
        + "                <groupId>com.fasterxml.jackson</groupId>\n"
        + "                <artifactId>jackson-bom</artifactId>\n"
        + "                <version>${jackson.version}</version>\n"
        + "                <type>pom</type>\n"
        + "                <scope>import</scope>\n"
        + "            </dependency>";

    /**
     * Makes an app's parent pom manage Jackson, for an app generated before the parent template did (RUMI-581).
     *
     * <p>The webservice and agent templates declare Jackson with no version, because the parent manages it for
     * every module. In an older app's parent nothing does: an agent's jackson-databind would not resolve at all,
     * and a webservice would take Jersey's 2.15.3. A BOM imported in one module would not help, since it manages
     * only that module and the -system module (what the XAR and the in-process runner run) resolves its own. So
     * the import goes into the parent, first in its dependencyManagement, with a {@code jackson.version} property
     * unless the parent already declares one (a developer's own pin is kept). A parent that already imports
     * jackson-bom is left alone.
     */
    static void ensureParentManagesJackson(Path parentPom) throws IOException {
        String pom = new String(Files.readAllBytes(parentPom), java.nio.charset.StandardCharsets.UTF_8);
        if (!pom.contains("<artifactId>jackson-bom</artifactId>")) {
            StringBuilder out = new StringBuilder(pom);
            int dm = pom.indexOf("<dependencyManagement>");
            int deps = dm < 0 ? -1 : pom.indexOf("<dependencies>", dm);
            if (deps >= 0) {
                int lineEnd = pom.indexOf('\n', deps);
                out.insert(lineEnd + 1, JACKSON_BOM_IMPORT + "\n");
            }
            else {
                int top = pom.indexOf("\n    <dependencies>");
                if (top < 0) {
                    throw new IOException("Could not find where to manage Jackson in " + parentPom
                        + ": it has no <dependencyManagement> and no <dependencies>");
                }
                out.insert(top + 1, "    <dependencyManagement>\n        <dependencies>\n" + JACKSON_BOM_IMPORT
                    + "\n        </dependencies>\n    </dependencyManagement>\n\n");
            }
            // the property after the bom, so the bom's offsets above were taken on the unchanged text
            if (!pom.contains("<jackson.version>")) {
                int props = out.indexOf("<properties>");
                if (props >= 0) {
                    int lineEnd = out.indexOf("\n", props);
                    out.insert(lineEnd + 1, "        <jackson.version>" + JACKSON_VERSION + "</jackson.version>\n");
                }
                else {
                    int project = out.indexOf("\n", out.indexOf("<modelVersion>"));
                    out.insert(project + 1, "    <properties>\n        <jackson.version>" + JACKSON_VERSION
                        + "</jackson.version>\n    </properties>\n");
                }
            }
            Files.write(parentPom, out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private void updateSystemModulePom(Path appRoot, ServiceParams params) throws IOException {
        // get the tokens
        Map<String, String> tokens = params.getTokenMap();

        // resolve the system module pom.xml path
        Path pomPath = appRoot.resolve(tokens.get(TokenUtils.toToken("SystemArtifactId"))).resolve("pom.xml");

        // read the POM content
        List<String> lines = Files.readAllLines(pomPath);
        String closingTag = "</dependencies>";
        String dependencyBlock = String.format(
            "        <dependency>\n" +
            "            <groupId>%s</groupId>\n" +
            "            <artifactId>%s</artifactId>\n" +
            "            <version>${project.version}</version>\n" +
            "        </dependency>",
            tokens.get(TokenUtils.toToken("GroupId")),
            tokens.get(TokenUtils.toToken("ServiceArtifactId"))
        );

        // find the last </dependencies> tag and inject before it
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(closingTag)) {
                lines.add(i, dependencyBlock);
                break;
            }
        }

        // write back the modified pom
        Files.write(pomPath, lines);
    }

    /**
     * The service's name as a class-name prefix, e.g. {@code OrderProcessor}. The
     * {@code ServiceClassPrefix} token and the sample echo message names both use
     * it, so the template's handler always names the messages the builder made.
     */
    static String classPrefix(String serviceName) {
        return TokenUtils.toPascalCase(TokenUtils.toKebabCase(serviceName));
    }

    /** The request message of a sample processor's echo operation (RUMI-459). */
    static String sampleEchoRequest(String serviceName) {
        return classPrefix(serviceName) + "EchoRequest";
    }

    /** The reply message of a sample processor's echo operation (RUMI-459). */
    static String sampleEchoResponse(String serviceName) {
        return classPrefix(serviceName) + "EchoResponse";
    }

    /**
     * Refuse a sample processor whose echo message names the ROE model already
     * holds. Adding a message is a noop when the name exists, so the operation
     * would pair messages of some other shape, the handler would not compile,
     * and removing the processor later would take them with it.
     */
    private static void requireSampleEchoNamesFree(Path appRoot, String serviceName) throws IOException {
        for (String m : new String[] {sampleEchoRequest(serviceName), sampleEchoResponse(serviceName)}) {
            if (MessageIntrospector.getMessage(appRoot, serviceName, m, FieldEditor.ModelScope.ROE_MESSAGES) != null) {
                throw new IllegalArgumentException("the ROE model already has a message " + m
                    + ", which the sample echo operation of '" + serviceName + "' would use; rename that message,"
                    + " choose another service name, or scaffold this service without samples");
            }
        }
    }

    /**
     * Give a sample processor its {@code echo} operation (RUMI-459). The two
     * messages go in the shared ROE model, because a webservice in another
     * module calls the operation through the processor's generated client, and
     * the api.xml resolves its operations against the ROE model. A template
     * cannot write there, so this is done by builder operations, which also
     * allocate the message ids. They are named after the service so two sample
     * processors cannot collide, and the processor template's handler answers
     * the request.
     */
    /**
     * The messages every agent shares, in the app's ROE model: untyped, each naming the agent it is for
     * (docs/design/agent-service.md). Adding one that exists is a no-op, so the second agent service adds
     * nothing. {@code turnId}, never {@code requestId}: that is a reserved field name.
     */
    private static final String[][] SHARED_AGENT_MESSAGES = {
        { "AgentRequest", "agentName", "sessionId", "turnId", "requester", "prompt" },
        { "AgentNotification", "agentName", "requester", "sessionId", "turnId", "seq:Integer", "kind", "payload" },
        { "AgentReply", "agentName", "requester", "sessionId", "turnId", "status", "text" },
        { "AgentStop", "agentName", "requester", "sessionId", "turnId" },
        { "AgentBroadcast", "senderName", "purpose" },
    };

    /**
     * Checked BEFORE anything is written: adding an existing message is a no-op, so an app whose ROE model already
     * has, say, an AgentReply without {@code status} would get an agent that does not compile, reported only at the
     * next build. An existing message must have every field the agent uses.
     */
    static void requireSharedAgentMessagesCompatible(Path appRoot) throws IOException {
        for (String[] message : SHARED_AGENT_MESSAGES) {
            final com.neeve.appbuilder.model.MessageDef existing =
                MessageIntrospector.getMessage(appRoot, null, message[0], FieldEditor.ModelScope.ROE_MESSAGES);
            if (existing != null) {
                final java.util.Set<String> has = new java.util.HashSet<String>();
                for (FieldDef f : existing.getFields()) {
                    has.add(f.getName());
                }
                for (int i = 1; i < message.length; i++) {
                    final String field = message[i].split(":")[0];
                    if (!has.contains(field)) {
                        throw new IllegalArgumentException("the ROE model already has a message " + message[0]
                            + " without the field '" + field + "' that agent services use; rename or remove that message,"
                            + " or add the field, before adding an agent service");
                    }
                }
            }
        }
    }

    static void addSharedAgentMessages(Path appRoot, String serviceName) throws IOException {
        final Map<String, String> none = java.util.Collections.emptyMap();
        for (String[] message : SHARED_AGENT_MESSAGES) {
            final List<FieldDef> fields = new ArrayList<FieldDef>();
            for (int i = 1; i < message.length; i++) {
                final String[] nameType = message[i].split(":");
                fields.add(new FieldDef(nameType[0], nameType.length > 1 ? nameType[1] : "String", none));
            }
            MessageEditor.addMessage(appRoot, serviceName, FieldEditor.ModelScope.ROE_MESSAGES, message[0], fields, false);
        }
    }

    private static void addSampleEchoOperation(Path appRoot, String serviceName) throws IOException {
        String request = sampleEchoRequest(serviceName);
        String response = sampleEchoResponse(serviceName);
        MessageEditor.addMessage(appRoot, serviceName, FieldEditor.ModelScope.ROE_MESSAGES, request,
            java.util.List.of(new com.neeve.appbuilder.model.FieldDef("text", "String", java.util.Map.of())), false);
        MessageEditor.addMessage(appRoot, serviceName, FieldEditor.ModelScope.ROE_MESSAGES, response,
            java.util.List.of(new com.neeve.appbuilder.model.FieldDef("echo", "String", java.util.Map.of()),
                              new com.neeve.appbuilder.model.FieldDef("count", "Long", java.util.Map.of())), false);
        ApiOperationEditor.addOperation(appRoot, serviceName, "echo", request, response, false);
    }

    public ServiceBuilder createService(ServiceParams params) throws Exception {
        // validate
        if (params == null) {
            throw new IllegalArgumentException("params cannot be null");
        }

        // get params
        ApplicationBuilder.AppParams appParams = params.getAppParams();
        Path appRoot = Paths.get(appParams.getAppRoot()).toAbsolutePath();
        String serviceTypeName = params.getServiceType().getName();
        String buildToolName = appParams.getBuildTool().getName();

        // checked before anything is written
        boolean sampleEcho = params.getServiceType() == ServiceType.PROCESSOR && params.isIncludeSamples();
        if (sampleEcho) requireSampleEchoNamesFree(appRoot, params.getServiceName());
        if (params.getServiceType() == ServiceType.AGENT) requireSharedAgentMessagesCompatible(appRoot);

        // extract template to a temp directory
        Path templateDir;
        try {
            String templatePath = String.format("templates/%s/service/%s", buildToolName, serviceTypeName);
            if (params.getServiceHAModel() != null) {
                templatePath = templatePath + "/" + params.getServiceHAModel().getName();
            }
            templateDir = TemplateProcessor.extractTemplateDirectory("rumi-service-template", templatePath, false);
        }
        catch (IOException e) {
            throw new IOException("Failed to extract template for build tool '" + buildToolName + "' and service type '" + serviceTypeName + "'", e);
        }

        // prepare factory id tokens
        List<Integer> availableIds = FactoryIdCollector.collectAvailableFactoryIds(appRoot, 2);
        params.getTokenMap().put(TokenUtils.toToken("ServiceStateModelId"), String.valueOf(availableIds.get(0)));
        params.getTokenMap().put(TokenUtils.toToken("ServiceMessageModelId"), String.valueOf(availableIds.get(1)));

        // generate the service skeleton
        TemplateProcessor.applyTemplate(templateDir, appRoot, params.getTokenMap(), params.isIncludeSamples());

        // inject service config
        ConfigInjector.injectServiceConfig(appRoot, params);

        // inject deployment script updates
        ScriptInjector.injectIntoScripts(appRoot, params);

        // update the system module pom
        updateSystemModulePom(appRoot, params);

        // update the parent pom
        updateParentPom(appRoot, params);

        // a webservice or agent declares Jackson with no version of its own: the parent manages it (RUMI-581)
        if (params.getServiceType() == ServiceType.WEBSERVICE || params.getServiceType() == ServiceType.AGENT) {
            ensureParentManagesJackson(appRoot.resolve("pom.xml"));
        }

        // record the factory ids this service now owns into the app-global ledger
        // so they are never reused even after the service is later removed.
        // First, so a failure below cannot leave them unrecorded.
        FactoryIdCollector.recordAllocatedIds(appRoot);

        // a processor scaffolded with samples gets a working request-reply
        // operation, so a webservice can show calling it through a client
        if (sampleEcho) {
            addSampleEchoOperation(appRoot, params.getServiceName());
        }

        // an agent service talks through the shared agent messages (RUMI-556/557)
        if (params.getServiceType() == ServiceType.AGENT) {
            addSharedAgentMessages(appRoot, params.getServiceName());
        }

        // done
        return this;
    }
}

