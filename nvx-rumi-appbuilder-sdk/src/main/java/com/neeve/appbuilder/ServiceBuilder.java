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

import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.model.FieldDef;

public class ServiceBuilder {
    public enum ServiceType {
        DRIVER("driver", false),
        CONNECTOR("connector", false),
        PROCESSOR("processor", true),
        WEBSERVICE("webservice", true),
        /** An AI agent (Claude Agent SDK) driven by Rumi messages (RUMI-554/557). State-replicated only. */
        AGENT("agent", true),
        /**
         * Sources, stores and publishes each user's connector credentials (RUMI-644). State-replicated, one partition, one
         * per app. Its config is the processor's plus the credentials bus; its scripts are the processor's.
         */
        CREDENTIAL("credential", true);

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

        /** The scripts template this type uses: a credential service launches as a processor does. */
        public String scriptsTemplateName() {
            return this == CREDENTIAL ? PROCESSOR.name : name;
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
            if (this.serviceType == ServiceType.CREDENTIAL && this.serviceHAModel != ServiceHAModel.STATE_REPLICATION) {
                // its credentials are state; event sourcing would replay its provider calls instead
                throw new IllegalArgumentException("the 'credential' service type supports only the STATE_REPLICATION HA model.");
            }
            if (this.serviceType == ServiceType.CREDENTIAL && numPartitions != 1) {
                // every partition would publish every user's credentials, and the API is called on one engine
                throw new IllegalArgumentException("a 'credential' service has exactly one partition (it may be clustered for HA).");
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
     * the import goes into the parent, first in the PROJECT's dependencyManagement (never a profile's, and never a
     * plugin's dependencies under build), which is created or completed if it is missing or empty, with a
     * {@code jackson.version} property unless the parent already declares one (a developer's own pin is kept).
     * A parent that already imports jackson-bom is left alone. Text edits, not a DOM rewrite, so the rest of the
     * developer's pom keeps its formatting and comments.
     */
    static void ensureParentManagesJackson(Path parentPom) throws IOException {
        String pom = new String(Files.readAllBytes(parentPom), java.nio.charset.StandardCharsets.UTF_8);
        if (!pom.contains("<artifactId>jackson-bom</artifactId>")) {
            // <profiles> and <build> hold blocks of the same names (a profile's own dependencyManagement and
            // properties, a plugin's dependencies, the versions plugin's <properties>): never the project's
            List<int[]> nested = new ArrayList<>();
            nested.addAll(regions(pom, "<profiles>", "</profiles>"));
            nested.addAll(regions(pom, "<build>", "</build>"));
            String withBom = withJacksonBom(pom, parentPom, nested);
            String result = withBom;
            if (!pom.contains("<jackson.version>")) {
                List<int[]> nestedAfter = new ArrayList<>();
                nestedAfter.addAll(regions(withBom, "<profiles>", "</profiles>"));
                nestedAfter.addAll(regions(withBom, "<build>", "</build>"));
                result = withJacksonVersion(withBom, nestedAfter);
            }
            Files.write(parentPom, result.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    /** The import, first in the project's own dependencyManagement, which is created or completed if needed. */
    private static String withJacksonBom(String pom, Path parentPom, List<int[]> nested) throws IOException {
        String result;
        int dm = firstOutside(pom, "<dependencyManagement", nested);
        if (dm >= 0 && pom.startsWith("<dependencyManagement/>", dm)) {
            result = pom.substring(0, dm) + "<dependencyManagement>\n        <dependencies>\n" + JACKSON_BOM_IMPORT
                + "\n        </dependencies>\n    </dependencyManagement>" + pom.substring(dm + "<dependencyManagement/>".length());
        }
        else if (dm >= 0) {
            int dmEnd = pom.indexOf("</dependencyManagement>", dm);
            int deps = pom.indexOf("<dependencies>", dm);
            if (deps >= 0 && deps < dmEnd) {
                int lineEnd = pom.indexOf('\n', deps);
                result = pom.substring(0, lineEnd + 1) + JACKSON_BOM_IMPORT + "\n" + pom.substring(lineEnd + 1);
            }
            else {
                int lineStart = pom.lastIndexOf('\n', dmEnd) + 1;
                result = pom.substring(0, lineStart) + "        <dependencies>\n" + JACKSON_BOM_IMPORT
                    + "\n        </dependencies>\n" + pom.substring(lineStart);
            }
        }
        else {
            int deps = firstOutside(pom, "<dependencies>", nested);
            if (deps < 0) {
                throw new IOException("Could not find where to manage Jackson in " + parentPom
                    + ": it has no <dependencyManagement> and no <dependencies>");
            }
            int lineStart = pom.lastIndexOf('\n', deps) + 1;
            result = pom.substring(0, lineStart) + "    <dependencyManagement>\n        <dependencies>\n"
                + JACKSON_BOM_IMPORT + "\n        </dependencies>\n    </dependencyManagement>\n\n" + pom.substring(lineStart);
        }
        return result;
    }

    /** {@code jackson.version} in the project's own properties, which are created if there are none. */
    private static String withJacksonVersion(String pom, List<int[]> nested) {
        String result;
        String property = "        <jackson.version>" + JACKSON_VERSION + "</jackson.version>\n";
        int props = firstOutside(pom, "<properties>", nested);
        if (props >= 0) {
            int lineEnd = pom.indexOf('\n', props);
            result = pom.substring(0, lineEnd + 1) + property + pom.substring(lineEnd + 1);
        }
        else {
            int lineEnd = pom.indexOf('\n', pom.indexOf("<modelVersion>"));
            result = pom.substring(0, lineEnd + 1) + "    <properties>\n" + property + "    </properties>\n"
                + pom.substring(lineEnd + 1);
        }
        return result;
    }

    /** The [start, end) spans of every {@code open ... close} element in {@code text}. */
    private static List<int[]> regions(String text, String open, String close) {
        List<int[]> spans = new ArrayList<>();
        int from = text.indexOf(open);
        while (from >= 0) {
            int end = text.indexOf(close, from);
            int stop = end < 0 ? text.length() : end + close.length();
            spans.add(new int[] { from, stop });
            from = text.indexOf(open, stop);
        }
        return spans;
    }

    /** The first index of {@code token} that lies in none of the {@code excluded} spans, or -1. */
    private static int firstOutside(String text, String token, List<int[]> excluded) {
        int found = -1;
        int at = text.indexOf(token);
        while (at >= 0 && found < 0) {
            boolean inside = false;
            for (int[] span : excluded) {
                inside |= at >= span[0] && at < span[1];
            }
            if (!inside) {
                found = at;
            }
            at = text.indexOf(token, at + 1);
        }
        return found;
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
    static final String[][] SHARED_AGENT_MESSAGES = {
        // RUMI-642: userId, the user the turn acts for (a long; 0 for none), recorded with the turn
        { "AgentRequest", "agentName", "sessionId", "turnId", "requester", "prompt", "userId:Long" },
        { "AgentNotification", "agentName", "requester", "sessionId", "turnId", "seq:Integer", "kind", "payload" },
        { "AgentReply", "agentName", "requester", "sessionId", "turnId", "status", "text" },
        { "AgentStop", "agentName", "requester", "sessionId", "turnId" },
        { "AgentBroadcast", "senderName", "purpose" },
        // RUMI-591: a calling service schedules this to itself, to time out a call no agent answers
        { "AgentCallTimeout", "agentName", "sessionId", "turnId", "timeoutMillis:Long" },
    };

    /**
     * Checked BEFORE anything is written: adding an existing message is a no-op, so an app whose ROE model already
     * has, say, an AgentReply without {@code status} would get an agent that does not compile, reported only at the
     * next build. An existing message must have every field the agent uses.
     */
    /** Fields added to a shared message after it first shipped: added to an app's existing message, never refused. */
    private static final java.util.Set<String> ADDED_SINCE = java.util.Set.of("AgentRequest.userId");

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
                    if (!has.contains(field) && !ADDED_SINCE.contains(message[0] + "." + field)) {
                        throw new IllegalArgumentException("the ROE model already has a message " + message[0]
                            + " without the field '" + field + "' that agent services use; rename or remove that message,"
                            + " or add the field, before adding an agent service");
                    }
                }
            }
        }
    }

    /** Each file once (every handler re-records its Main.java, every join config.xml); a noop when there are none. */
    /**
     * RUMI-644: the credential service's API, in the shared ROE model, so the services that call it and use its
     * credentials build against it. A user is a long id. No message here but CredentialUpdate carries a secret, and that
     * one goes only to the services subscribed to its connector.
     */
    static final String[][] CREDENTIAL_MESSAGES = {
        { "CredentialSet", "userId:Long", "connector", "fieldsJson" },
        { "CredentialDelete", "userId:Long", "connector" },
        { "CredentialStatusRequest", "userId:Long", "connector" },
        { "CredentialStatus", "userId:Long", "connector", "authType", "status", "expiresAt:Long", "scopes", "label", "lastError" },
        { "CredentialStatusList", "userId:Long", "statusesJson" },
        { "CredentialConnectStart", "userId:Long", "connector", "redirectUri" },
        { "CredentialConnectUrl", "userId:Long", "connector", "authorizeUrl", "lastError" },
        { "CredentialConnectFinish", "userId:Long", "connector", "code", "oauthState", "providerError" },
        { "CredentialUpdate", "userId:Long", "connector", "kind", "url", "headers", "ageLimitMillis:Long", "expiresAt:Long", "revoked:Boolean" },
    };

    /** The credential service's operations: name, request, reply. */
    static final String[][] CREDENTIAL_OPERATIONS = {
        { "setCredential", "CredentialSet", "CredentialStatus" },
        { "deleteCredential", "CredentialDelete", "CredentialStatus" },
        { "getCredentialStatus", "CredentialStatusRequest", "CredentialStatusList" },
        { "startConnect", "CredentialConnectStart", "CredentialConnectUrl" },
        { "finishConnect", "CredentialConnectFinish", "CredentialStatus" },
    };

    /** Before anything is written: one credential service per app, and the app's ROE must not hold other messages of its names. */
    static void requireCredentialServiceAddable(Path appRoot, String serviceName) throws IOException {
        for (String service : ServiceIntrospector.listServiceNames(appRoot)) {
            if (!service.equals(TokenUtils.toKebabCase(serviceName))
                && AppIntrospector.resolveServiceType(appRoot, service) == ServiceType.CREDENTIAL) {
                throw new IllegalArgumentException("the app already has a credential service, '" + service + "': an app has one,"
                    + " which holds every connector's credentials");
            }
        }
        for (String[] message : CREDENTIAL_MESSAGES) {
            final com.neeve.appbuilder.model.MessageDef existing =
                MessageIntrospector.getMessage(appRoot, null, message[0], FieldEditor.ModelScope.ROE_MESSAGES);
            // a credential service removed earlier leaves its API in ROE (other services' handlers still use it): that one
            // is taken as it is; a message of the same name with other fields is refused (review of #66)
            final java.util.Set<String> has = new java.util.HashSet<String>();
            for (FieldDef f : existing == null ? java.util.List.<FieldDef>of() : existing.getFields()) {
                has.add(f.getName());
            }
            for (int i = 1; existing != null && i < message.length; i++) {
                if (!has.contains(message[i].split(":")[0])) {
                    throw new IllegalArgumentException("the ROE model already has a message " + message[0] + " without the field '"
                        + message[i].split(":")[0] + "' the credential service's API uses; rename or remove it first");
                }
            }
        }
    }

    static void addCredentialApi(Path appRoot, String serviceName) throws IOException {
        final Map<String, String> none = java.util.Collections.emptyMap();
        for (String[] message : CREDENTIAL_MESSAGES) {
            final List<FieldDef> fields = new ArrayList<FieldDef>();
            for (int i = 1; i < message.length; i++) {
                final String[] nameType = message[i].split(":");
                fields.add(new FieldDef(nameType[0], nameType.length > 1 ? nameType[1] : "String", none));
            }
            MessageEditor.addMessage(appRoot, serviceName, FieldEditor.ModelScope.ROE_MESSAGES, message[0], fields, false);
        }
        for (String[] op : CREDENTIAL_OPERATIONS) {
            ApiOperationEditor.addOperation(appRoot, serviceName, op[0], op[1], op[2], false);
        }
    }

    static ChangeSet otherServicesChangedFrom(ChangeSet joined, String reason) {
        return otherServicesChangedFrom(joined, reason, List.of());
    }

    /**
     * As above, naming what was left out (RUMI-642: partitioned services, agents from an earlier App Builder). The
     * reason says so even when nothing else changed, so a caller printing it learns why (n5-rumi-cli-developer).
     * ⚠️ The literal {@code "Left out:"} is a contract: {@code rumi dev service add} prints the reason whenever it
     * contains it, noop or not (RUMI-669). Do not reword it.
     */
    static ChangeSet otherServicesChangedFrom(ChangeSet joined, String reason, List<String> leftOut) {
        final String left = leftOut.isEmpty() ? "" : ". Left out: " + String.join("; ", leftOut);
        final java.util.LinkedHashSet<Path> created = new java.util.LinkedHashSet<Path>(joined.getFilesCreated());
        final java.util.LinkedHashSet<Path> modified = new java.util.LinkedHashSet<Path>();
        for (Path p : joined.getFilesModified()) {
            if (!created.contains(p)) modified.add(p);
        }
        return created.isEmpty() && modified.isEmpty()
            ? ChangeSet.noop("no other service was changed" + left)
            : ChangeSet.builder().filesCreated(new ArrayList<Path>(created)).filesModified(new ArrayList<Path>(modified))
                .reason(reason + left).applied(true).build();
    }

    static void addSharedAgentMessages(Path appRoot, String serviceName) throws IOException {
        final Map<String, String> none = java.util.Collections.emptyMap();
        for (String[] message : SHARED_AGENT_MESSAGES) {
            // a message an earlier release added gets the fields added since (userId, RUMI-642): adding fields to a
            // message is compatible, and the AgentCalls written now uses them (review of #64)
            final com.neeve.appbuilder.model.MessageDef existing =
                MessageIntrospector.getMessage(appRoot, null, message[0], FieldEditor.ModelScope.ROE_MESSAGES);
            if (existing != null) {
                final java.util.Set<String> has = new java.util.HashSet<String>();
                for (FieldDef f : existing.getFields()) {
                    has.add(f.getName());
                }
                for (int i = 1; i < message.length; i++) {
                    final String[] nameType = message[i].split(":");
                    if (ADDED_SINCE.contains(message[0] + "." + nameType[0]) && !has.contains(nameType[0])) {
                        FieldEditor.addField(appRoot, serviceName, FieldEditor.ModelScope.ROE_MESSAGES, message[0], nameType[0],
                                             nameType.length > 1 ? nameType[1] : "String", none, false);
                    }
                }
            }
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

    /** What the most recent {@link #createService} call changed beyond the new service itself (RUMI-594). */
    private ChangeSet otherServicesChanged = ChangeSet.noop("no service has been created yet");

    /**
     * The edits the MOST RECENT {@link #createService} call made to services other than the one it created: in an app
     * that has an agent, every service joins the agents' bus (RUMI-591), so adding the app's first agent changes every
     * other service's {@code Main.java}, adds its {@code agents/AgentCalls.java}, and edits {@code config.xml}. Paths
     * are absolute. {@link ChangeSet#noop} when nothing else changed. Read it after each call when calls are chained.
     */
    public ChangeSet getOtherServicesChanged() {
        return otherServicesChanged;
    }

    public ServiceBuilder createService(ServiceParams params) throws Exception {
        otherServicesChanged = ChangeSet.noop("no other service was changed");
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
        if (params.getServiceType() == ServiceType.AGENT) {
            requireSharedAgentMessagesCompatible(appRoot);
            AgentCallers.requireJoinable(appRoot, params.getServiceName());
        }
        if (params.getServiceType() == ServiceType.CREDENTIAL) {
            requireCredentialServiceAddable(appRoot, params.getServiceName());
        }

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

        // record the factory ids this service now owns into the app-global ledger
        // so they are never reused even after the service is later removed.
        // First, so a failure below cannot leave them unrecorded.
        FactoryIdCollector.recordAllocatedIds(appRoot);

        // a webservice or agent declares Jackson with no version of its own: the parent manages it (RUMI-581).
        // After the ledger, which must come first.
        if (params.getServiceType() == ServiceType.WEBSERVICE || params.getServiceType() == ServiceType.AGENT
            || params.getServiceType() == ServiceType.CREDENTIAL) {
            ensureParentManagesJackson(appRoot.resolve("pom.xml"));
        }

        // a processor scaffolded with samples gets a working request-reply
        // operation, so a webservice can show calling it through a client
        if (sampleEcho) {
            addSampleEchoOperation(appRoot, params.getServiceName());
        }

        // the credential service's API: shared messages and its operations (RUMI-644)
        if (params.getServiceType() == ServiceType.CREDENTIAL) {
            addCredentialApi(appRoot, params.getServiceName());
        }

        // an agent service talks through the shared agent messages (RUMI-556/557)
        if (params.getServiceType() == ServiceType.AGENT) {
            addSharedAgentMessages(appRoot, params.getServiceName());
        }

        // every service in an app that has an agent can call it (RUMI-591): an agent joins every other service,
        // and a service added to an app that has one joins on creation
        final ChangeSet.Builder joins = ChangeSet.builder();
        if (params.getServiceType() == ServiceType.AGENT) {
            final List<String> skipped = AgentCallers.joinAll(appRoot, params.getServiceName(), false, joins);
            // the new agent's own files (its peer asks are enabled too) are not the OTHER services'
            final Path ownModule = AppIntrospector.resolveServiceModuleDir(appRoot, params.getServiceName()).toAbsolutePath().normalize();
            final ChangeSet all = joins.build();
            final ChangeSet.Builder others = ChangeSet.builder();
            for (Path f : all.getFilesCreated()) if (!f.toAbsolutePath().normalize().startsWith(ownModule)) others.addCreated(f);
            for (Path f : all.getFilesModified()) if (!f.toAbsolutePath().normalize().startsWith(ownModule)) others.addModified(f);
            otherServicesChanged = otherServicesChangedFrom(others.build(), "every service in the app was enabled for request-reply with "
                + params.getServiceName() + " so it can call it (RUMI-642): handlers and generated classes in each service, an"
                + " agents/AgentCalls.java for each that is not an agent, config.xml. The new agent was also enabled for"
                + " request-reply with each agent already there, for its peer asks (its own requests/ classes)", skipped);
        }
        else if (AgentCallers.appHasAgent(appRoot, null)) {
            // the shared messages first: an app whose agent predates AgentCallTimeout lacks it, and the generated
            // AgentCalls uses it (review of #52); adding them is a no-op for those already there
            addSharedAgentMessages(appRoot, params.getServiceName());
            // only the new service's own files and its own template in config.xml: nothing of another service changes
            final List<String> skipped = AgentCallers.join(appRoot, params.getServiceName(), false, joins);
            // its own files are part of its creation; what it changed outside its module (the shared config.xml, its buses
            // to every agent) is reported, so the caller learns it can call the agents (RUMI-691: it used to say nothing)
            final Path ownModule = AppIntrospector.resolveServiceModuleDir(appRoot, params.getServiceName()).toAbsolutePath().normalize();
            final ChangeSet all = joins.build();
            final ChangeSet.Builder outside = ChangeSet.builder();
            for (Path f : all.getFilesCreated()) if (!f.toAbsolutePath().normalize().startsWith(ownModule)) outside.addCreated(f);
            for (Path f : all.getFilesModified()) if (!f.toAbsolutePath().normalize().startsWith(ownModule)) outside.addModified(f);
            otherServicesChanged = otherServicesChangedFrom(outside.build(), params.getServiceName() + " was enabled for request-reply"
                + " with every agent in the app, so it can call them (RUMI-642): its buses to them in config.xml, and in its own"
                + " module agents/AgentCalls.java and requests/ classes", skipped);
        }

        // done
        return this;
    }
}

