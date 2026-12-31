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

import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.model.FieldDef;
import com.neeve.appbuilder.model.RequestReplyTargetDef;
import com.neeve.appbuilder.test.TestAppFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * RUMI-666. Enabling a service for asynchronous request-reply with another writes what the RUMI-642 proof showed is
 * needed, each piece of which fails silently or stops an engine when wrong. That a generated app actually exchanges
 * requests and replies through it is proven by {@code ci/verify-generated-app.sh}; this covers what the editor
 * writes and refuses.
 */
public class RequestReplyEditorTest {
    private static final String TARGET = "order-processor";
    private static final String REQUESTER = "caller";

    private Path tempDir;
    private Path appRoot;
    private Path config;
    private Path requesterSource;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("requestreply-");
        appRoot = TestAppFactory.newApp("demo").packageName("com.example.demo").scaffoldAt(tempDir);
        TestAppFactory.addProcessor(appRoot, TARGET);
        TestAppFactory.addProcessor(appRoot, REQUESTER);
        MessageEditor.addMessage(appRoot, TARGET, FieldEditor.ModelScope.ROE_MESSAGES, "LookupOrder",
            List.of(new FieldDef("orderId", "String", Map.of())), false);
        MessageEditor.addMessage(appRoot, TARGET, FieldEditor.ModelScope.ROE_MESSAGES, "OrderFound",
            List.of(new FieldDef("status", "String", Map.of())), false);
        ApiOperationEditor.addOperation(appRoot, TARGET, "lookupOrder", "LookupOrder", "OrderFound", false);
        config = ConnectorSupport.configPath(appRoot, AppIntrospector.loadAppParams(appRoot).getTokenMap());
        requesterSource = AppIntrospector.resolveMainJavaFile(appRoot, REQUESTER).getParent();
    }

    @After
    public void tearDown() throws Exception {
        TestAppFactory.deleteRecursive(tempDir);
    }

    private ChangeSet enable() throws Exception {
        return RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, TARGET, false);
    }

    @Test
    public void enablingWritesTheBusTheClassesAndTheHandlers() throws Exception {
        ChangeSet cs = enable();
        assertFalse(cs.isNoop());
        assertTrue("the reason says how to send and where replies arrive: " + cs.getReason(),
            cs.getReason().contains("OrderProcessorRequests.of(_engine, _messageSender).<operation>(request, timeoutMillis)")
                && cs.getReason().contains("sendReply(request, response)"));

        String cfg = Files.readString(config);
        // the target's client bus, which the target joins by itself and sendReply needs
        assertTrue(cfg, cfg.contains("name=\"demo-order-processor-1_client_bus\""));
        // the requester's bus: named for the Rumi Monitor, at the client bus address with request-reply metadata
        assertTrue(cfg, cfg.contains("<bus descriptor=\"${REQUEST_REPLY_BUS_DESCRIPTOR}\" name=\"caller-to-order-processor\">")
            || cfg.contains("<bus name=\"caller-to-order-processor\" descriptor=\"${REQUEST_REPLY_BUS_DESCRIPTOR}\">"));
        assertTrue(cfg, cfg.contains("<REQUEST_REPLY_BUS_DESCRIPTOR>loopback://demo-client&amp;sma_metadata_version=3</REQUEST_REPLY_BUS_DESCRIPTOR>"));
        // requests keyed by the target's ENGINE name, never the bare service name
        assertTrue(cfg, cfg.contains("<key>demo-order-processor-1</key>"));
        assertFalse(cfg, cfg.contains("<key>order-processor</key>"));
        assertTrue(cfg, cfg.contains("<key>${clientId}</key>"));
        assertTrue(cfg, cfg.contains("<qos>Guaranteed</qos>"));
        // the requester lists requests to send on it, and joins only its own replies
        assertTrue(cfg, cfg.contains("<channel join=\"false\" name=\"requests\"/>") || cfg.contains("<channel name=\"requests\" join=\"false\"/>"));
        assertTrue(cfg, cfg.contains("<filter>clientId=demo-caller-1</filter>"));
        assertTrue(ConfigValidator.validate(appRoot).isOk());

        String support = Files.readString(requesterSource.resolve("requests/RequestReply.java"));
        assertTrue(support.contains(RequestReplyEditor.SUPPORT_MARKER));
        assertTrue(support, support.contains("CLIENT_ID = \"demo-caller-1\""));
        assertTrue(support.contains("_sender.sendMessage(bus, \"requests\", request)"));
        assertTrue(support.contains("request.setRequestorIdAsRaw(_clientId)"));
        assertFalse("never through the bus's default channel", support.contains("sendMessageThroughBus"));

        String target = Files.readString(requesterSource.resolve("requests/OrderProcessorRequests.java"));
        assertTrue(target, target.contains("// @request-reply target=demo-order-processor-1 bus=caller-to-order-processor"));
        assertTrue(target, target.contains("public long lookupOrder(final LookupOrder request, final long timeoutMillis)"));
        assertTrue(target, target.contains("import com.example.demo.roe.LookupOrder;"));

        String main = Files.readString(requesterSource.resolve("Main.java"));
        assertTrue(main, main.contains("onOrderFound("));
        assertTrue(main, main.contains("com.example.demo.caller.requests.RequestReply.configureBuses(descriptor);"));
        assertTrue(cfg, cfg.contains("caller-replies"));
        assertTrue(main, main.contains("RequestReply.of(_engine, _messageSender).onReply(message.getRequestId())"));
        assertFalse("the generated handlers never name the target's class, which disabling deletes: " + main,
            main.contains("OrderProcessorRequests"));
        assertTrue(main, main.contains("onRequestReplyTimeout("));
        assertTrue(MessageIntrospector.getMessage(appRoot, null, "RequestReplyTimeout", FieldEditor.ModelScope.ROE_MESSAGES) != null);

        List<RequestReplyTargetDef> targets = RequestReplyEditor.listRequestReplyTargets(appRoot, REQUESTER);
        assertEquals(1, targets.size());
        assertEquals(TARGET, targets.get(0).getTarget());
        assertEquals("demo-order-processor-1", targets.get(0).getTargetEngine());
        assertEquals("caller-to-order-processor", targets.get(0).getBus());
        assertTrue(targets.get(0).getOperations().toString(),
            targets.get(0).getOperations().contains("lookupOrder(LookupOrder) -> OrderFound"));

        assertTrue("enabling again changes nothing", enable().isNoop());
    }

    @Test
    public void theGeneratedHandlerKeepsItsGuidanceAndARerunSaysNothingAboutIt() throws Exception {
        // RUMI-715: the comment inside the generated handler was dropped, and the re-run then called that handler
        // "written for another target".
        enable();
        String main = Files.readString(requesterSource.resolve("Main.java"));
        assertTrue(main, main.contains("sent to " + TARGET + ": find the context you"));
        assertTrue(main, main.contains("No reply in time to request message.getForRequest()"));
        ChangeSet again = enable();
        assertTrue(again.isNoop());
        assertFalse(again.getReason(), again.getReason().contains("written for another target"));
    }

    @Test
    public void aHandlerFromAnAppWhoseCommentWasLostIsStillRecognisedOnARerun() throws Exception {
        // Apps of 1.0.36 and 1.0.37 have the generated handler without its comment: with no other target replying
        // with its type, it is this target's.
        enable();
        Path mainFile = requesterSource.resolve("Main.java");
        String main = Files.readString(mainFile);
        String stripped = main.replaceAll("(?m)^\\s*// (The reply to a|stored for it by|No reply in time|message\\.getTargetEngine).*\\R", "");
        assertFalse("the comments were stripped for the test", stripped.contains("sent to " + TARGET + ":"));
        Files.writeString(mainFile, stripped);
        ChangeSet again = enable();
        assertTrue(again.isNoop());
        assertFalse(again.getReason(), again.getReason().contains("written for another target"));
    }

    @Test
    public void aDryRunWritesNothing() throws Exception {
        String before = Files.readString(config);
        ChangeSet cs = RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, TARGET, true);
        assertFalse(cs.isApplied());
        assertEquals(before, Files.readString(config));
        assertFalse(Files.exists(requesterSource.resolve("requests")));
    }

    @Test
    public void refusals() throws Exception {
        TestAppFactory.addProcessor(appRoot, "ledger", ServiceBuilder.ServiceHAModel.STATE_REPLICATION, false, 2);
        assertRefused(() -> RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, REQUESTER, false), "with itself");
        assertRefused(() -> RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, "nope", false), "not found");
        assertRefused(() -> RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, "ledger", false), "partitions");
        assertRefused(() -> RequestReplyEditor.enableRequestReplyWith(appRoot, "ledger", TARGET, false), "partitions");

        // an api.xml edited by hand to name the target's own message, not ROE (add_operation refuses that itself):
        // the requester builds against ROE and could not compile against it
        MessageEditor.addMessage(appRoot, TARGET, FieldEditor.ModelScope.SERVICE_MESSAGES, "LocalAsk",
            List.of(new FieldDef("q", "String", Map.of())), false);
        Path api = AppIntrospector.resolveApiXmlFile(appRoot, TARGET);
        String xml = Files.readString(api);
        int at = xml.indexOf("<operation ");
        Files.writeString(api, xml.substring(0, at)
            + "<operation name=\"localAsk\" inMessage=\"LocalAsk\" outMessage=\"OrderFound\"/>\n        "
            + xml.substring(at));
        assertRefused(() -> enable(), "not in the shared ROE model");
        assertFalse("nothing written when refused", Files.readString(config).contains("caller-to-order-processor"));
    }

    @Test
    public void aHandWrittenFileInTheRequestsPackageIsNeverOverwritten() throws Exception {
        Path mine = requesterSource.resolve("requests/OrderProcessorRequests.java");
        Files.createDirectories(mine.getParent());
        Files.writeString(mine, "package x; class OrderProcessorRequests {}");
        assertRefused(() -> enable(), "was not generated by App Builder");
        assertEquals("package x; class OrderProcessorRequests {}", Files.readString(mine));
    }

    @Test
    public void twoTargetsShareTheSupportClassAndTheDescriptor() throws Exception {
        TestAppFactory.addProcessor(appRoot, "billing");
        MessageEditor.addMessage(appRoot, "billing", FieldEditor.ModelScope.ROE_MESSAGES, "Charge",
            List.of(new FieldDef("amount", "Long", Map.of())), false);
        MessageEditor.addMessage(appRoot, "billing", FieldEditor.ModelScope.ROE_MESSAGES, "Charged",
            List.of(new FieldDef("ok", "Boolean", Map.of())), false);
        ApiOperationEditor.addOperation(appRoot, "billing", "charge", "Charge", "Charged", false);
        enable();
        Path support = requesterSource.resolve("requests/RequestReply.java");
        Files.writeString(support, Files.readString(support) + "\n// edited by the developer\n");
        RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, "billing", false);

        assertTrue("the shared class is never rewritten", Files.readString(support).contains("// edited by the developer"));
        assertTrue(Files.exists(requesterSource.resolve("requests/BillingRequests.java")));
        String cfg = Files.readString(config);
        assertTrue(cfg.contains("caller-to-billing"));
        assertTrue(cfg.contains("<key>demo-billing-1</key>"));
        // replies on ONE bus for both targets: a responses join per target bus delivers each reply once per bus
        assertEquals("one replies bus declared", 1, count(cfg, "name=\"caller-replies\" descriptor") + count(cfg, "descriptor=\"${REQUEST_REPLY_BUS_DESCRIPTOR}\" name=\"caller-replies\""));
        assertEquals("the replies filter is joined once", 1, count(cfg, "<filter>clientId=demo-caller-1</filter>"));
        assertEquals("one ${clientId} key: the replies bus's", 1, count(cfg, "<key>${clientId}</key>"));
        assertEquals("one bus-configuring injection point in Main", 1,
            count(Files.readString(requesterSource.resolve("Main.java")), RequestReplyEditor.BUSES_MARKER));
        assertEquals("one descriptor per profile, shared by both buses",
            count(cfg, "<REQUEST_REPLY_BUS_DESCRIPTOR>"), count(cfg, "<REST_CLIENT_BUS_DESCRIPTOR>"));
        assertEquals(2, RequestReplyEditor.listRequestReplyTargets(appRoot, REQUESTER).size());
        assertTrue(Files.readString(requesterSource.resolve("Main.java")).contains("onCharged("));
    }

    @Test
    public void disablingRemovesTheClassAndTheBusButLeavesTheHandlers() throws Exception {
        enable();
        ChangeSet cs = RequestReplyEditor.disableRequestReplyWith(appRoot, REQUESTER, TARGET, false, false);
        // RUMI-684: the reason names the CLI command beside the tool
        assertTrue(cs.getReason(), cs.getReason().contains("remove_handler (CLI: rumi dev handler remove)")
                   && cs.getReason().contains("caller's Main"));
        assertFalse(cs.isNoop());
        assertFalse(Files.exists(requesterSource.resolve("requests/OrderProcessorRequests.java")));
        String cfg = Files.readString(config);
        assertFalse(cfg, cfg.contains("caller-to-order-processor"));
        assertFalse("the last such bus takes the descriptor with it", cfg.contains("REQUEST_REPLY_BUS_DESCRIPTOR"));
        assertFalse("and the replies bus", cfg.contains("caller-replies"));
        assertTrue("handlers are the app's code by now", Files.readString(requesterSource.resolve("Main.java")).contains("onOrderFound("));
        assertTrue(ConfigValidator.validate(appRoot).isOk());
        assertTrue(RequestReplyEditor.listRequestReplyTargets(appRoot, REQUESTER).isEmpty());
        assertTrue(RequestReplyEditor.disableRequestReplyWith(appRoot, REQUESTER, TARGET, false, false).isNoop());
        // RUMI-691: enabled again, the handlers the first enable generated are not warned about
        RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, TARGET, false);
        String again = RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, TARGET, false).getReason();
        assertFalse(again, again != null && again.contains("already handled"));
    }

    @Test
    public void disablingIsRefusedWhileOtherCodeUsesTheClass() throws Exception {
        enable();
        Path user = requesterSource.resolve("Orders.java");
        Files.writeString(user, "package com.example.demo.caller;\nclass Orders { OrderProcessorRequests r; }\n");
        assertRefused(() -> RequestReplyEditor.disableRequestReplyWith(appRoot, REQUESTER, TARGET, false, false), "Orders.java");
        assertTrue(Files.exists(requesterSource.resolve("requests/OrderProcessorRequests.java")));
        RequestReplyEditor.disableRequestReplyWith(appRoot, REQUESTER, TARGET, true, false);
        assertFalse(Files.exists(requesterSource.resolve("requests/OrderProcessorRequests.java")));
    }

    @Test
    public void aTargetCannotBeRemovedWhileARequesterCallsItAndARequestersBusesGoWithIt() throws Exception {
        enable();
        assertRefused(() -> ServiceRemover.removeService(appRoot, TARGET, false), "caller still send it requests");
        ServiceRemover.removeService(appRoot, REQUESTER, false);
        String cfg = Files.readString(config);
        assertFalse(cfg, cfg.contains("caller-to-order-processor"));
        assertFalse(cfg.contains("REQUEST_REPLY_BUS_DESCRIPTOR"));
        assertTrue(ConfigValidator.validate(appRoot).isOk());
        ServiceRemover.removeService(appRoot, TARGET, false);
    }

    @Test
    public void disablingIsRefusedWhileMainSendsThroughTheClassAndLeavesMainCompilableOtherwise() throws Exception {
        enable();
        JavaSourceEditor.addHandler(appRoot, REQUESTER, "onStartLookups", "OrderFound",
            "OrderProcessorRequests.of(_engine, _messageSender).lookupOrder(null, 1000);",
            List.of("com.example.demo.caller.requests.OrderProcessorRequests"), false);
        assertRefused(() -> RequestReplyEditor.disableRequestReplyWith(appRoot, REQUESTER, TARGET, false, false), "Main.java");
        assertTrue(Files.exists(requesterSource.resolve("requests/OrderProcessorRequests.java")));
    }

    @Test
    public void enablingAgainAddsTheMethodsOfOperationsTheTargetGainedSince() throws Exception {
        enable();
        MessageEditor.addMessage(appRoot, TARGET, FieldEditor.ModelScope.ROE_MESSAGES, "CancelOrder",
            List.of(new FieldDef("orderId", "String", Map.of())), false);
        MessageEditor.addMessage(appRoot, TARGET, FieldEditor.ModelScope.ROE_MESSAGES, "CancelAck",
            List.of(new FieldDef("ok", "Boolean", Map.of())), false);
        ApiOperationEditor.addOperation(appRoot, TARGET, "cancelOrder", "CancelOrder", "CancelAck", false);
        ChangeSet again = enable();
        assertFalse(again.isNoop());
        String target = Files.readString(requesterSource.resolve("requests/OrderProcessorRequests.java"));
        assertTrue(target, target.contains("public long cancelOrder(final CancelOrder request, final long timeoutMillis)"));
        assertTrue(target, target.contains("import com.example.demo.roe.CancelOrder;"));
        assertEquals("the existing method is not added twice", 1, count(target, "public long lookupOrder(final LookupOrder request, final long timeoutMillis)"));
        assertTrue(Files.readString(requesterSource.resolve("Main.java")).contains("onCancelAck("));
        assertTrue(enable().isNoop());
    }

    @Test
    public void aHandlerWhoseCommentNamesAnotherTargetIsReportedEvenWhenThatTargetCannotBeRead() throws Exception {
        // Review of #79: the comment is believed; the other targets' api.xml is only for handlers that lost it.
        enable();
        TestAppFactory.addProcessor(appRoot, "archive");
        ApiOperationEditor.addOperation(appRoot, "archive", "findOrder", "LookupOrder", "OrderFound", false);
        Files.delete(AppIntrospector.resolveApiXmlFile(appRoot, TARGET));
        ChangeSet cs = RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, "archive", false);
        assertTrue(cs.getReason(), cs.getReason().contains("handler for OrderFound, written for another target, now also receives archive"));
    }

    @Test
    public void aSecondTargetSharingAReplyTypeIsToldToCallOnReply() throws Exception {
        enable();
        TestAppFactory.addProcessor(appRoot, "archive");
        ApiOperationEditor.addOperation(appRoot, "archive", "findOrder", "LookupOrder", "OrderFound", false);
        ChangeSet cs = RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, "archive", false);
        // the handler the first enable generated already calls onReply: it is told it now gets archive's replies too,
        // not told to call onReply (RUMI-691)
        assertTrue(cs.getReason(), cs.getReason().contains("handler for OrderFound, written for another target, now also receives archive")
            && !cs.getReason().contains("Main already handled OrderFound"));
    }

    @Test
    public void aDeclaredClientBusWhoseAddressIsAVariableGetsItsValuePerProfile() throws Exception {
        String cfg = Files.readString(config);
        cfg = cfg.replace("</buses>", "<bus name=\"demo-order-processor-1_client_bus\" descriptor=\"${ORDERS_BUS}\"/></buses>");
        cfg = cfg.replaceFirst("(<APP_BUS_DESCRIPTOR>[^<]*</APP_BUS_DESCRIPTOR>)",
            "$1<ORDERS_BUS>solace://broker:55555&amp;vpn_name=v</ORDERS_BUS>");
        Files.writeString(config, cfg);
        try {
            enable();
            fail("a profile that does not set ORDERS_BUS must be refused");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("ORDERS_BUS"));
        }
        // set it in every profile that sets the application bus, and enable again
        Files.writeString(config, Files.readString(config).replaceAll("(<APP_BUS_DESCRIPTOR>[^<]*</APP_BUS_DESCRIPTOR>)(?!<ORDERS_BUS>)",
            "$1<ORDERS_BUS>solace://broker:55555&amp;vpn_name=v</ORDERS_BUS>"));
        enable();
        String after = Files.readString(config);
        assertTrue(after, after.contains("descriptor=\"${CALLER_TO_ORDER_PROCESSOR_BUS_DESCRIPTOR}\""));
        assertTrue(after, after.contains("<CALLER_TO_ORDER_PROCESSOR_BUS_DESCRIPTOR>solace://broker:55555&amp;vpn_name=v"
            + "&amp;sma_metadata_version=3&amp;use_default_queue_name_as_default_client_id=true</CALLER_TO_ORDER_PROCESSOR_BUS_DESCRIPTOR>"));
        RequestReplyEditor.disableRequestReplyWith(appRoot, REQUESTER, TARGET, true, false);
        assertFalse(Files.readString(config).contains("CALLER_TO_ORDER_PROCESSOR_BUS_DESCRIPTOR"));
    }

    @Test
    public void aFolderOfTheDevelopersInTheRequestsPackageBreaksNothing() throws Exception {
        enable();
        Files.createDirectories(requesterSource.resolve("requests/model"));
        assertEquals(1, RequestReplyEditor.listRequestReplyTargets(appRoot, REQUESTER).size());
        assertRefused(() -> ServiceRemover.removeService(appRoot, TARGET, false), "caller still send it requests");
    }

    @Test
    public void aRefusedRemovalWritesNothing() throws Exception {
        TestAppFactory.addWebservice(appRoot, "gateway");
        ServiceClientEditor.addServiceClient(appRoot, "gateway", TARGET, false);
        RequestReplyEditor.enableRequestReplyWith(appRoot, REQUESTER, "gateway", false);
        Path client = AppIntrospector.resolveMainJavaFile(appRoot, "gateway").getParent().resolve("rest/OrderProcessorClient.java");
        String before = Files.readString(config);
        assertRefused(() -> ServiceRemover.removeService(appRoot, "gateway", false), "caller still send it requests");
        assertTrue("the gateway's own client was not removed before the refusal", Files.exists(client));
        assertEquals(before, Files.readString(config));
    }

    @Test
    public void removingTheLastServiceClientKeepsTheClientBusARequesterSendsThrough() throws Exception {
        TestAppFactory.addWebservice(appRoot, "gateway");
        ServiceClientEditor.addServiceClient(appRoot, "gateway", TARGET, false);
        enable();
        ServiceClientEditor.removeServiceClient(appRoot, "gateway", TARGET, true, false);
        String cfg = Files.readString(config);
        assertTrue(cfg, cfg.contains("name=\"demo-order-processor-1_client_bus\""));
        assertTrue(cfg.contains("<REST_CLIENT_BUS_DESCRIPTOR>"));
    }

    @Test
    public void theSupportClassImportsTheTimeoutFromTheRoeModelsOwnNamespace() throws Exception {
        enable();
        String support = Files.readString(requesterSource.resolve("requests/RequestReply.java"));
        assertTrue(support, support.contains("import com.example.demo.roe.RequestReplyTimeout;"));
        assertFalse(support.contains("{{"));
    }

    @Test
    public void aSameNamedMessageOfTheRequestersOwnModelIsRefusedBeforeAnythingIsWritten() throws Exception {
        MessageEditor.addMessage(appRoot, REQUESTER, FieldEditor.ModelScope.SERVICE_MESSAGES, "OrderFound",
            List.of(new FieldDef("local", "String", Map.of())), false);
        String before = Files.readString(config);
        assertRefused(() -> enable(), "own model also has a message named OrderFound");
        assertEquals(before, Files.readString(config));
        assertFalse(Files.exists(requesterSource.resolve("requests")));
    }

    @Test
    public void aSameNamedMessageOfTheTargetsOwnModelDoesNotHideTheRoeOne() throws Exception {
        MessageEditor.addMessage(appRoot, TARGET, FieldEditor.ModelScope.SERVICE_MESSAGES, "OrderFound",
            List.of(new FieldDef("local", "String", Map.of())), false);
        assertFalse(enable().isNoop());
        String target = Files.readString(requesterSource.resolve("requests/OrderProcessorRequests.java"));
        assertTrue(target, target.contains("import com.example.demo.roe.OrderFound;"));
    }

    @Test
    public void aTakenHandlerNameGetsAFreeOne() throws Exception {
        MessageEditor.addMessage(appRoot, REQUESTER, FieldEditor.ModelScope.ROE_MESSAGES, "Other",
            List.of(new FieldDef("x", "String", Map.of())), false);
        JavaSourceEditor.addHandler(appRoot, REQUESTER, "onOrderFound", "Other", "", false);
        enable();
        String main = Files.readString(requesterSource.resolve("Main.java"));
        assertTrue(main, main.contains("onOrderFoundFromOrderProcessor("));
    }

    @Test
    public void aMainWithoutAnInjectionPointIsRefusedBeforeAnythingIsWritten() throws Exception {
        Path main = requesterSource.resolve("Main.java");
        Files.writeString(main, Files.readString(main).replace("@AppInjectionPoint", "// injection point removed"));
        String before = Files.readString(config);
        assertRefused(() -> enable(), "no @AppInjectionPoint");
        assertEquals(before, Files.readString(config));
        assertFalse(Files.exists(requesterSource.resolve("requests")));
    }

    @Test
    public void aDeclaredClientBusVariableSetOnlyInTheGlobalEnvIsUsed() throws Exception {
        String cfg = Files.readString(config);
        cfg = cfg.replace("</buses>", "<bus name=\"demo-order-processor-1_client_bus\" descriptor=\"${ORDERS_BUS}\"/></buses>");
        Files.writeString(config, cfg);
        Path cfgPath = config;
        org.w3c.dom.Document doc = XmlDomUtils.parseXmlDocument(cfgPath);
        org.w3c.dom.Element env = XmlDomUtils.getOrCreateChild(doc.getDocumentElement(), "env");
        org.w3c.dom.Element var = doc.createElementNS(doc.getDocumentElement().getNamespaceURI(), "ORDERS_BUS");
        var.setTextContent("loopback://demo-client");
        env.appendChild(var);
        XmlDomUtils.saveXmlDocument(doc, cfgPath);
        enable();
        assertTrue(Files.readString(config).contains(
            "<CALLER_TO_ORDER_PROCESSOR_BUS_DESCRIPTOR>loopback://demo-client&amp;sma_metadata_version=3</CALLER_TO_ORDER_PROCESSOR_BUS_DESCRIPTOR>"));
    }

    @Test
    public void twoPairsThatWouldShareABusNameAreRefused() throws Exception {
        TestAppFactory.addProcessor(appRoot, "x");
        TestAppFactory.addProcessor(appRoot, "y-to-z");
        TestAppFactory.addProcessor(appRoot, "x-to-y");
        TestAppFactory.addProcessor(appRoot, "z");
        RequestReplyEditor.enableRequestReplyWith(appRoot, "x", "y-to-z", false);
        assertRefused(() -> RequestReplyEditor.enableRequestReplyWith(appRoot, "x-to-y", "z", false), "same name");
    }

    @Test
    public void aSolaceAddressGetsAClientNameOfItsOwn() {
        assertEquals("solace://h:55555&vpn_name=v&sma_metadata_version=3&use_default_queue_name_as_default_client_id=true",
            RequestReplyEditor.withRequestReply("solace://h:55555&vpn_name=v"));
        assertEquals("loopback://demo-client&sma_metadata_version=3",
            RequestReplyEditor.withRequestReply("loopback://demo-client"));
        assertEquals("added once", "loopback://x&sma_metadata_version=3",
            RequestReplyEditor.withRequestReply("loopback://x&sma_metadata_version=3"));
    }

    private static int count(String text, String needle) {
        int n = 0;
        int at = text.indexOf(needle);
        while (at >= 0) {
            n++;
            at = text.indexOf(needle, at + needle.length());
        }
        return n;
    }

    private interface Call {
        void run() throws Exception;
    }

    private static void assertRefused(Call call, String expected) {
        try {
            call.run();
            fail("expected a refusal containing '" + expected + "'");
        } catch (IllegalArgumentException | IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(expected));
        } catch (Exception e) {
            throw new AssertionError("unexpected " + e, e);
        }
    }

    @Test
    public void listingAServiceThatDoesNotExistIsRefused() throws Exception {
        // RUMI-684: a typo used to list as a service that asks no one
        assertRefused(() -> RequestReplyEditor.listRequestReplyTargets(appRoot, "ordrs"), "not found");
    }

    @Test
    public void aPossessiveIsSpelledForTheName() {
        // RUMI-684: "orders'" not "orders's"
        assertEquals("orders'", TokenUtils.possessive("orders"));
        assertEquals("gateway's", TokenUtils.possessive("gateway"));
    }

    @Test
    public void aCommentQuotingTheCallIsNotTheCall() {
        // review of #72: a TODO that quotes onReply is not a handler that calls it
        String todo = "// TODO: RequestReply.of(_engine, _messageSender).onReply(message.getRequestId())\nprocess(message);";
        String code = RequestReplyEditor.withoutComments(todo);
        assertFalse(code, code.contains(".onReply("));
        assertTrue(RequestReplyEditor.withoutComments("if (RequestReply.of(_engine, _messageSender).onReply(id)) { }").contains(".onReply("));
    }
}
