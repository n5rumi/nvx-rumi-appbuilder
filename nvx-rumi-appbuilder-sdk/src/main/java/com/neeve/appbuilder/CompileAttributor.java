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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import com.neeve.appbuilder.model.CompileError;
import com.neeve.appbuilder.model.ErrorAttribution;

/**
 * Attributes compile errors to the model element that produced them (RUMI-416, AC4).
 *
 * <p>Only App Builder can do this: it wrote the generated code, so it knows which model type a generated
 * class comes from. Three cases, each seen on a real generated app:
 * <ol>
 * <li><b>An error inside generated code</b> ({@code target/generated-sources/rumi/adm/<pkg>/<Type>.java}):
 *     the type is the model element with that namespace and name. A generated accessor named in the message
 *     ({@code clearCreated()}) names the field ({@code created}).</li>
 * <li><b>Hand-written code using a model type</b>: javac's {@code location: ... of type <fqn>} names the
 *     type; a missing getter ({@code symbol: method getQty()}) names the field, which may no longer exist.</li>
 * <li><b>The code generator rejecting a model</b>: the error is already in the model file; its message
 *     names the field and type ({@code for field 'qty' defined in message 'NewOrder'}).</li>
 * </ol>
 * An error that traces to no model element is left unattributed: never guessed.
 */
public final class CompileAttributor {
    private static final String ADM = "/target/generated-sources/rumi/adm/";
    private static final String ASM = "/target/generated-sources/rumi/asm/";
    private static final Pattern ACCESSOR = Pattern.compile("\\b(?:get|set|has|clear|is|lazyGet)([A-Z][A-Za-z0-9_]*)\\s*\\(");
    private static final Pattern LOCATION_TYPE = Pattern.compile("^location:\\s*(?:.*\\bof type|class|interface)\\s+([A-Za-z_][\\w.$]*)");
    private static final Pattern SYMBOL_METHOD = Pattern.compile("^symbol:\\s*method\\s+(?:get|set|has|clear|is)([A-Z][A-Za-z0-9_]*)\\s*\\(");
    private static final Pattern GENERATOR = Pattern.compile("field '([^']+)' defined in (message|entity) '([^']+)'");

    /** Directories that never hold an app's models, skipped when indexing. */
    private static final Set<String> SKIPPED_DIRECTORIES = new java.util.HashSet<String>(
        java.util.Arrays.asList("target", ".git", "node_modules", ".idea", ".mvn"));

    private CompileAttributor() {
    }

    /** A model type found in the app's models. */
    static final class ModelType {
        final String modelFile;
        final String kind;
        final String name;
        final Set<String> fields;

        ModelType(final String modelFile, final String kind, final String name, final Set<String> fields) {
            this.modelFile = modelFile;
            this.kind = kind;
            this.name = name;
            this.fields = fields;
        }
    }

    /** Returns the errors, each with its attribution added where one can be made. */
    public static List<CompileError> attribute(final Path appRoot, final List<CompileError> errors) throws IOException {
        final Map<String, ModelType> types = new LinkedHashMap<String, ModelType>();
        final Map<String, String> apiFilesByNamespace = new LinkedHashMap<String, String>();
        index(appRoot, types, apiFilesByNamespace);
        final List<CompileError> result = new ArrayList<CompileError>();
        for (CompileError error : errors) {
            final ErrorAttribution attribution = attributeOne(error, types, apiFilesByNamespace);
            result.add(attribution == null ? error : error.withAttribution(attribution));
        }
        return result;
    }

    static ErrorAttribution attributeOne(final CompileError error, final Map<String, ModelType> types, final Map<String, String> apis) {
        ErrorAttribution result = null;
        final String file = error.getFile() == null ? "" : "/" + error.getFile().replace('\\', '/');
        if (file.contains(ADM) && file.endsWith(".java")) {
            final ModelType type = types.get(classNameOf(file, ADM));
            if (type != null) {
                final String field = fieldNamedIn(error.getMessage(), type);
                result = new ErrorAttribution(type.modelFile, type.kind, type.name, field,
                    "This error is in code generated from " + type.kind + " '" + type.name + "'"
                    + (field == null ? "" : " (field '" + field + "')")
                    + ". Do not edit the generated file: change the " + type.kind + " in the model.");
            }
        }
        else if (file.contains(ASM) && file.endsWith(".java")) {
            final String fqn = classNameOf(file, ASM);
            final String api = apis.get(fqn.substring(0, Math.max(0, fqn.lastIndexOf('.'))));
            if (api != null) {
                result = new ErrorAttribution(api, "api", fqn.substring(fqn.lastIndexOf('.') + 1), null,
                    "This error is in code generated from the service's api.xml. Do not edit the generated file: "
                    + "change the operation in api.xml, or the messages it names.");
            }
        }
        else if (file.endsWith(".xml")) {
            final Matcher m = GENERATOR.matcher(error.getMessage());
            if (m.find()) {
                result = new ErrorAttribution(error.getFile(), m.group(2), m.group(3), m.group(1),
                    "The code generator rejected " + m.group(2) + " '" + m.group(3) + "', field '" + m.group(1) + "'. Fix it in this model file.");
            }
        }
        else {
            result = fromHandWrittenCode(error, types);
        }
        return result;
    }

    /** Hand-written code: javac's "location: ... of type <fqn>" names a model type. */
    private static ErrorAttribution fromHandWrittenCode(final CompileError error, final Map<String, ModelType> types) {
        ErrorAttribution result = null;
        ModelType type = null;
        String field = null;
        for (String detail : error.getDetails()) {
            final Matcher location = LOCATION_TYPE.matcher(detail);
            final Matcher symbol = SYMBOL_METHOD.matcher(detail);
            if (location.find() && type == null) {
                type = types.get(location.group(1).replace('$', '.'));
            }
            if (symbol.find()) {
                field = decapitalize(symbol.group(1));
            }
        }
        if (type != null) {
            String note;
            if (field != null && !type.fields.contains(field)) {
                note = type.kind + " '" + type.name + "' has no field '" + field + "'"
                       + (type.fields.isEmpty() ? "." : "; its fields are: " + String.join(", ", type.fields) + ".")
                       + " Either add the field to the model or change this code to use one that exists.";
            }
            else {
                note = "This code uses " + type.kind + " '" + type.name + "'" + (field == null ? "" : " (field '" + field + "')")
                       + "; check it against the model.";
            }
            result = new ErrorAttribution(type.modelFile, type.kind, type.name, field, note);
        }
        return result;
    }

    /** A generated accessor in the message (clearCreated()) names the field (created), if the type has it. */
    private static String fieldNamedIn(final String message, final ModelType type) {
        String field = null;
        final Matcher m = ACCESSOR.matcher(message);
        while (field == null && m.find()) {
            final String candidate = decapitalize(m.group(1));
            if (type.fields.contains(candidate)) {
                field = candidate;
            }
        }
        return field;
    }

    private static String classNameOf(final String file, final String marker) {
        final String relative = file.substring(file.indexOf(marker) + marker.length(), file.length() - ".java".length());
        return relative.replace('/', '.');
    }

    private static String decapitalize(final String name) {
        return name.isEmpty() ? name : name.substring(0, 1).toLowerCase(Locale.ROOT) + name.substring(1);
    }

    /** Indexes every model under src/main/models: ADML types by fully-qualified name, api.xml by namespace. */
    static void index(final Path appRoot, final Map<String, ModelType> types, final Map<String, String> apis) throws IOException {
        final Path root = MavenOutputParser.canonical(appRoot); // relative model paths must match the parser's
        final List<Path> models = new ArrayList<Path>();
        // Walk only what can hold models: skip build output and tool directories, and never let one unreadable
        // directory discard the verdict (a failed compile always reaches here). Paths are tested RELATIVE to the
        // app, so an app that itself lives under some .../target/... is still indexed.
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override
            public java.nio.file.FileVisitResult preVisitDirectory(final Path dir, final java.nio.file.attribute.BasicFileAttributes attrs) {
                final String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                final boolean skip = !dir.equals(root) && SKIPPED_DIRECTORIES.contains(name);
                return skip ? java.nio.file.FileVisitResult.SKIP_SUBTREE : java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFile(final Path file, final java.nio.file.attribute.BasicFileAttributes attrs) {
                final String relative = root.relativize(file).toString().replace('\\', '/');
                if (relative.endsWith(".xml") && relative.contains("src/main/models/")) {
                    models.add(file);
                }
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFileFailed(final Path file, final IOException unreadable) {
                return java.nio.file.FileVisitResult.CONTINUE; // not indexed; its errors stay unattributed
            }
        });
        for (Path model : models) {
            final String relative = root.relativize(model).toString();
            Document doc = null;
            try {
                doc = XmlDomUtils.parseXmlDocument(model);
            }
            catch (Exception unreadable) {
                doc = null; // a model that does not parse cannot be indexed; its errors stay unattributed
            }
            if (doc != null) {
                final Element top = doc.getDocumentElement();
                final String namespace = top.getAttribute("namespace");
                final String schema = top.getNamespaceURI() == null ? "" : top.getNamespaceURI();
                if (schema.endsWith("x-asml")) {
                    apis.put(namespace, relative);
                }
                else {
                    addTypes(top, namespace, relative, "message", types);
                    addTypes(top, namespace, relative, "entity", types);
                    addTypes(top, namespace, relative, "collection", types);
                }
            }
        }
    }

    private static void addTypes(final Element top, final String namespace, final String modelFile, final String kind,
                                 final Map<String, ModelType> types) {
        final NodeList nodes = top.getElementsByTagNameNS("*", kind);
        for (int i = 0; i < nodes.getLength(); i++) {
            final Element element = (Element)nodes.item(i);
            final String name = element.getAttribute("name");
            if (!name.isEmpty()) {
                final Set<String> fields = new LinkedHashSet<String>();
                final NodeList children = element.getChildNodes();
                for (int j = 0; j < children.getLength(); j++) {
                    final Node child = children.item(j);
                    if (child instanceof Element && "field".equals(child.getLocalName() != null ? child.getLocalName() : child.getNodeName())) {
                        fields.add(((Element)child).getAttribute("name"));
                    }
                }
                types.put(namespace + "." + name, new ModelType(modelFile, kind, name, fields));
            }
        }
    }
}
