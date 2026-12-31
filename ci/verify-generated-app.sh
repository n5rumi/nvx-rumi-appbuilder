#!/bin/bash
#
# Copyright 2022 N5 Technologies, Inc
#
# Licensed under the Apache License, Version 2.0.
#
# RUMI-379 — prove the builder produces apps that BUILD AND RUN, before the
# release publishes anything.
#
# Why this is a release gate and not a nice-to-have
# -------------------------------------------------
# `mvn package` on this repo compiles the *scaffolder*, never the *templates*.
# A template that references a missing API, emits malformed XML, or pins the
# wrong dependency sails through the entire test suite and only explodes in
# the user's generated app. The manual /test-the-builder skill earned its keep
# the first time it ran, catching four such bugs — ConfigInjector emitting
# xmlns="" that EmbeddedXVM rejects, Rumi 4.0 needing BOTH javax and jakarta
# JAXB before the engine would start, a `--` inside a POM comment, and port
# 8080 collisions. Every one passed the unit tests and would have shipped.
#
# Those are exactly the failures an agent cannot diagnose: the builder reports
# success, the app does not build, and the agent concludes its own code is
# wrong. So this runs automatically, and a failure blocks the release.
#
# What it does
#   1. builds + installs the SDK
#   2. for EACH scaffold mode (with samples, and sample-free):
#      a. scaffolds a `demo` app with EVERY service type (processor, driver,
#         connector, webservice) plus a custom connector snapped into the
#         processor, and a service client plus REST endpoints on the webservice
#         whose bodies call an API operation of the processor (RUMI-457)
#      b. drops in the in-process JUnit/EmbeddedXVM tests
#      c. builds and RUNS the generated system
#
# Both modes, because both ship (RUMI-382)
# ----------------------------------------
# The sample-free mode is not a lesser variant to be spot-checked — it is what
# every agent driving the Dev MCP gets, so in practice it is the mode most
# generated apps are built from. It also removes code, which is the direction
# that breaks things: an emptied model, a JAX-RS resource down to its last
# endpoint, an import left pointing at a package that no longer has types in
# it. None of that shows up in a compile of the scaffolder. Verifying only the
# sample-rich mode would leave the common path unproven.
#
# Usage:
#   ci/verify-generated-app.sh
#
# Optional env:
#   RUMI_VERSION   — Rumi version for the generated app. Defaults to the
#                    nvx.rumi.version the builder itself targets, which is the
#                    version we actually want proven.
#   WORK_DIR       — scratch dir (default: mktemp -d). Kept on failure so the
#                    broken generated app can be inspected.
#   MVN            — maven binary (default: mvn). Must be >= 3.9.
#   MODES          — space-separated subset of "samples bare" for local
#                    iteration. Not a release skip flag: the release runs both,
#                    and the default here is both.
#
# Exit code is non-zero on the first failure.
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
MVN="${MVN:-mvn}"

info() { echo "==> $*"; }
fail() { echo "!! $*" >&2; exit 1; }

: "${JAVA_HOME:?JAVA_HOME env var is required (Java 17+)}"

# Colour off for EVERY mvn this script starts, children included (the generated
# run-in-process.sh runs its own mvn). Maven colourises when it believes stdout is
# a terminal, which under TeamCity's Docker wrapper it does, and this script greps
# Maven's output in several places. Set once, here, rather than per call: a
# per-call flag is exactly what the RUMI-457 gate forgot after RUMI-384 (RUMI-464).
# MAVEN_ARGS is read by Maven >= 3.9, which this script already requires.
export MAVEN_ARGS="${MAVEN_ARGS:-} -B -Dstyle.color=never"

# The second line of defence: strip any escape sequence that gets through anyway
# (CSI incl. private-mode "ESC[?25l", OSC "ESC]...BEL", and CRs). Every reader of
# Maven output below goes through this one helper, so widening it covers them all.
ESC="$(printf '\033')"
BEL="$(printf '\007')"
strip_ansi() {
    sed -e "s/${ESC}\[[0-9;?]*[a-zA-Z]//g" -e "s/${ESC}\][^${BEL}]*${BEL}//g" "$@" | tr -d '\r'
}

# RUMI-613: when a generated app's test fails, put the evidence in the BUILD LOG. The surefire
# reports (with the full stack traces) and the agents' stderr live in the app's target/ and
# workspace, which go with the build agent's work dir, so diagnosing the 1.0.32 failure took a
# local reproduction in the release container. Prints, to stderr:
#   - every surefire report under the app that records a failure or an error, in full;
#   - the tail of the run's Maven log ($3), through strip_ansi;
#   - the tail of every agent process's stderr log (the connector writes one per agent).
# Never fails itself: it runs on the way out of a failure.
report_test_failure() {
    local app="$1" label="$2" log="${3:-}" xml txt found=false
    echo "!! [${label}] ---- evidence (RUMI-613) ----" >&2
    while IFS= read -r xml; do
        # One grep, not a pipe into grep -q: under pipefail an early exit can fail a match (RUMI-464).
        if grep -qE '<testsuite[^>]* (failures|errors)="[1-9]' "${xml}"; then
            found=true
            txt="$(dirname "${xml}")/$(basename "${xml}" .xml | sed 's/^TEST-//').txt"
            echo "!! [${label}] surefire report ${txt}:" >&2
            if [[ -f "${txt}" ]]; then
                sed 's/^/   | /' "${txt}" >&2
            else
                sed 's/^/   | /' "${xml}" >&2
            fi
        fi
    done < <(find "${app}" -path '*/target/surefire-reports/TEST-*.xml' 2>/dev/null | sort)
    if [[ "${found}" == "false" ]]; then
        echo "!! [${label}] no surefire report records a failure: the build failed before or outside a test" >&2
    fi
    if [[ -n "${log}" && -f "${log}" ]]; then
        echo "!! [${label}] last 100 lines of ${log}:" >&2
        strip_ansi "${log}" | tail -100 | sed 's/^/   | /' >&2
    fi
    while IFS= read -r xml; do
        echo "!! [${label}] last 40 lines of the agent process's stderr, ${xml}:" >&2
        tail -40 "${xml}" | sed 's/^/   | /' >&2
    done < <(find "${app}" -path '*/agent-workspace/*/logs/agent-process.log' 2>/dev/null | sort)
    echo "!! [${label}] ---- end of evidence ----" >&2
    return 0
}

# The generated app must be proven against the Rumi version this builder
# targets. Reading it from the POM rather than hardcoding means a milestone
# bump moves this check with it — the whole point of RUMI-377.
#
# RUMI-384: this capture has to be colour-proof. Maven colourises its output
# when it believes stdout is a terminal, and under TeamCity's Docker wrapper it
# does, so the value came back as "4.0.637<ESC>[0m<ESC>[0m". That string is
# stamped straight into the generated app's <nvx.rumi.version>, and every
# dependency it then resolves 404s at a version containing an escape sequence.
# It never reproduced locally because a piped stdout is not a TTY.
#
# Three independent guards, deliberately. Any one of them fixes the observed
# failure; together they also cover the next variant of it.
if [[ -z "${RUMI_VERSION:-}" ]]; then
    RUMI_VERSION="$("${MVN}" -q -B -Dstyle.color=never -N -DforceStdout \
        help:evaluate -Dexpression=nvx.rumi.version -f "${REPO_DIR}/pom.xml" 2>/dev/null | tail -1)"
fi
# 2. Strip any escape sequence that got through anyway, plus stray whitespace/CR.
RUMI_VERSION="$(printf '%s' "${RUMI_VERSION}" | strip_ansi | tr -d '[:space:]')"
[[ -n "${RUMI_VERSION}" ]] || fail "Could not determine nvx.rumi.version from the parent POM"
# 3. A version that is not a version means we captured decoration rather than
#    data. Say so here, naming the value, instead of letting it surface three
#    minutes later as an unresolvable dependency that reads like a build defect.
[[ "${RUMI_VERSION}" =~ ^[0-9][0-9A-Za-z.+_-]*$ ]] \
    || fail "nvx.rumi.version resolved to '$(printf '%q' "${RUMI_VERSION}")', which is not a version"
info "Verifying generated apps against Rumi ${RUMI_VERSION}"

# RUMI-581: the Jackson every module of a generated app must resolve, read from the
# REST service's pom (TemplatePinSyncTest keeps the app's parent template equal to it).
# Colour-proofed the same way as RUMI_VERSION above.
JACKSON_VERSION="$("${MVN}" -q -B -Dstyle.color=never -N -DforceStdout \
    help:evaluate -Dexpression=jackson.version -f "${REPO_DIR}/nvx-rumi-appbuilder-rest/pom.xml" 2>/dev/null | tail -1)"
JACKSON_VERSION="$(printf '%s' "${JACKSON_VERSION}" | strip_ansi | tr -d '[:space:]')"
[[ "${JACKSON_VERSION}" =~ ^[0-9]+\.[0-9]+\.[0-9]+ ]] \
    || fail "jackson.version resolved to '$(printf '%q' "${JACKSON_VERSION}")', which is not a version"
info "Every module must resolve Jackson ${JACKSON_VERSION}"

WORK_DIR="${WORK_DIR:-$(mktemp -d)}"
mkdir -p "${WORK_DIR}"

# Rumi 4.0's engine needs Java-17 module access at runtime. Without these the
# generated app compiles and then dies on startup, which is precisely the
# class of failure this script exists to catch — so they are set here rather
# than left to the caller's environment.
export MAVEN_OPTS="${MAVEN_OPTS:-} -Xmx2g \
--add-exports=java.base/sun.nio.ch=ALL-UNNAMED \
--add-opens=java.base/java.nio=ALL-UNNAMED \
--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED"

# ---- 1. SDK ---------------------------------------------------------

info "Building the SDK"
"${MVN}" -q -pl nvx-rumi-appbuilder-sdk -am install -DskipTests -f "${REPO_DIR}/pom.xml" \
    || fail "SDK build failed"

"${MVN}" -q -pl nvx-rumi-appbuilder-sdk dependency:build-classpath \
    -Dmdep.outputFile="${WORK_DIR}/sdk-cp.txt" -f "${REPO_DIR}/pom.xml" \
    || fail "Could not resolve the SDK classpath"

CP="${REPO_DIR}/nvx-rumi-appbuilder-sdk/target/classes:$(cat "${WORK_DIR}/sdk-cp.txt")"

# ---- 2. Scaffold every service type ---------------------------------

info "Preparing the scaffolding driver"
cat > "${WORK_DIR}/Build.java" <<'EOF'
import com.neeve.appbuilder.AgentConnectionsEditor;
import com.neeve.appbuilder.AgentEditor;
import com.neeve.appbuilder.ApiOperationEditor;
import com.neeve.appbuilder.AppIntrospector;
import com.neeve.appbuilder.ConnectorEditor;
import com.neeve.appbuilder.CredentialConnectorEditor;
import com.neeve.appbuilder.CredentialUseEditor;
import com.neeve.appbuilder.EngineAccessEditor;
import com.neeve.appbuilder.EntityEditor;
import com.neeve.appbuilder.FieldEditor;
import com.neeve.appbuilder.JavaSourceEditor;
import com.neeve.appbuilder.MessageEditor;
import com.neeve.appbuilder.RequestReplyEditor;
import com.neeve.appbuilder.RestEndpointEditor;
import com.neeve.appbuilder.ServiceBuilder;
import com.neeve.appbuilder.ServiceBuilder.ServiceHAModel;
import com.neeve.appbuilder.ServiceClientEditor;
import com.neeve.appbuilder.ServicePurposeEditor;
import com.neeve.appbuilder.model.FieldDef;
import com.neeve.appbuilder.test.TestAppFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/**
 * Scaffolds the system the release is verified against. Uses only builder
 * operations, so what runs is what a user would get.
 *
 * <p>args: <parentDir> <rumiVersion> <includeSamples> [webservice-only | event-sourcing | request-reply]. The services are added
 * with no per-service sample setting on purpose: the mode is recorded in the
 * app's .rumi and inherited, and that inheritance is itself part of what this
 * gate proves.
 */
public class Build {
    public static void main(String[] args) throws Exception {
        Path parent = Paths.get(args[0]);
        String rumiVersion = args[1];
        boolean includeSamples = Boolean.parseBoolean(args[2]);

        Path app = TestAppFactory.newApp("demo")
            .packageName("com.example.demo")
            .rumiVersion(rumiVersion)
            .rumiBindingsVersion(rumiVersion)
            .includeSamples(includeSamples)
            .scaffoldAt(parent);

        // RUMI-581: an app whose only service is a webservice. RUMI-569's Jackson pin reached the webservice
        // module and not the -system module that depends on it; the full app below hid that, because one of its
        // services declared jackson-databind directly and Maven takes the nearest declaration.
        if (args.length > 3 && args[3].equals("webservice-only")) {
            TestAppFactory.addWebservice(app, "gateway");
            System.out.println(app);
            return;
        }

        // RUMI-597: an event-sourced app. EventSourcingTest runs the ledger as a primary and a backup.
        if (args.length > 3 && args[3].equals("event-sourcing")) {
            buildEventSourced(app, includeSamples);
            System.out.println(app);
            return;
        }

        // RUMI-666: one service sending requests to another without blocking, through enable_request_reply_with.
        if (args.length > 3 && args[3].equals("request-reply")) {
            buildRequestReply(app);
            System.out.println(app);
            return;
        }

        TestAppFactory.addProcessor(app, "order-processor");
        TestAppFactory.addDriver(app, "feeder");
        TestAppFactory.addConnector(app, "sink");
        TestAppFactory.addWebservice(app, "gateway");
        // RUMI-557: two agent services, each a primary and a backup. AgentServiceTest runs them on the stub agent
        // process (no model, no API key) and reads every result from the backups' replicated state.
        TestAppFactory.addAgent(app, "assistant", true);
        TestAppFactory.addAgent(app, "researcher", true);
        // RUMI-561: configured through the editor; AgentServiceTest's whoami turn proves the running agent got it.
        AgentEditor.updateAgentConfig(app, "assistant", "claude-haiku-5-5", 7, List.of("Read", "WebFetch", "Bash(git status:*)"),
            "Answers questions for the demo.", "Gate prompt for the assistant.\n", false);
        // RUMI-671: a different prompt for each agent; both run in AgentServiceTest's one JVM, where a shared resource
        // path gave both the first jar's prompt.
        AgentEditor.updateAgentConfig(app, "researcher", null, null, null, null, "Gate prompt for the researcher.\n", false);
        // A custom connector snapped into an existing service — a different
        // code path from the `connector` service type above.
        ConnectorEditor.addConnector(app, "order-processor", "audit", false);

        // RUMI-457: the gateway's REST endpoints call an API operation of the
        // processor through its generated client, so one request crosses two
        // services over the processor's client bus. RestEndpointTest calls them
        // over HTTP.
        MessageEditor.addMessage(app, "order-processor", FieldEditor.ModelScope.ROE_MESSAGES,
            "LookupOrderRequest", List.of(new FieldDef("orderId", "String", Map.of()),
                                          new FieldDef("verbose", "Boolean", Map.of())), false);
        MessageEditor.addMessage(app, "order-processor", FieldEditor.ModelScope.ROE_MESSAGES,
            "LookupOrderReply", List.of(new FieldDef("orderId", "String", Map.of()),
                                        new FieldDef("status", "String", Map.of())), false);
        ApiOperationEditor.addOperation(app, "order-processor", "lookupOrder",
            "LookupOrderRequest", "LookupOrderReply", false);
        JavaSourceEditor.addHandler(app, "order-processor", "onLookupOrderRequest", "LookupOrderRequest",
            "final com.example.demo.roe.LookupOrderReply reply = com.example.demo.roe.LookupOrderReply.create();\n"
          + "reply.setOrderId(message.getOrderId());\n"
          + "reply.setStatus(message.getVerbose() ? \"FOUND (verbose)\" : \"FOUND\");\n"
          + "_messageSender.sendReply(message, reply);", false);
        // The gateway is prepared for request-reply with the processor, then its
        // endpoints' bodies make the call: the explicit two-step shape a developer
        // or agent uses.
        ServiceClientEditor.addServiceClient(app, "gateway", "order-processor", false);
        String call = "final com.example.demo.roe.LookupOrderRequest request = RestJson.read(uri, %s, "
            + "com.example.demo.roe.LookupOrderRequest.create());\n"
            + "try {\n"
            + "    return RestJson.reply(OrderProcessorClient.get().lookupOrder(request));\n"
            + "} catch (com.neeve.client.EClientException e) {\n"
            + "    return RestJson.clientFailure(e);\n"
            + "}";
        RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/orders/{orderId}",
            String.format(call, "null"), List.of(), false);
        RestEndpointEditor.addEndpoint(app, "gateway", "POST", "/orders/lookup",
            String.format(call, "body"), List.of(), false);

        // RUMI-591: the agents joined every service, so the gateway's REST code can call one through its engine.
        // AgentCallerTest calls this over HTTP: a long answer arrives whole, and a call to no agent times out.
        RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/agent-calls",
            "final AgentCalls calls = AgentCalls.of(_engineProvider.getEngine());\n"
          + "try {\n"
          + "    final AgentCalls.Event big = calls.ask(\"assistant\", java.util.UUID.randomUUID().toString(), \"big: the whole of it\", 30000);\n"
          + "    final AgentCalls.Event none = calls.ask(\"nobody\", java.util.UUID.randomUUID().toString(), \"hello\", 2000);\n"
          + "    return Response.ok(big.getKind() + \" \" + big.getText().length() + \" \" + big.isComplete()\n"
          + "                       + \" | \" + none.getKind()).build();\n"
          + "} catch (InterruptedException interrupted) {\n"
          + "    Thread.currentThread().interrupt();\n"
          + "    return Response.serverError().build();\n"
          + "}",
            List.of("com.example.demo.gateway.agents.AgentCalls"), false);

        // RUMI-642: the assistant may ask the processor's lookupOrder (an engine: a service with no agent in it). Its
        // build copies the processor's purpose and api.xml; a turn's ask_engine sends the request over request-reply,
        // with the turn's user filled in, and the processor's sendReply comes back to the tool call. AgentCallerTest asks
        // it through the gateway, with the stub's "engine:" prompt standing in for the model.
        ServicePurposeEditor.setPurpose(app, "order-processor", "Looks up orders by id.", false);
        EngineAccessEditor.setAllowedEngines(app, "assistant", Map.of("order-processor", List.of("LookupOrderRequest")), false);
        RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/agent-engine",
            "final AgentCalls calls = AgentCalls.of(_engineProvider.getEngine());\n"
          + "try {\n"
          + "    final AgentCalls.Event asked = calls.ask(\"assistant\", java.util.UUID.randomUUID().toString(),\n"
          + "        \"engine:order-processor:LookupOrderRequest:{\\\"orderId\\\":\\\"o7\\\",\\\"verbose\\\":true}\", 42L, 30000);\n"
          + "    return Response.ok(asked.getKind() + \" \" + asked.getText()).build();\n"
          + "} catch (InterruptedException interrupted) {\n"
          + "    Thread.currentThread().interrupt();\n"
          + "    return Response.serverError().build();\n"
          + "}",
            List.of("com.example.demo.gateway.agents.AgentCalls"), false);

        // RUMI-644: a credential service, one connector (a bearer token), and the gateway both calling its API (through a
        // client) and using the connector's credentials. CredentialTest stores user 42's token, sees it reach the
        // gateway's in-memory cache as a header, reads a status that holds no secret, deletes it, and sees it dropped.
        new ServiceBuilder().createService(new ServiceBuilder.ServiceParams(app.toString(), "vault",
            ServiceBuilder.ServiceType.CREDENTIAL, ServiceBuilder.ServiceHAModel.STATE_REPLICATION, false, 1));
        CredentialConnectorEditor.addCredentialConnector(app,
            "{\"id\":\"crm\",\"name\":\"CRM\",\"kind\":\"rest\",\"url\":\"http://localhost:1/crm\",\"auth\":{\"type\":\"bearer\"}}", false);
        ServiceClientEditor.addServiceClient(app, "gateway", "vault", false);
        // and one the credential service gets a token for (client credentials), from a stub CredentialTest runs on loopback
        CredentialConnectorEditor.addCredentialConnector(app,
            "{\"id\":\"ledger-api\",\"kind\":\"rest\",\"url\":\"http://localhost:18099/api\",\"auth\":{\"type\":\"oauth_client_credentials\",\"tokenUrl\":\"http://localhost:18099/token\",\"scopes\":[\"read\"]}}", false);
        CredentialUseEditor.useCredentials(app, "gateway", List.of("crm", "ledger-api"), false);
        // the assistant's turns may GET the CRM: a stub "connections:" turn reports what it was given, by name only
        AgentConnectionsEditor.setAgentConnections(app, "assistant", Map.of("crm", List.of("GET")), false);
        RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/credentials",
            "try {\n"
          + "    final com.example.demo.roe.CredentialSet set = com.example.demo.roe.CredentialSet.create();\n"
          + "    set.setUserId(42L);\n"
          + "    set.setConnector(\"crm\");\n"
          + "    set.setFieldsJson(\"{\\\"token\\\":\\\"t-42\\\"}\");\n"
          + "    final com.example.demo.roe.CredentialStatus stored = VaultClient.get().setCredential(set);\n"
          + "    Credentials.Connection held = null;\n"
          + "    for (int i = 0; i < 100 && held == null; i++) {\n"
          + "        held = Credentials.get(42L, \"crm\");\n"
          + "        if (held == null) Thread.sleep(100);\n"
          + "    }\n"
          + "    final com.example.demo.roe.CredentialStatusRequest ask = com.example.demo.roe.CredentialStatusRequest.create();\n"
          + "    ask.setUserId(42L);\n"
          + "    final String statuses = VaultClient.get().getCredentialStatus(ask).getStatusesJson();\n"
          + "    String agentSaw = \"\";\n"
          + "    for (int i = 0; i < 50 && !agentSaw.contains(\"crm\"); i++) {\n"
          + "        agentSaw = AgentCalls.of(_engineProvider.getEngine()).ask(\"assistant\", java.util.UUID.randomUUID().toString(),\n"
          + "            \"connections:\", 42L, 30000).getText();\n"
          + "        if (!agentSaw.contains(\"crm\")) Thread.sleep(200);\n"
          + "    }\n"
          + "    final com.example.demo.roe.CredentialDelete delete = com.example.demo.roe.CredentialDelete.create();\n"
          + "    delete.setUserId(42L);\n"
          + "    delete.setConnector(\"crm\");\n"
          + "    VaultClient.get().deleteCredential(delete);\n"
          + "    boolean dropped = false;\n"
          + "    for (int i = 0; i < 100 && !dropped; i++) {\n"
          + "        dropped = Credentials.get(42L, \"crm\") == null;\n"
          + "        if (!dropped) Thread.sleep(100);\n"
          + "    }\n"
          + "    return Response.ok(stored.getStatus()\n"
          + "        + \" header=\" + (held != null && \"Bearer t-42\".equals(held.headers.get(\"Authorization\")))\n"
          + "        + \" statusHasNoSecret=\" + (statuses.contains(\"\\\"connected\\\"\") && !statuses.contains(\"t-42\"))\n"
          + "        + \" agent=\" + (agentSaw.contains(\"\\\"id\\\": \\\"crm\\\"\") && agentSaw.contains(\"Authorization\") && !agentSaw.contains(\"t-42\"))\n"
          + "        + \" dropped=\" + dropped).build();\n"
          + "} catch (Exception e) {\n"
          + "    return Response.serverError().entity(e.toString()).build();\n"
          + "}",
            List.of("com.example.demo.gateway.rest.VaultClient", "com.example.demo.gateway.credentials.Credentials",
                    "com.example.demo.gateway.agents.AgentCalls"), false);

        RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/credentials-oauth",
            "try {\n"
          + "    final com.example.demo.roe.CredentialSet set = com.example.demo.roe.CredentialSet.create();\n"
          + "    set.setUserId(42L);\n"
          + "    set.setConnector(\"ledger-api\");\n"
          + "    set.setFieldsJson(\"{\\\"client_id\\\":\\\"app\\\",\\\"client_secret\\\":\\\"s3cret\\\"}\");\n"
          + "    final String first = VaultClient.get().setCredential(set).getStatus();\n"
          + "    Credentials.Connection held = null;\n"
          + "    for (int i = 0; i < 100 && held == null; i++) {\n"
          + "        held = Credentials.get(42L, \"ledger-api\");\n"
          + "        if (held == null) Thread.sleep(100);\n"
          + "    }\n"
          + "    final com.example.demo.roe.CredentialSet wrong = com.example.demo.roe.CredentialSet.create();\n"
          + "    wrong.setUserId(42L);\n"
          + "    wrong.setConnector(\"ledger-api\");\n"
          + "    wrong.setFieldsJson(\"{\\\"client_id\\\":\\\"app\\\",\\\"client_secret\\\":\\\"wrong\\\"}\");\n"
          + "    final com.example.demo.roe.CredentialStatus refused = VaultClient.get().setCredential(wrong);\n"
          + "    Thread.sleep(500);\n"
          + "    final Credentials.Connection after = Credentials.get(42L, \"ledger-api\");\n"
          + "    return Response.ok(first + \" token=\" + (held != null && \"Bearer cc-1\".equals(held.headers.get(\"Authorization\")))\n"
          + "        + \" wrongSecret=\" + refused.getStatus() + \" kept=\" + (after != null && \"Bearer cc-1\".equals(after.headers.get(\"Authorization\")))).build();\n"
          + "} catch (Exception e) {\n"
          + "    return Response.serverError().entity(e.toString()).build();\n"
          + "}",
            List.of("com.example.demo.gateway.rest.VaultClient", "com.example.demo.gateway.credentials.Credentials"), false);

        // RUMI-459: with samples, the two request-reply kinds the README shows,
        // added exactly as it says: the gateway's own echo by injection, and the
        // processor's echo operation through its client.
        if (includeSamples) {
            RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/gateway/echo",
                "final com.example.demo.gateway.messages.EchoRequest request =\n"
              + "    RestJson.read(uri, null, com.example.demo.gateway.messages.EchoRequest.create());\n"
              + "final com.example.demo.gateway.messages.EchoResponse response =\n"
              + "    _engineProvider.getEngine().injectRequestAndWaitForReply(request, 30000);\n"
              + "return response != null ? RestJson.reply(response)\n"
              + "                        : RestJson.error(Response.Status.GATEWAY_TIMEOUT, \"no reply in time\");",
                List.of(), false);
            RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/order-processor/echo",
                "final com.example.demo.roe.OrderProcessorEchoRequest request =\n"
              + "    RestJson.read(uri, null, com.example.demo.roe.OrderProcessorEchoRequest.create());\n"
              + "try {\n"
              + "    return RestJson.reply(OrderProcessorClient.get().echo(request));\n"
              + "} catch (com.neeve.client.EClientException e) {\n"
              + "    return RestJson.clientFailure(e);\n"
              + "}", List.of(), false);
        }

        addJsonProbe(app);

        System.out.println(app);
    }

    /**
     * RUMI-597: a clustered event-sourced processor and an event-sourced webservice. In both modes the processor gets
     * a request-reply operation and a handler added by the builder (which must take the message only), and the
     * webservice calls it through its client. With samples, the webservice also exposes both sample echoes: its own,
     * by injection, and the processor's, through the client; each counts in plain Java state.
     */
    /**
     * RUMI-666: the caller sends lookupOrder requests to the processor from a handler, through the class
     * enable_request_reply_with generated; the processor answers with sendReply, except for "silent", which it never
     * answers so that the request times out. The generated reply and timeout handlers are filled in with
     * update_handler, as a developer would, and record what they see in a class of the app's own that
     * RequestReplyTest reads.
     */
    static void buildRequestReply(Path app) throws Exception {
        TestAppFactory.addProcessor(app, "order-processor");
        TestAppFactory.addProcessor(app, "caller");
        MessageEditor.addMessage(app, "order-processor", FieldEditor.ModelScope.ROE_MESSAGES,
            "LookupOrderRequest", List.of(new FieldDef("orderId", "String", Map.of())), false);
        MessageEditor.addMessage(app, "order-processor", FieldEditor.ModelScope.ROE_MESSAGES,
            "LookupOrderReply", List.of(new FieldDef("orderId", "String", Map.of()),
                                        new FieldDef("status", "String", Map.of())), false);
        ApiOperationEditor.addOperation(app, "order-processor", "lookupOrder",
            "LookupOrderRequest", "LookupOrderReply", false);
        JavaSourceEditor.addHandler(app, "order-processor", "onLookupOrderRequest", "LookupOrderRequest",
            "if (!\"silent\".equals(message.getOrderId())) {\n"
          + "    final com.example.demo.roe.LookupOrderReply reply = com.example.demo.roe.LookupOrderReply.create();\n"
          + "    reply.setOrderId(message.getOrderId());\n"
          + "    reply.setStatus(\"FOUND\");\n"
          + "    _messageSender.sendReply(message, reply);\n"
          + "}", false);
        MessageEditor.addMessage(app, "caller", FieldEditor.ModelScope.ROE_MESSAGES,
            "StartLookups", List.of(new FieldDef("orderIds", "String", Map.of())), false);

        // RUMI-666 review: TWO targets, and the caller is also a TARGET (billing may call it), so the caller's engine
        // holds its own client bus, a bus to each target and its replies bus, all on one loopback namespace. Without
        // a user name per bus the engine stops at startup ("an engine can bind a loopback bus once").
        TestAppFactory.addProcessor(app, "billing");
        MessageEditor.addMessage(app, "billing", FieldEditor.ModelScope.ROE_MESSAGES,
            "ChargeRequest", List.of(new FieldDef("orderId", "String", Map.of())), false);
        MessageEditor.addMessage(app, "billing", FieldEditor.ModelScope.ROE_MESSAGES,
            "ChargeReply", List.of(new FieldDef("orderId", "String", Map.of())), false);
        ApiOperationEditor.addOperation(app, "billing", "charge", "ChargeRequest", "ChargeReply", false);
        JavaSourceEditor.addHandler(app, "billing", "onChargeRequest", "ChargeRequest",
            "final com.example.demo.roe.ChargeReply reply = com.example.demo.roe.ChargeReply.create();\n"
          + "reply.setOrderId(message.getOrderId());\n"
          + "_messageSender.sendReply(message, reply);", false);
        MessageEditor.addMessage(app, "caller", FieldEditor.ModelScope.ROE_MESSAGES,
            "CallerPing", List.of(new FieldDef("text", "String", Map.of())), false);
        MessageEditor.addMessage(app, "caller", FieldEditor.ModelScope.ROE_MESSAGES,
            "CallerPong", List.of(new FieldDef("text", "String", Map.of())), false);
        ApiOperationEditor.addOperation(app, "caller", "ping", "CallerPing", "CallerPong", false);

        RequestReplyEditor.enableRequestReplyWith(app, "caller", "order-processor", false);
        RequestReplyEditor.enableRequestReplyWith(app, "caller", "billing", false);
        RequestReplyEditor.enableRequestReplyWith(app, "billing", "caller", false);

        JavaSourceEditor.addHandler(app, "caller", "onStartLookups", "StartLookups",
            "for (final String orderId : message.getOrderIds().split(\",\")) {\n"
          + "    final com.example.demo.roe.LookupOrderRequest request = com.example.demo.roe.LookupOrderRequest.create();\n"
          + "    request.setOrderId(orderId);\n"
          + "    final long requestId = OrderProcessorRequests.of(_engine, _messageSender).lookupOrder(request, 3000);\n"
          + "    RequestLog.record(\"sent \" + orderId + \" \" + requestId);\n"
          + "}\n"
          + "final com.example.demo.roe.ChargeRequest charge = com.example.demo.roe.ChargeRequest.create();\n"
          + "charge.setOrderId(\"c1\");\n"
          + "RequestLog.record(\"charging c1 \" + BillingRequests.of(_engine, _messageSender).charge(charge, 3000));",
            List.of("com.example.demo.caller.requests.OrderProcessorRequests",
                    "com.example.demo.caller.requests.BillingRequests"), false);
        JavaSourceEditor.updateHandler(app, "caller", "onChargeReply",
            "if (RequestReply.of(_engine, _messageSender).onReply(message.getRequestId())) {\n"
          + "    RequestLog.record(\"charged \" + message.getOrderId() + \" \" + message.getRequestId());\n"
          + "}", false);
        JavaSourceEditor.updateHandler(app, "caller", "onLookupOrderReply",
            "if (RequestReply.of(_engine, _messageSender).onReply(message.getRequestId())) {\n"
          + "    RequestLog.record(\"reply \" + message.getOrderId() + \" \" + message.getRequestId() + \" \" + message.getStatus());\n"
          + "}", false);
        JavaSourceEditor.updateHandler(app, "caller", "onRequestReplyTimeout",
            "if (RequestReply.of(_engine, _messageSender).onTimeout(message)) {\n"
          + "    RequestLog.record(\"timeout \" + message.getForRequest() + \" \" + message.getOperation());\n"
          + "}", false);
        Files.writeString(AppIntrospector.resolveMainJavaFile(app, "caller").getParent().resolve("RequestLog.java"),
            "package com.example.demo.caller;\n\n"
          + "/** What the caller's handlers saw, for RequestReplyTest. */\n"
          + "public final class RequestLog {\n"
          + "    public static final java.util.List<String> EVENTS = new java.util.concurrent.CopyOnWriteArrayList<String>();\n\n"
          + "    public static void record(final String event) {\n"
          + "        EVENTS.add(event);\n"
          + "    }\n"
          + "}\n");
    }

    static void buildEventSourced(Path app, boolean includeSamples) throws Exception {
        TestAppFactory.addProcessor(app, "ledger", ServiceHAModel.EVENT_SOURCING, true, 1);
        TestAppFactory.addWebservice(app, "gateway", ServiceHAModel.EVENT_SOURCING, false);
        MessageEditor.addMessage(app, "ledger", FieldEditor.ModelScope.ROE_MESSAGES,
            "LookupAccountRequest", List.of(new FieldDef("accountId", "String", Map.of())), false);
        MessageEditor.addMessage(app, "ledger", FieldEditor.ModelScope.ROE_MESSAGES,
            "LookupAccountReply", List.of(new FieldDef("accountId", "String", Map.of()),
                                          new FieldDef("status", "String", Map.of())), false);
        ApiOperationEditor.addOperation(app, "ledger", "lookupAccount", "LookupAccountRequest", "LookupAccountReply", false);
        JavaSourceEditor.addHandler(app, "ledger", "onLookupAccountRequest", "LookupAccountRequest",
            "final LookupAccountReply reply = LookupAccountReply.create();\n"
          + "reply.setAccountId(message.getAccountId());\n"
          + "reply.setStatus(\"OPEN\");\n"
          + "_messageSender.sendReply(message, reply);", false);
        ServiceClientEditor.addServiceClient(app, "gateway", "ledger", false);
        RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/accounts/{accountId}",
            "final com.example.demo.roe.LookupAccountRequest request = RestJson.read(uri, null, "
          + "com.example.demo.roe.LookupAccountRequest.create());\n"
          + "try {\n"
          + "    return RestJson.reply(LedgerClient.get().lookupAccount(request));\n"
          + "} catch (com.neeve.client.EClientException e) {\n"
          + "    return RestJson.clientFailure(e);\n"
          + "}", List.of(), false);
        if (includeSamples) {
            RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/gateway/echo",
                "final com.example.demo.gateway.messages.EchoRequest request =\n"
              + "    RestJson.read(uri, null, com.example.demo.gateway.messages.EchoRequest.create());\n"
              + "final com.example.demo.gateway.messages.EchoResponse response =\n"
              + "    _engineProvider.getEngine().injectRequestAndWaitForReply(request, 30000);\n"
              + "return response != null ? RestJson.reply(response)\n"
              + "                        : RestJson.error(Response.Status.GATEWAY_TIMEOUT, \"no reply in time\");",
                List.of(), false);
            RestEndpointEditor.addEndpoint(app, "gateway", "GET", "/ledger/echo",
                "final com.example.demo.roe.LedgerEchoRequest request =\n"
              + "    RestJson.read(uri, null, com.example.demo.roe.LedgerEchoRequest.create());\n"
              + "try {\n"
              + "    return RestJson.reply(LedgerClient.get().echo(request));\n"
              + "} catch (com.neeve.client.EClientException e) {\n"
              + "    return RestJson.clientFailure(e);\n"
              + "}", List.of(), false);
        }
    }

    /**
     * RUMI-581: a shared message JacksonJsonTest serialises, with an enum, an embedded entity, arrays and binary
     * data. The enum is written by hand, since no editor adds one. The field typed with it goes through
     * add_message like any other, which proves the validator accepts it (RUMI-582). It stays the last field, so
     * its id and the golden JSON are unchanged.
     */
    static void addJsonProbe(Path app) throws Exception {
        Path roe = app.resolve(app.getFileName() + "-roe/src/main/models/com/example/demo/roe/messages.xml");
        String xml = new String(Files.readAllBytes(roe), StandardCharsets.UTF_8);
        if (!xml.contains("    </factories>\n")) throw new IllegalStateException("no </factories> in " + roe);
        xml = xml.replace("    </factories>\n", "    </factories>\n\n    <enumerations>\n        <enum name=\"ProbeSide\">\n"
            + "            <const name=\"Buy\" value=\"0\"/>\n            <const name=\"Sell\" value=\"1\"/>\n"
            + "        </enum>\n    </enumerations>\n");
        Files.write(roe, xml.getBytes(StandardCharsets.UTF_8));
        EntityEditor.addEntity(app, "order-processor", FieldEditor.ModelScope.ROE_MESSAGES, "ProbeLeg",
            Map.of("asEmbedded", "true"), List.of(new FieldDef("venue", "String", Map.of()),
                new FieldDef("px", "Double", Map.of()), new FieldDef("qty", "Long", Map.of())), false);
        MessageEditor.addMessage(app, "order-processor", FieldEditor.ModelScope.ROE_MESSAGES, "JsonProbe", List.of(
            new FieldDef("probeId", "String", Map.of()), new FieldDef("count", "Long", Map.of()),
            new FieldDef("live", "Boolean", Map.of()), new FieldDef("leg", "ProbeLeg", Map.of()),
            new FieldDef("legs", "ProbeLeg[]", Map.of()), new FieldDef("tags", "String[]", Map.of()),
            new FieldDef("blob", "Byte[]", Map.of()), new FieldDef("side", "ProbeSide", Map.of())), false);
        if (!new String(Files.readAllBytes(roe), StandardCharsets.UTF_8).contains("type=\"ProbeSide\"")) {
            throw new IllegalStateException("JsonProbe's enum field was not written to " + roe);
        }
    }
}
EOF

# Explicitly JAVA_HOME's javac/java: a `javac` on PATH may well be an older
# JDK (Java 8 is a common default), which cannot read the SDK's Java 11
# class files and fails with a bare "wrong version" error.
"${JAVA_HOME}/bin/javac" -cp "${CP}" -d "${WORK_DIR}" "${WORK_DIR}/Build.java" \
    || fail "Could not compile the scaffolding driver"

# These live beside the /test-the-builder skill, so the manual and automated
# paths exercise the same tests rather than drifting into two versions.
EXAMPLES="${REPO_DIR}/.claude/skills/test-the-builder/examples"
[[ -d "${EXAMPLES}" ]] || fail "Missing test sources at ${EXAMPLES}"

# ---- 3 & 4. Per mode: scaffold, stage tests, build AND run ----------

# verify_mode <label> <includeSamples> <test...>
#
# SystemBootTest boots all four service types plus the snapped connector and is
# mode-agnostic, so both modes run it. The webservice HTTP round trip is not:
# with samples it is the /echo -> engine -> state -> reply path, and sample-free
# it is the /health probe, which is all a bare resource still exposes.
# RestEndpointTest is mode-agnostic too: the endpoints and the processor's
# handler are added by builder operations, not by the templates' sample code.
# It runs in a JVM of its own, after the others (see below).
# FlowTest is deliberately excluded from both: it needs hand edits the builder
# still has no operation for, so it cannot run unattended.
# check_jackson <label> <app> [xar]
#
# RUMI-581: every module of the app resolves jackson-core, -annotations and
# -databind at JACKSON_VERSION, and so does the XAR, which is what a deployment
# actually runs. RUMI-569 pinned Jackson in the webservice's pom, which managed
# that module only: the -system module, which the XAR and run-in-process.sh are
# built from, kept Jersey's 2.15.3, and this gate (which then checked nothing
# about Jackson) passed. Reads Maven's dependency tree for every module, then the
# jars inside the XAR.
check_jackson() {
    local label="$1" app="$2" xar="${3:-}"
    local tree="${WORK_DIR}/${label}-jackson-tree.txt"
    # One file PER MODULE (a relative outputFile lands in each module's own
    # directory), then concatenated. A single shared outputFile is rewritten by
    # each module in turn, so it ends up holding the last module only (the
    # -system one) while this check claims to read them all.
    find "${app}" -name jackson-tree.txt -path '*/target/*' -delete
    # In the SAME session as `package` (RUMI-595): dependency:tree on its own asks Maven to resolve the app's sibling
    # modules, built but never installed. Maven 3.9 finds them in their target/; Maven 3.8, which the release
    # container runs (ci/Dockerfile), looks only in the local repository and fails ("Could not find artifact
    # com.example:test-demo-roe"). It passed on a developer's machine and failed the 1.0.32 cut.
    (cd "${app}" && "${MVN}" -q -DskipTests package dependency:tree -Dincludes=com.fasterxml.jackson.core \
        -DoutputFile=target/jackson-tree.txt > "${WORK_DIR}/${label}-jackson-tree.log" 2>&1) \
        || fail "[${label}] Could not read the generated app's dependency tree; see ${WORK_DIR}/${label}-jackson-tree.log"
    find "${app}" -name jackson-tree.txt -path '*/target/*' -exec cat {} + > "${tree}"
    local modules trees
    # the parent pom reports too: it declares the Rumi kernel for every module
    modules="$(( $(grep -c '<module>' "${app}/pom.xml") + 1 ))"
    trees="$(grep -cE '^[^ |\\+]' "${tree}" || true)"
    # A module with no Jackson at all would write an empty tree; every generated
    # module depends on the Rumi kernel, which brings Jackson, so all must report.
    [[ "${trees}" == "${modules}" ]] \
        || fail "[${label}] Read the Jackson tree of ${trees} modules, but the app has ${modules} (its modules and the parent): the check would skip some; see ${tree}"
    local wrong
    wrong="$(grep -oE 'com\.fasterxml\.jackson\.core:jackson-[a-z]+:jar:[^:]+' "${tree}" \
        | grep -vE ":jar:${JACKSON_VERSION//./\\.}\$" | sort -u || true)"
    if [[ -n "${wrong}" ]]; then
        echo >&2; echo "!! [${label}] A module of the generated app resolves another Jackson than ${JACKSON_VERSION}:" >&2
        echo "${wrong}" >&2
        echo "!! The app's parent pom must import jackson-bom first in its dependencyManagement (RUMI-581)." >&2
        echo "!! Trees: ${tree}" >&2
        exit 1
    fi
    local system_tree
    system_tree="$(awk '/^[^ |\\+]/{m=$0} m ~ /-system:jar:/' "${tree}")"
    local a
    for a in core annotations databind; do
        grep -qE "jackson-${a}:jar:${JACKSON_VERSION//./\\.}" <<<"${system_tree}" \
            || fail "[${label}] The -system module does not resolve jackson-${a} ${JACKSON_VERSION}; see ${tree}"
    done
    if [[ -n "${xar}" ]]; then
        [[ -f "${xar}" ]] || fail "[${label}] No XAR at ${xar}"
        # The XAR is a gzipped tar (checked 2026-12-17: `file` says gzip, jars under
        # jars/). List it on its own line, so a listing that FAILS stops the gate
        # with tar's message instead of reading as "no Jackson jars" through the
        # `|| true` below (review of #44).
        local listing jars
        listing="$(tar -tzf "${xar}")" \
            || fail "[${label}] Could not list ${xar} as a gzipped tar; the XAR format may have changed"
        [[ -n "${listing}" ]] || fail "[${label}] ${xar} lists no entries"
        jars="$(grep -E '(^|/)jackson-[a-z-]+-[0-9][^/]*\.jar$' <<<"${listing}" || true)"
        for a in core annotations databind; do
            [[ "$(grep -cE "(^|/)jackson-${a}-[0-9][^/]*\.jar\$" <<<"${jars}")" == 1 ]] \
                || fail "[${label}] The XAR does not carry exactly one jackson-${a} jar: ${jars}"
        done
        wrong="$(grep -vE -- "-${JACKSON_VERSION//./\\.}\.jar\$" <<<"${jars}" || true)"
        [[ -z "${wrong}" ]] || fail "[${label}] The XAR ships Jackson jars of another version than ${JACKSON_VERSION}: ${wrong}"
    fi
    info "[${label}] Every module${xar:+ and the XAR} resolve Jackson ${JACKSON_VERSION}"
}

verify_mode() {
    local label="$1"; shift
    local include_samples="$1"; shift
    local out_dir="${WORK_DIR}/out-${label}"

    info "[${label}] Scaffolding a demo app with every service type"
    mkdir -p "${out_dir}"
    local app
    app="$("${JAVA_HOME}/bin/java" -cp "${CP}:${WORK_DIR}" Build \
        "${out_dir}" "${RUMI_VERSION}" "${include_samples}" | tail -1)"
    [[ -d "${app}" ]] || fail "[${label}] Scaffolding did not produce an app at '${app}'"
    # ---- RUMI-431 / I-01 ----------------------------------------------------
    # A scaffolder about to create dozens of directories must create the first
    # one. It used to return 400, costing a `mkdir -p` and a second call on every
    # single app. Proven by scaffolding into a path that does not exist yet.
    local fresh="${out_dir}/made-by-create-app/nested"
    "${JAVA_HOME}/bin/java" -cp "${CP}:${WORK_DIR}" Build "${fresh}" \
        "${RUMI_VERSION}" "${include_samples}" >/dev/null 2>&1 \
        || fail "[${label}] create_app could not scaffold into a directory that did not exist (I-01)"
    [[ -d "${fresh}" ]] || fail "[${label}] create_app did not create its target directory (I-01)"
    info "[${label}] Scaffolded ${app}"

    local test_dir="${app}/test-demo-system/src/test/java/com/example/demo"
    mkdir -p "${test_dir}"
    local t
    for t in "$@"; do
        cp "${EXAMPLES}/${t}.java" "${test_dir}/" || fail "[${label}] Could not stage ${t}"
    done

    info "[${label}] Building and running the generated system"
    # Tee'd rather than left on the terminal: the Jersey check below has to read
    # this phase's output, and the warning it looks for is emitted HERE and not
    # by the runner. `set -o pipefail` is on, so `if !` still tests mvn's status.
    local build_log="${out_dir}/build.log"
    if ! (cd "${app}" && "${MVN}" test -DfailIfNoTests=false -Dexpected.jackson.version="${JACKSON_VERSION}" \
            2>&1 | tee "${build_log}"); then
        report_test_failure "${app}" "${label}" "${build_log}"
        echo >&2
        echo "!! [${label}] The generated app failed to build or run." >&2
        echo "!! This is a builder defect, not a test defect — the generated app is" >&2
        echo "!! the product. Inspect it at: ${app}" >&2
        exit 1
    fi
    info "[${label}] Generated app built and ran cleanly against Rumi ${RUMI_VERSION}"

    # ---- RUMI-443 -----------------------------------------------------------
    # PACKAGE it, not just test it. The xar-maven-plugin is bound to the
    # `package` phase, so `mvn test` above stops one phase short of ever
    # resolving it -- which is exactly why a default management version that was
    # never published survived this gate in TWO places (the REST layer and the
    # test fixture) and surfaced on a user's first build instead.
    #
    # The version under test is the DEFAULT: nothing here passes
    # rumiMgmtVersion, so the app carries whatever BuildVersions pins. A
    # version that does not resolve fails here now.
    info "[${label}] Packaging the generated app (resolves the xar plugin)"
    local pkg_log="${out_dir}/package.log"
    if ! (cd "${app}" && "${MVN}" package -DskipTests 2>&1 | tee "${pkg_log}"); then
        echo >&2
        echo "!! [${label}] The generated app failed to PACKAGE." >&2
        if grep -qE 'xar-maven-plugin:[0-9.]+ .*could not be resolved|Plugin com\.neeve:nvx-rumi-xar-maven-plugin' "${pkg_log}"; then
            echo "!! The xar plugin version could not be resolved. That is the" >&2
            echo "!! default management version (RUMI-443): check" >&2
            echo "!! nvx.rumi.management.version in the root POM against Nexus." >&2
        fi
        echo "!! Inspect it at: ${app}" >&2
        exit 1
    fi
    # And prove the pinned version is the build-time default rather than a
    # literal that happens to work -- the defect was a LITERAL, so a passing
    # package alone would not say the mechanism is in place.
    local pinned
    pinned="$(grep -oE '<nvx\.rumi\.management\.version>[^<]+' "${app}/pom.xml" | head -1 | sed 's/.*>//')"
    [[ -n "${pinned}" ]] \
        || fail "[${label}] The generated POM pins no management version at all"
    [[ "${pinned}" != "2.0.0" ]] \
        || fail "[${label}] The generated POM pins 2.0.0, which was never published (RUMI-443)"
    info "[${label}] Packaged; management version ${pinned} resolved"

    # RUMI-581: one Jackson in every module, and in the XAR a deployment runs.
    check_jackson "${label}" "${app}" "${app}/test-demo-system/target/test-demo-system-1.0.0-SNAPSHOT.xar"

    # ---- RUMI-457: a request that crosses two services ----------------------
    # The gateway's generated REST endpoints call the processor through its
    # generated client over the processor's client bus. This runs in a JVM of its
    # own: on the loopback bus, a processor that was already started and stopped
    # earlier in the same JVM (SystemBootTest does) never receives client
    # requests when started again, and the call times out (RUMI-460). That is a
    # test-harness shape, since a deployed engine restarts in a new process, but
    # sharing the JVM would make this check depend on test order.
    info "[${label}] Calling the generated REST endpoints across two services"
    # With samples, SampleEchoTest also calls the processor's sample echo
    # through its client (RUMI-459); it needs a JVM of its own for the same reason.
    # AgentServiceTest (RUMI-557) too: it runs two clustered agents and sets system properties.
    local own_jvm=(RestEndpointTest AgentServiceTest AgentCallerTest CredentialTest)
    [[ "${include_samples}" == "true" ]] && own_jvm+=(SampleEchoTest)
    local t2
    for t2 in "${own_jvm[@]}"; do
        cp "${EXAMPLES}/${t2}.java" "${test_dir}/" || fail "[${label}] Could not stage ${t2}"
        # AGENT_FAILOVER_TEST=true adds AgentServiceTest's forced failover, off until it is stress-tested on the Rumi
        # release that fixes RUMI-584 (a new primary can stop itself, and the old one's restart in-JVM can hang).
        if ! (cd "${app}" && "${MVN}" test -Dtest="${t2}" -Dsurefire.failIfNoSpecifiedTests=false \
                -Dagent.failoverTest="${AGENT_FAILOVER_TEST:-false}" \
                2>&1 | tee "${out_dir}/${t2}.log"); then
            report_test_failure "${app}" "${label}" "${out_dir}/${t2}.log"
            echo >&2
            echo "!! [${label}] ${t2} failed: see ${out_dir}/${t2}.log" >&2
            echo "!! Inspect the app at: ${app}" >&2
            exit 1
        fi
        # -Dsurefire.failIfNoSpecifiedTests=false keeps the other modules quiet, so it
        # would also let this gate pass with the test never run: require its result.
        # RUMI-464: read it through strip_ansi. A colourised log splits the line as
        # "Tests run: <ESC>[0;1;32m1<ESC>[m, ..." and wraps the class name, so a
        # PASSING test failed this check and blocked the 1.0.26 release.
        # Any non-zero count, so adding a @Test does not block a release on a pass;
        # the class name is anchored, so RestEndpointTestFoo does not satisfy it.
        # Process substitution, not `strip_ansi | grep -q`: under pipefail, grep -q
        # exiting on its first match can SIGPIPE the producer and fail on a PASS.
        grep -qE "Tests run: [1-9][0-9]*, Failures: 0, Errors: 0, Skipped: 0, .* in com\.example\.demo\.${t2}[[:space:]]*\$" \
                <(strip_ansi "${out_dir}/${t2}.log") \
            || { report_test_failure "${app}" "${label}" "${out_dir}/${t2}.log"
                 fail "[${label}] ${t2} did not run and pass; see ${out_dir}/${t2}.log"; }
        # RUMI-620: the crash-loop step's backup may take over before a poll reads the give-up on it, so the test
        # accepts that; what it cannot accept is a binding failed before the service had handled the give-up. The
        # connector logs the service's answer when it arrives, and fails the binding only after it.
        if [[ "${t2}" == "AgentServiceTest" ]]; then
            grep -q "the service has handled the agent process's failure" <(strip_ansi "${out_dir}/${t2}.log") \
                || { report_test_failure "${app}" "${label}" "${out_dir}/${t2}.log"
                     fail "[${label}] the agent connector gave up without the service's answer (RUMI-620); see ${out_dir}/${t2}.log"; }
        fi
    done
    info "[${label}] Generated REST endpoints reached the processor through its client"

    # ---- the in-process runner (RUMI-426) ----------------------------------
    # Asserted here rather than in a unit test because none of it exists until an
    # app is scaffolded: the runner is a TEMPLATE, and a template that references
    # a missing API or ships at mode 644 passes every test in this repo.
    local runner="${app}/test-demo-system/src/main/java/com/example/demo/InProcessRun.java"
    [[ -f "${runner}" ]] || fail "[${label}] No in-process runner was scaffolded"
    [[ -x "${app}/run-in-process.sh" ]] \
        || fail "[${label}] run-in-process.sh is not executable -- ./run-in-process.sh will fail with permission denied"
    # The name is load-bearing: "local" already means the Docker deployment that
    # proves the cloud profile, and an agent asked to run an app reached for that
    # word unprompted in three separate builds.
    ! grep -qiE 'LocalRun|run-local' "${runner}" "${app}/run-in-process.sh" \
        || fail "[${label}] The runner calls itself 'local', which already means the Docker deployment"
    grep -q 'in-process' "${app}/README.md" \
        || fail "[${label}] The generated README does not explain the in-process runner"

    # ---- RUMI-431 / I-06 ----------------------------------------------------
    # Rumi's package names do not name its artifacts, so `cannot find symbol`
    # costs a scan of every jar on the machine. find-class.sh answers it from the
    # local repo. Asserted by RUNNING it on the ticket's own example -- that it
    # exists and is executable says nothing about whether it works, and this is a
    # template, so no unit test in this repo ever executes it.
    local finder="${app}/find-class.sh"
    [[ -x "${finder}" ]] \
        || fail "[${label}] find-class.sh is missing or not executable (I-06)"
    local found
    found="$("${finder}" RogXStringMap 2>/dev/null | head -1 || true)"
    [[ "${found}" == "nvx-rumi-ods" ]] \
        || fail "[${label}] find-class.sh RogXStringMap said '${found}', expected nvx-rumi-ods (I-06)"
    # And it must FAIL on a name that is not there, rather than exit 0 with
    # nothing -- a finder that is silently empty reads as "no such class" when it
    # is really "the search is broken".
    if "${finder}" NoSuchRumiClassXyzzy >/dev/null 2>&1; then
        fail "[${label}] find-class.sh exited 0 for a class that does not exist (I-06)"
    fi
    grep -q 'find-class.sh' "${app}/README.md" \
        || fail "[${label}] The generated README does not mention find-class.sh (I-06)"

    # ---- RUMI-417 -----------------------------------------------------------
    # The REST endpoint surface covers request-reply and not much else, and the
    # parts it does NOT cover are what an agent hand-wrote 48 KB of rather than
    # ask. Asserted in BOTH scaffold modes: the limits apply whatever mode the
    # app was generated in, so the section sits outside the sample markers and a
    # marker slipping around it would silently drop it from one mode.
    grep -q 'does and does not cover' "${app}/README.md" \
        || fail "[${label}] The generated README does not say what the REST endpoint surface does NOT cover (RUMI-417)"
    local uncovered
    for uncovered in 'static assets' 'Streaming responses' 'authorization filters'; do
        grep -qi "${uncovered}" "${app}/README.md" \
            || fail "[${label}] The README's uncovered-surface list omits '${uncovered}' (RUMI-417)"
    done
    grep -q 'do not replace them' "${app}/README.md" \
        || fail "[${label}] The README does not say to EXTEND Main.java and HttpServer.java rather than replace them -- overwriting them is what cost 30 KB of rework (RUMI-417)"
    info "[${label}] README states the REST surface's limits and the extend-not-replace rule"
    info "[${label}] find-class.sh resolves a Rumi class to its artifact"
    # The compile target must match the JDK the app RUNS on (RUMI-429). It was 8
    # while the runtime was 17, so everything the JDK gained after 8 compiled
    # nowhere while being present at runtime, and the error named your file
    # rather than the mismatch.
    #
    # This is now the invariant rather than a blacklist of post-8 APIs. The
    # blacklist had to be relaxed the moment the release moved, and it fired on
    # the javadoc that NAMED the APIs it was hunting -- a check that cries wolf
    # on its own documentation gets deleted.
    local release
    release="$(python3 - "${app}/pom.xml" <<'PYEOF'
import re, sys
m = re.search(r"<maven\.compiler\.release>(\d+)</maven\.compiler\.release>",
              open(sys.argv[1]).read())
print(m.group(1) if m else "")
PYEOF
)"
    [[ -n "${release}" ]] \
        || fail "[${label}] The scaffold sets no maven.compiler.release; the compile target is implicit"
    (( release >= 9 )) \
        || fail "[${label}] release=${release}: InProcessRun uses ProcessHandle, which is Java 9+"
    # Derived from the value just extracted, NOT a hardcoded "JDK 17". Grepping
    # for a literal that also lives in the template this gate reads is a check
    # that matches its own documentation: it passed with the pom at release 11
    # and the README still saying 17, while printing "matching the runtime".
    grep -q "JDK ${release}" "${app}/README.md" \
        || fail "[${label}] The pom compiles at release ${release} but the README does not say 'JDK ${release}' -- they disagree about what this app targets"
    info "[${label}] Compile target is release ${release}, and the README agrees"
    # ...and the app must be LAUNCHED on at least that Java (RUMI-466). RUMI-429
    # moved the compile target to 17 and left every generated javaHome, and the
    # standalone NVJRE, on %JAVA_HOME_11%, so agent-deployed apps died with "main
    # class ... is not supported by this VM <version=11>". Nothing above caught it:
    # the pom and README agreed with each other, and neither is what launches the
    # app. Every runtime Java the scaffold names must be a %JAVA_HOME_<N>% with
    # N >= release, and there must be at least one, so the check cannot pass by
    # finding nothing to compare.
    local runtime_javas
    runtime_javas="$(python3 - "${app}" "${release}" <<'PYEOF'
import re, sys, pathlib
app, release = pathlib.Path(sys.argv[1]), int(sys.argv[2])
found, bad = [], []
files = [f for f in app.rglob("config.xml") if "target" not in f.parts]
files += [f for f in app.rglob("wrapper.env.vars") if "target" not in f.parts]
for f in files:
    text = f.read_text()
    for m in re.finditer(r"<javaHome>(.*?)</javaHome>|^set\.NVJRE=(.*)$", text, re.M):
        value = (m.group(1) or m.group(2)).strip()
        found.append(value)
        v = re.search(r"%JAVA_HOME_(\d+)%", value)
        if not v or int(v.group(1)) < release:
            bad.append(f"{f.relative_to(app)}: {value}")
if not found:
    print("NONE")
else:
    print("\n".join(bad))
PYEOF
)"
    [[ "${runtime_javas}" != "NONE" ]] \
        || fail "[${label}] The scaffold names no runtime Java (no <javaHome>, no NVJRE); the launch JDK is implicit"
    [[ -z "${runtime_javas}" ]] \
        || fail "[${label}] The pom compiles at release ${release} but the app is launched on an older Java:
${runtime_javas}"
    info "[${label}] Every runtime Java the scaffold names is at least ${release}"
    # A literal `--` inside an XML comment is illegal and Maven rejects the POM.
    # This repo has been bitten by it before (see the header), and it recurred
    # three times writing the runner, so it is a check rather than a habit.
    local bad_pom
    bad_pom="$(python3 - "${app}" <<'PYEOF'
import re, sys, pathlib
bad = []
for f in pathlib.Path(sys.argv[1]).rglob("pom.xml"):
    for m in re.finditer(r"<!--(.*?)-->", f.read_text(), re.S):
        if re.search(r"(?<!<!)--(?!>)", m.group(1)):
            bad.append(str(f))
print("\n".join(sorted(set(bad))))
PYEOF
)"
    [[ -z "${bad_pom}" ]] || fail "[${label}] Illegal '--' inside an XML comment: ${bad_pom}"

    info "[${label}] In-process runner scaffolded and named correctly"

    # ---- and prove it actually RUNS -----------------------------------------
    # Compiling it proves almost nothing about the thing users invoke: the
    # profile, the -pl/-am reactor invocation, %classpath, -Dbasedir, the config
    # parsing and XVM selection, and the store separation are ALL unexercised by a
    # compile. That is exactly the "passes every test, explodes in the user's app"
    # shape this script exists for.
    #
    # The gateway port is moved off 8080 on purpose: a developer machine often has
    # something on it, and a bind failure here would look like a runner defect.
    # AGENT_STUB=true (RUMI-557): the runner starts EVERY container, the agents
    # included, and a gate must never need the Agent SDK, a model or an API key.
    # Without it the agents' connectors refuse to start (no SDK under python3),
    # which is exactly what they should do on a host that is not an agent host.
    info "[${label}] Running the in-process runner"
    # Teardown for EVERY failure path once the runner is started (RUMI-583, and the
    # review of #46, which found two more): the gate exits right after, so a
    # runner that ignores one SIGTERM, or Maven and the JVM under the background
    # subshell, would otherwise outlive it. Only this gate's own process tree is
    # touched, never a pattern match (see the RUMI-532 cleanup rule).
    kill_tree() {
        local child
        for child in $(pgrep -P "$1" 2>/dev/null); do kill_tree "${child}"; done
        kill -9 "$1" 2>/dev/null || true
    }
    stop_runner() { # <runner pid or empty> <background job pid>
        if [[ -n "$1" ]]; then
            kill -TERM "$1" 2>/dev/null || true
            local _
            for _ in $(seq 1 12); do kill -0 "$1" 2>/dev/null || break; sleep 3; done
            kill -9 "$1" 2>/dev/null || true
        fi
        kill_tree "$2"
    }
    local run_log="${WORK_DIR}/${label}-in-process.log"
    (cd "${app}" && ./run-in-process.sh -Ddemo.local.gateway.http.port=8188 -DAGENT_STUB=true \
        > "${run_log}" 2>&1) &
    local runner_job=$!
    local waited=0
    while (( waited < 300 )); do
        grep -q 'service(s): pid=' "${run_log}" 2>/dev/null && break
        kill -0 "${runner_job}" 2>/dev/null || break
        sleep 5; waited=$(( waited + 5 ))
    done
    if ! grep -q 'service(s): pid=' "${run_log}"; then
        echo >&2; echo "!! [${label}] The in-process runner never came up. Log:" >&2
        tail -30 "${run_log}" >&2
        stop_runner "" "${runner_job}"
        exit 1
    fi
    local run_pid
    run_pid="$(grep -oE 'pid=[0-9]+' "${run_log}" | head -1 | cut -d= -f2)"
    # A (sev) line means a service faulted after starting -- the runner cannot
    # currently detect that itself, which is why the gate looks.
    # The runner's own advisory line contains the literal "(sev)" (it tells you to
    # look for one), so exclude its output. This is the second check here to fire
    # on prose it documents: a grep for a token the code also NAMES has to exclude
    # the naming, or it reports a fault on a healthy run.
    # awk, not `grep | grep -v`: the runner's own advisory line contains the
    # literal "(sev)" (it tells you to look for one), so the naming has to be
    # excluded or a healthy run reports a fault. And `grep -v` is not portable
    # here for the exit code -- ugrep, which shadows grep on some developer
    # machines, returns 1 from `-v` even when it prints matching lines, so
    # `grep -v ... && ...` silently never fires.
    if awk '/\(sev\)/ && $0 !~ /^\[in-process\]/{f=1} END{exit !f}' "${run_log}"; then
        echo >&2; echo "!! [${label}] A service faulted after starting:" >&2
        awk '/\(sev\)/ && $0 !~ /^\[in-process\]/' "${run_log}" | head -5 >&2
        stop_runner "${run_pid}" "${runner_job}"
        exit 1
    fi
    if [[ ! -d "${app}/test-demo-system/target/inprocess" ]]; then
        stop_runner "${run_pid}" "${runner_job}"
        fail "[${label}] The runner did not use its own store root (target/inprocess)"
    fi
    # And it must be killable: the graceful path can hang inside the engine, so
    # the runner bounds it and halts. If this times out, that bound is broken.
    kill -TERM "${run_pid}" 2>/dev/null || true
    local gone=0
    for _ in $(seq 1 12); do
        sleep 3
        kill -0 "${run_pid}" 2>/dev/null || { gone=1; break; }
    done
    if (( gone == 0 )); then
        kill -9 "${run_pid}" 2>/dev/null || true
        kill_tree "${runner_job}"
        fail "[${label}] The runner did not exit on SIGTERM -- the bounded shutdown is broken"
    fi
    info "[${label}] In-process runner started, served, and exited on SIGTERM"

    # ---- RUMI-431 / I-16 ----------------------------------------------------
    # A WARNING on a CORRECT boot trains whoever reads these logs to ignore
    # warnings, so a clean boot has to actually be clean.
    #
    # WARNING: BOTH logs, and that is the whole point of this check. Neither warning is
    # visible from the source, and they do not appear in the same place: removing
    # the jakarta.activation-api dependency reproduces the DataSource warning
    # during `mvn test` and NOT in the runner, whose classpath picks the provider
    # up transitively. A version of this check that read only the run log passed
    # a mutation run with the fix torn out -- a check that looks in one stream for
    # a warning emitted in the other is a check that can never fail.
    local jersey_noise='jakarta.activation.DataSource for a default provider|JAXBContext implementation could not be found'
    local l
    for l in "${build_log}" "${run_log}"; do
        [[ -f "${l}" ]] || continue
        # Through strip_ansi (RUMI-464): this check passes on NO match, so an escape
        # landing inside the warning text would make it pass silently.
        if grep -qE "${jersey_noise}" <(strip_ansi "${l}"); then
            echo >&2
            echo "!! [${label}] The webservice logs a spurious Jersey warning in ${l##*/}:" >&2
            strip_ansi "${l}" | grep -E "${jersey_noise}" | head -3 >&2 || true
            echo "!! A warning on a correct boot teaches people to ignore warnings." >&2
            echo "!! Supply the missing provider; do not raise the logger level." >&2
            exit 1
        fi
    done
    info "[${label}] Webservice boots with no spurious Jersey warnings (build + run logs)"
}

for mode in ${MODES:-samples bare}; do
    case "${mode}" in
        samples) verify_mode samples true  SystemBootTest WebserviceTest JacksonJsonTest ;;
        bare)    verify_mode bare    false SystemBootTest BareWebserviceTest JacksonJsonTest ;;
        *)       fail "Unknown mode '${mode}'; expected 'samples' or 'bare'" ;;
    esac
done

# ---- RUMI-581: an app whose only service is a webservice ---------------------
# The full app above cannot show the RUMI-569 defect: its agents declare
# jackson-databind directly, and Maven takes the nearest declaration, so its
# -system module resolved the pin by luck. Here nothing but the parent pom can
# give the -system module the right Jackson.
info "[webservice-only] Scaffolding an app with only a webservice"
WEB_ONLY_DIR="${WORK_DIR}/out-webservice-only"
mkdir -p "${WEB_ONLY_DIR}"
web_only_app="$("${JAVA_HOME}/bin/java" -cp "${CP}:${WORK_DIR}" Build \
    "${WEB_ONLY_DIR}" "${RUMI_VERSION}" false webservice-only | tail -1)"
[[ -d "${web_only_app}" ]] || fail "[webservice-only] Scaffolding did not produce an app at '${web_only_app}'"
(cd "${web_only_app}" && "${MVN}" package -DskipTests > "${WEB_ONLY_DIR}/package.log" 2>&1) \
    || fail "[webservice-only] The app failed to package; see ${WEB_ONLY_DIR}/package.log"
check_jackson webservice-only "${web_only_app}" "${web_only_app}/test-demo-system/target/test-demo-system-1.0.0-SNAPSHOT.xar"

# ---- RUMI-597: an event-sourced app, in both modes ----------------------------
# Event sourcing is the quickstart's other HA model, and its templates are a
# different tree (service/*/es, config/*/es): no state model, no state factory,
# state in plain Java fields. Nothing above touches them. EventSourcingTest runs
# the ledger as a primary and a backup and calls it through the webservice; with
# samples it also proves the backup's own count matches the primary's, which
# only replaying the replicated messages can produce. Its own JVM (RUMI-460).
verify_event_sourcing() {
    local label="event-sourcing-$1"
    local include_samples="$2"
    local out_dir="${WORK_DIR}/out-${label}"
    info "[${label}] Scaffolding an event-sourced app"
    mkdir -p "${out_dir}"
    local app
    app="$("${JAVA_HOME}/bin/java" -cp "${CP}:${WORK_DIR}" Build \
        "${out_dir}" "${RUMI_VERSION}" "${include_samples}" event-sourcing | tail -1)"
    [[ -d "${app}" ]] || fail "[${label}] Scaffolding did not produce an app at '${app}'"
    local test_dir="${app}/test-demo-system/src/test/java/com/example/demo"
    mkdir -p "${test_dir}"
    cp "${EXAMPLES}/EventSourcingTest.java" "${test_dir}/" || fail "[${label}] Could not stage EventSourcingTest"
    info "[${label}] Building and running the event-sourced services"
    if ! (cd "${app}" && "${MVN}" test -Dtest=EventSourcingTest -Dsurefire.failIfNoSpecifiedTests=false \
            -Dexpect.samples="${include_samples}" 2>&1 | tee "${out_dir}/EventSourcingTest.log"); then
        report_test_failure "${app}" "${label}" "${out_dir}/EventSourcingTest.log"
        echo >&2
        echo "!! [${label}] EventSourcingTest failed: see ${out_dir}/EventSourcingTest.log" >&2
        echo "!! Inspect the app at: ${app}" >&2
        exit 1
    fi
    # Required to have RUN and passed, as for the own-JVM tests above (RUMI-464: through strip_ansi).
    grep -qE "Tests run: [1-9][0-9]*, Failures: 0, Errors: 0, Skipped: 0, .* in com\.example\.demo\.EventSourcingTest[[:space:]]*\$" \
            <(strip_ansi "${out_dir}/EventSourcingTest.log") \
        || { report_test_failure "${app}" "${label}" "${out_dir}/EventSourcingTest.log"
             fail "[${label}] EventSourcingTest did not run and pass; see ${out_dir}/EventSourcingTest.log"; }
    (cd "${app}" && "${MVN}" package -DskipTests > "${out_dir}/package.log" 2>&1) \
        || fail "[${label}] The event-sourced app failed to package; see ${out_dir}/package.log"
    info "[${label}] Event-sourced processor and webservice built, ran and replicated"
}

for mode in ${MODES:-samples bare}; do
    case "${mode}" in
        samples) verify_event_sourcing samples true ;;
        bare)    verify_event_sourcing bare    false ;;
    esac
done

# ---- RUMI-666: async request-reply between two services, in both modes -------
# enable_request_reply_with writes a bus, a generated class and handlers that must all agree with what Rumi's own
# request-reply needs: metadata version 3 (without it the TARGET engine stops at its first sendReply), requests keyed
# by the target's ENGINE name (the bare name reaches no one and logs nothing) and replies filtered to the requester.
# RequestReplyTest injects a trigger into the caller, whose handler sends three requests without blocking; two
# replies must arrive at the generated reply handler with the request ids they were sent with, and the request the
# processor never answers must time out. Its own JVM (RUMI-460).
verify_request_reply() {
    local label="request-reply-$1"
    local include_samples="$2"
    local out_dir="${WORK_DIR}/out-${label}"
    info "[${label}] Scaffolding two services with request-reply between them"
    mkdir -p "${out_dir}"
    local app
    app="$("${JAVA_HOME}/bin/java" -cp "${CP}:${WORK_DIR}" Build \
        "${out_dir}" "${RUMI_VERSION}" "${include_samples}" request-reply | tail -1)"
    [[ -d "${app}" ]] || fail "[${label}] Scaffolding did not produce an app at '${app}'"
    local test_dir="${app}/test-demo-system/src/test/java/com/example/demo"
    mkdir -p "${test_dir}"
    cp "${EXAMPLES}/RequestReplyTest.java" "${test_dir}/" || fail "[${label}] Could not stage RequestReplyTest"
    info "[${label}] Building and running the request-reply exchange"
    if ! (cd "${app}" && "${MVN}" test -Dtest=RequestReplyTest -Dsurefire.failIfNoSpecifiedTests=false \
            2>&1 | tee "${out_dir}/RequestReplyTest.log"); then
        report_test_failure "${app}" "${label}" "${out_dir}/RequestReplyTest.log"
        echo >&2
        echo "!! [${label}] RequestReplyTest failed: see ${out_dir}/RequestReplyTest.log" >&2
        echo "!! Inspect the app at: ${app}" >&2
        exit 1
    fi
    grep -qE "Tests run: [1-9][0-9]*, Failures: 0, Errors: 0, Skipped: 0, .* in com\.example\.demo\.RequestReplyTest[[:space:]]*\$" \
            <(strip_ansi "${out_dir}/RequestReplyTest.log") \
        || { report_test_failure "${app}" "${label}" "${out_dir}/RequestReplyTest.log"
             fail "[${label}] RequestReplyTest did not run and pass; see ${out_dir}/RequestReplyTest.log"; }
    # the timeout's WARNING says where the request went, so a mis-keyed request is never silent
    grep -qF "channel 'requests', key 'demo-order-processor-1'" <(strip_ansi "${out_dir}/RequestReplyTest.log") \
        || { report_test_failure "${app}" "${label}" "${out_dir}/RequestReplyTest.log"
             fail "[${label}] The timed-out request logged no WARNING naming its bus and key (RUMI-666)"; }
    info "[${label}] Requests sent without blocking, replies and a timeout came back"
}

for mode in ${MODES:-samples bare}; do
    case "${mode}" in
        samples) verify_request_reply samples true ;;
        bare)    verify_request_reply bare    false ;;
    esac
done

info "Generated apps built and ran cleanly against Rumi ${RUMI_VERSION} in every scaffold mode"

# Only clean up on success; a failed run leaves the app for inspection.
if [[ -z "${WORK_DIR_PRESERVE:-}" ]]; then
    rm -rf "${WORK_DIR}"
fi
