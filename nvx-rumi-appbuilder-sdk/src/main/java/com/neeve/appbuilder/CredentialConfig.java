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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * RUMI-644: the config.xml wiring of credentials. One bus, {@code <app>-credentials}, with one channel per connector,
 * {@code credentials-<connector>}: the credential service lists each channel to send on it, and a service that uses a
 * connector's credentials joins that connector's channel only.
 */
final class CredentialConfig {
    static final String CHANNEL_PREFIX = "credentials-";
    static final String DESCRIPTOR = "${CREDENTIALS_BUS_DESCRIPTOR::${APP_BUS_DESCRIPTOR}}";

    private CredentialConfig() {
    }

    static String busName(Map<String, String> tokens) {
        return tokens.get(TokenUtils.toToken("AppTokenName")) + "-credentials";
    }

    static String channel(String connector) {
        return CHANNEL_PREFIX + connector;
    }

    /** The app's credential service, or null when it has none. */
    static String credentialService(Path appRoot) throws IOException {
        String found = null;
        for (String service : ServiceIntrospector.listServiceNames(appRoot)) {
            if (found == null && AppIntrospector.resolveServiceType(appRoot, service) == ServiceBuilder.ServiceType.CREDENTIAL) {
                found = service;
            }
        }
        return found;
    }

    /** Declares the connector's channel on the credentials bus (and the bus); true when it changed the document. */
    static boolean ensureChannel(Document doc, Map<String, String> tokens, String connector) {
        Element root = doc.getDocumentElement();
        String ns = root.getNamespaceURI();
        Element buses = XmlDomUtils.getOrCreateChild(root, "buses");
        String busName = busName(tokens);
        Element bus = ServiceClientEditor.childNamed(buses, "bus", busName);
        boolean changed = false;
        if (bus == null) {
            bus = doc.createElementNS(ns, "bus");
            bus.setAttribute("name", busName);
            bus.setAttribute("descriptor", DESCRIPTOR);
            bus.appendChild(doc.createElementNS(ns, "channels"));
            buses.appendChild(bus);
            changed = true;
        }
        Element channels = ServiceClientEditor.directChild(bus, "channels");
        if (ServiceClientEditor.childNamed(channels, "channel", channel(connector)) == null) {
            int id = 0;
            for (Element c : children(channels, "channel")) {
                try {
                    id = Math.max(id, Integer.parseInt(c.getAttribute("id")));
                } catch (NumberFormatException notANumber) {
                    // a hand-written id that is not a number does not take part
                }
            }
            Element c = doc.createElementNS(ns, "channel");
            c.setAttribute("name", channel(connector));
            c.setAttribute("id", String.valueOf(id + 1));
            Element qos = doc.createElementNS(ns, "qos");
            // soft state: re-published every interval, so a lost message costs one interval, never a stale credential
            qos.setTextContent("BestEffort");
            c.appendChild(qos);
            channels.appendChild(c);
            changed = true;
        }
        return changed;
    }

    /** Takes the connector's channel off the bus, and the bus when it has no channel left; true when it changed. */
    static boolean removeChannel(Document doc, Map<String, String> tokens, String connector) {
        Element buses = ServiceClientEditor.directChild(doc.getDocumentElement(), "buses");
        Element bus = buses == null ? null : ServiceClientEditor.childNamed(buses, "bus", busName(tokens));
        Element channels = bus == null ? null : ServiceClientEditor.directChild(bus, "channels");
        Element c = channels == null ? null : ServiceClientEditor.childNamed(channels, "channel", channel(connector));
        boolean changed = false;
        if (c != null) {
            channels.removeChild(c);
            changed = true;
            if (children(channels, "channel").isEmpty()) {
                buses.removeChild(bus);
            }
        }
        return changed;
    }

    /**
     * Lists the connector's channel in {@code service}'s {@code <messaging>}: joined to receive (a user), or only listed
     * to send ({@code join="false"}, the credential service). True when it changed the document.
     */
    static boolean listChannel(Document doc, Map<String, String> tokens, String service, String connector, boolean join) {
        String ns = doc.getDocumentElement().getNamespaceURI();
        String busName = busName(tokens);
        boolean changed = false;
        boolean found = false;
        for (Element messaging : messagingOf(doc, tokens, service)) {
            found = true;
            Element bus = ServiceClientEditor.childNamed(messaging, "bus", busName);
            if (bus == null) {
                bus = doc.createElementNS(ns, "bus");
                bus.setAttribute("name", busName);
                bus.appendChild(doc.createElementNS(ns, "channels"));
                messaging.appendChild(bus);
                changed = true;
            }
            Element channels = ServiceClientEditor.directChild(bus, "channels");
            if (ServiceClientEditor.childNamed(channels, "channel", channel(connector)) == null) {
                Element c = doc.createElementNS(ns, "channel");
                c.setAttribute("name", channel(connector));
                // the schema requires join on a listed channel: true to receive, false to send only
                c.setAttribute("join", join ? "true" : "false");
                channels.appendChild(c);
                changed = true;
            }
        }
        if (!found) {
            throw new IllegalStateException("config.xml has no <app name=\"" + ConnectorSupport.serviceFullName(tokens, service)
                + "-template\"> with a <messaging> block for " + service);
        }
        return changed;
    }

    /** Takes the connector's channel out of {@code service}'s {@code <messaging>}; true when it changed the document. */
    static boolean unlistChannel(Document doc, Map<String, String> tokens, String service, String connector) {
        boolean changed = false;
        for (Element messaging : messagingOf(doc, tokens, service)) {
            Element bus = ServiceClientEditor.childNamed(messaging, "bus", busName(tokens));
            Element channels = bus == null ? null : ServiceClientEditor.directChild(bus, "channels");
            Element c = channels == null ? null : ServiceClientEditor.childNamed(channels, "channel", channel(connector));
            if (c != null) {
                channels.removeChild(c);
                changed = true;
                if (children(channels, "channel").isEmpty()) {
                    messaging.removeChild(bus);
                }
            }
        }
        return changed;
    }

    /** The connectors whose channels {@code service} joins (to receive), in config order. */
    static List<String> joined(Document doc, Map<String, String> tokens, String service) {
        List<String> out = new ArrayList<>();
        for (Element messaging : messagingOf(doc, tokens, service)) {
            Element bus = ServiceClientEditor.childNamed(messaging, "bus", busName(tokens));
            Element channels = bus == null ? null : ServiceClientEditor.directChild(bus, "channels");
            if (channels != null) {
                for (Element c : children(channels, "channel")) {
                    String name = c.getAttribute("name");
                    if (!"false".equals(c.getAttribute("join")) && name.startsWith(CHANNEL_PREFIX)
                        && !out.contains(name.substring(CHANNEL_PREFIX.length()))) {
                        out.add(name.substring(CHANNEL_PREFIX.length()));
                    }
                }
            }
        }
        return out;
    }

    private static List<Element> messagingOf(Document doc, Map<String, String> tokens, String service) {
        String template = ConnectorSupport.serviceFullName(tokens, TokenUtils.toKebabCase(service)) + "-template";
        List<Element> out = new ArrayList<>();
        NodeList apps = doc.getElementsByTagNameNS("*", "app");
        for (int i = 0; i < apps.getLength(); i++) {
            Element app = (Element) apps.item(i);
            Element messaging = template.equals(app.getAttribute("name")) ? ServiceClientEditor.directChild(app, "messaging") : null;
            if (messaging != null) {
                out.add(messaging);
            }
        }
        return out;
    }

    static List<Element> children(Element parent, String localName) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent == null ? null : parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && localName.equals(n.getLocalName() != null ? n.getLocalName() : n.getNodeName())) {
                out.add((Element) n);
            }
        }
        return out;
    }
}
