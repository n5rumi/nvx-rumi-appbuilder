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

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.MarkerAnnotationExpr;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.VoidType;
import com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter;
import com.neeve.appbuilder.model.ChangeSet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AST-level editor for a service's {@code Main.java}. Adds and removes
 * {@code @EventHandler} methods, preserving comments and formatting on
 * unchanged regions of the file via JavaParser's
 * {@link LexicalPreservingPrinter}.
 *
 * <p>Both operations are identity-matched on {@code methodName}:
 *
 * <ul>
 *   <li>{@link #addHandler} is idempotent — if a method with the same
 *       name already exists, the call is a no-op.
 *   <li>{@link #removeHandler} is no-op when the named method is absent.
 * </ul>
 *
 * <p>All mutations accept a {@code dryRun} flag. When {@code dryRun} is
 * true, the computed result is returned as a {@link ChangeSet} without
 * writing to disk.
 */
public final class JavaSourceEditor {
    private JavaSourceEditor() {}

    /**
     * Insert a new {@code @EventHandler} method into the service's
     * {@code Main.java}. The method is appended as the last member of
     * the class.
     *
     * @param body method body Java code (without surrounding braces), or
     *        {@code null} for an empty body with a TODO comment.
     */
    public static ChangeSet addHandler(Path appRoot,
                                       String serviceName,
                                       String methodName,
                                       String messageType,
                                       String body,
                                       boolean dryRun) throws IOException {
        return addHandler(appRoot, serviceName, methodName, messageType, body, null, dryRun);
    }

    /**
     * As above, plus {@code imports}: fully qualified types the BODY uses that
     * are not in the app's own models (a {@code java.util} collection, say).
     *
     * <p>Types that ARE in the models need no entry — they are resolved and
     * imported automatically, which is the gap this overload closes. Before
     * it, only the handled message type was imported, so the response message
     * a request handler almost always constructs was left unimported and the
     * generated {@code Main.java} could not compile. {@code add_handler} had no
     * {@code imports} parameter either, unlike {@code add_rest_endpoint}, so
     * there was no way to supply it in the call: the only remedy was to notice
     * and hand-edit a file you did not write, and if you did not notice, the
     * failure surfaced minutes later in a build, pointing at generated code.
     */
    public static ChangeSet addHandler(Path appRoot,
                                       String serviceName,
                                       String methodName,
                                       String messageType,
                                       String body,
                                       List<String> imports,
                                       boolean dryRun) throws IOException {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, serviceName);
        if (!Files.exists(mainJava)) {
            throw new IOException("Main.java not found at " + mainJava);
        }

        CompilationUnit cu = parse(mainJava);
        ClassOrInterfaceDeclaration clazz = primaryClass(cu);
        if (clazz == null) {
            throw new IllegalStateException("no class declaration found in " + mainJava);
        }

        // Idempotency: a method with the same name already exists.
        if (clazz.getMethodsByName(methodName).stream().anyMatch(HandlerIntrospector::hasEventHandlerAnnotation)) {
            return ChangeSet.noop("handler '" + methodName + "' already exists on " + clazz.getNameAsString());
        }

        // Import the message type explicitly. The scaffolded Main.java used to
        // import the message and ROE packages by wildcard, which resolved any
        // handler parameter for free — and made a name defined in both models
        // ambiguous, failing on generated code the author never wrote. The
        // templates now import single types, so the editor has to carry its own
        // import. Unresolvable means the type is not in either model, in which
        // case adding a guessed import would be worse than adding none.
        String fqn = resolveMessageFqn(appRoot, serviceName, messageType);
        if (fqn != null) {
            cu.addImport(fqn);
        }
        // The annotation the method is written with. A bare driver or connector Main has no handler, so nothing
        // imported it and the first handler added there did not compile (found by RUMI-591's gate).
        cu.addImport("com.neeve.aep.annotations.EventHandler");

        // The body's own types. Model types are resolved from the models, so a
        // name is imported only when it genuinely exists there -- never guessed.
        for (String bodyType : modelTypesIn(appRoot, serviceName, body, messageType)) {
            cu.addImport(bodyType);
        }
        for (String explicit : checkImports(imports)) {
            cu.addImport(explicit);
        }

        final String stateType = stateTypeForHandlers(clazz);
        refuseStateFetch(stateType, body);
        // RUMI-715: the printer drops every comment of a method built here (an
        // inserted node is printed without them), so the generated guidance and
        // the caller's own comments were lost. The method is built around a
        // placeholder statement, and the caller's body text, which has been
        // parsed, replaces it verbatim after printing, comments and all.
        final String placeholder = "__rumiHandlerBody" + UUID.randomUUID().toString().replace("-", "");
        final String bodyText = body == null || body.isBlank() ? "// TODO: implement handler" : body;
        final boolean parses = parsesAsBlock(bodyText);
        MethodDeclaration method = buildHandlerMethod(methodName, messageType, stateType, parses ? placeholder : null, body);
        clazz.addMember(method);
        // LexicalPreservingPrinter setup happens in parse() before any
        // modification. Calling setup() again after adding a programmatically-
        // constructed node would fail with "Range not present" because the
        // new node has no source range.

        String rendered = LexicalPreservingPrinter.print(cu);
        if (parses) {
            rendered = spliceBody(rendered, placeholder, bodyText);
        }
        ChangeSet.Builder cs = ChangeSet.builder().addModified(mainJava);
        if (dryRun) {
            return cs.applied(false).build();
        }
        Files.write(mainJava, rendered.getBytes(StandardCharsets.UTF_8));
        return cs.applied(true).build();
    }

    /**
     * Replace the body of an existing {@code @EventHandler} method in the
     * service's {@code Main.java}, leaving its signature, annotations and the
     * rest of the file untouched (RUMI-411).
     *
     * <p>Splices the new text between the existing braces in the raw source
     * rather than replacing the AST node. Re-rendering the method would
     * reformat hand-written code around it, and this call exists precisely so
     * that changing behaviour does not force the caller out to a file edit.
     * Read a body with {@code HandlerIntrospector.getHandler(...).getBody()}
     * and hand it straight back here and the file is byte-identical.
     *
     * <p>Idempotent: an unchanged body is a noop rather than a rewrite, so a
     * caller that re-applies its whole model does not dirty every file.
     *
     * @param body method body Java code, without surrounding braces.
     * @throws IllegalArgumentException if {@code body} does not parse. Unlike
     *         {@link #addHandler} — which degrades a bad body to a comment
     *         because there was nothing there to lose — this call is replacing
     *         code that presumably worked, so it fails rather than damaging it.
     */
    public static ChangeSet updateHandler(Path appRoot,
                                          String serviceName,
                                          String methodName,
                                          String body,
                                          boolean dryRun) throws IOException {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, serviceName);
        if (!Files.exists(mainJava)) {
            throw new IOException("Main.java not found at " + mainJava);
        }
        String newBody = body == null ? "" : body;

        // Validate before touching anything on disk.
        try {
            StaticJavaParser.parseBlock("{" + newBody + "\n}");
        } catch (Exception e) {
            throw new IllegalArgumentException(
                "handler body does not parse, so '" + methodName + "' was left unchanged: " + e.getMessage(), e);
        }

        String source = new String(Files.readAllBytes(mainJava), StandardCharsets.UTF_8);
        CompilationUnit cu;
        try {
            cu = StaticJavaParser.parse(source);
        } catch (Exception e) {
            throw new IOException("failed to parse " + mainJava, e);
        }
        // Search the whole compilation unit, matching the read path: looking only
        // at the primary class meant a handler on a nested class could be read
        // and then silently fail to update, reported as a no-op.
        Optional<MethodDeclaration> target = HandlerIntrospector.findHandler(cu, methodName);
        if (target.isEmpty()) {
            return ChangeSet.noop("no handler named '" + methodName + "' found in " + mainJava.getFileName());
        }

        // A handler that receives its state (it declares 'repository') gets the
        // same refusal add_handler applies: add_handler(body=None) followed by
        // update_handler is the common path, and must not be the way round it.
        target.get().getParameters().stream()
            .filter(p -> "repository".equals(p.getNameAsString()))
            .findFirst()
            .ifPresent(p -> refuseStateFetch(p.getType().asString(), newBody));

        BlockStmt block = target.get().getBody().orElse(null);
        if (block == null) {
            throw new IllegalStateException("handler '" + methodName + "' has no body to replace");
        }
        int[] braces = HandlerIntrospector.bodyBraceOffsets(block, source);
        if (braces == null) {
            throw new IllegalStateException(
                "could not locate the body of '" + methodName + "' in " + mainJava
                + " — refusing to edit rather than risk writing at the wrong offset");
        }
        int open = braces[0];
        int close = braces[1];

        if (newBody.equals(source.substring(open + 1, close))) {
            return ChangeSet.noop("handler '" + methodName + "' already has this body");
        }

        // A body whose last line is a line comment would comment out the method's closing brace: it goes on a line of
        // its own, indented as the line it was on (review of #79). Otherwise the text is spliced as given.
        String closing = source.substring(close);
        if (!parsesAs("{" + newBody + "}")) {
            int lineStart = source.lastIndexOf('\n', close) + 1;
            String before = source.substring(lineStart, close);
            closing = "\n" + before.substring(0, before.length() - before.stripLeading().length()) + closing;
        }
        String rendered = source.substring(0, open + 1) + newBody + closing;
        ChangeSet.Builder cs = ChangeSet.builder().addModified(mainJava);
        if (dryRun) {
            return cs.applied(false).build();
        }
        Files.write(mainJava, rendered.getBytes(StandardCharsets.UTF_8));
        return cs.applied(true).build();
    }

    /**
     * Remove the named method from the service's {@code Main.java}. If the
     * method doesn't exist, returns a noop ChangeSet.
     */
    public static ChangeSet removeHandler(Path appRoot,
                                          String serviceName,
                                          String methodName,
                                          boolean dryRun) throws IOException {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, serviceName);
        if (!Files.exists(mainJava)) {
            throw new IOException("Main.java not found at " + mainJava);
        }

        CompilationUnit cu = parse(mainJava);
        ClassOrInterfaceDeclaration clazz = primaryClass(cu);
        if (clazz == null) {
            throw new IllegalStateException("no class declaration found in " + mainJava);
        }

        // Same whole-unit search as the update path, for the same reason.
        Optional<MethodDeclaration> target = HandlerIntrospector.findHandler(cu, methodName);

        if (target.isEmpty()) {
            return ChangeSet.noop("no handler named '" + methodName + "' found on " + clazz.getNameAsString());
        }

        target.get().remove();

        String rendered = LexicalPreservingPrinter.print(cu);
        ChangeSet.Builder cs = ChangeSet.builder().addModified(mainJava);
        if (dryRun) {
            return cs.applied(false).build();
        }
        Files.write(mainJava, rendered.getBytes(StandardCharsets.UTF_8));
        return cs.applied(true).build();
    }

    // --- internal -----------------------------------------------------

    private static CompilationUnit parse(Path mainJava) throws IOException {
        try {
            String source = new String(Files.readAllBytes(mainJava), StandardCharsets.UTF_8);
            CompilationUnit cu = StaticJavaParser.parse(source);
            LexicalPreservingPrinter.setup(cu);
            return cu;
        } catch (Exception e) {
            throw new IOException("failed to parse " + mainJava, e);
        }
    }

    private static ClassOrInterfaceDeclaration primaryClass(CompilationUnit cu) {
        for (var type : cu.getTypes()) {
            if (type instanceof ClassOrInterfaceDeclaration) {
                return (ClassOrInterfaceDeclaration) type;
            }
        }
        return null;
    }

    /**
     * Fully-qualify a handler's message type by finding which model declares
     * it — the service's own message model, or the app's shared ROE model.
     *
     * <p>The namespace is read from the model's own {@code namespace}
     * attribute rather than assembled from the app's package tokens, so this
     * stays correct for a hand-arranged app whose packages do not follow the
     * scaffolding convention.
     *
     * @return the fully-qualified name, {@code messageType} unchanged if it is
     *         already qualified, or null if no model declares it.
     */
    /**
     * Fully qualified names for every type the body names that the app's own
     * models declare, excluding {@code handledType} (already imported).
     * A name that does not resolve is simply skipped — this adds imports for
     * types known to exist, and never invents one.
     */
    private static List<String> modelTypesIn(Path appRoot, String serviceName,
                                             String body, String handledType) {
        Set<String> fqns = new LinkedHashSet<>();
        if (body != null && !body.trim().isEmpty()) {
            String handled = handledType == null ? "" : handledType.trim();
            Set<String> seen = new LinkedHashSet<>();
            Matcher m = CANDIDATE_TYPE.matcher(body);
            while (m.find()) {
                String candidate = m.group();
                if (!candidate.equals(handled) && seen.add(candidate)) {
                    String resolved = resolveMessageFqn(appRoot, serviceName, candidate);
                    if (resolved != null) {
                        fqns.add(resolved);
                    }
                }
            }
        }
        return new ArrayList<>(fqns);
    }

    /** Validate and normalise caller-supplied imports, as RestEndpointEditor does. */
    private static List<String> checkImports(List<String> imports) {
        List<String> out = new ArrayList<>();
        if (imports != null) {
            for (String i : imports) {
                String t = i == null ? "" : i.trim()
                        .replaceFirst("^import\\s+", "").replaceFirst(";$", "").trim();
                if (!IMPORT_FORM.matcher(t).matches()) {
                    throw new IllegalArgumentException("not an import: '" + i + "'");
                }
                out.add(t);
            }
        }
        return out;
    }

    /** A bare, capitalised Java identifier — a candidate simple type name. */
    private static final Pattern CANDIDATE_TYPE =
        Pattern.compile("\\b[A-Z][A-Za-z0-9_]*\\b");

    /** {@code pkg.Type} or {@code pkg.*}. */
    private static final Pattern IMPORT_FORM =
        Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*(\\.\\*)?");

    static String resolveMessageFqn(Path appRoot, String serviceName, String messageType) {
        if (messageType == null || messageType.trim().isEmpty()) {
            return null;
        }
        String type = messageType.trim();
        if (type.contains(".")) {
            return type; // already qualified; import it as given
        }
        try {
            String ns = namespaceDeclaring(AppIntrospector.resolveMessagesXmlFile(appRoot, serviceName), type);
            if (ns == null) {
                ns = namespaceDeclaring(AppIntrospector.resolveRoeMessagesXmlFile(appRoot), type);
            }
            return ns == null ? null : ns + "." + type;
        } catch (Exception e) {
            return null; // no model to read; leave the import alone
        }
    }

    /** The model's namespace if it declares {@code messageName}, else null. */
    private static String namespaceDeclaring(Path modelFile, String messageName) {
        if (modelFile == null || !Files.exists(modelFile)) {
            return null;
        }
        try {
            org.w3c.dom.Document doc = XmlDomUtils.parseXmlDocument(modelFile);
            for (com.neeve.appbuilder.model.MessageDef m : MessageIntrospector.parseMessages(doc)) {
                if (messageName.equals(m.getName())) {
                    org.w3c.dom.Element root = doc.getDocumentElement();
                    String ns = root == null ? null : root.getAttribute("namespace");
                    return ns == null || ns.trim().isEmpty() ? null : ns.trim();
                }
            }
        } catch (Exception ignored) {
            // unreadable model: treat as "does not declare it"
        }
        return null;
    }

    /**
     * RUMI-533: the state root a handler on this class should receive as its
     * second parameter, or {@code null} for a one-parameter handler.
     *
     * <p>Rumi passes a state-replication service's state to a handler as an
     * optional second parameter, typed as the root its state factory creates.
     * That is the form we generate: the alternative,
     * {@code _engine.<Repository>getApplicationState(message)} inside the body,
     * works but is not how a Rumi handler is meant to read state, and an agent
     * using {@code add_handler} then {@code update_handler} had no way to reach
     * the right form because the signature is fixed at add time.
     *
     * <p>Both conditions are read off the class, never assumed from the service
     * type: an {@code @AppHAPolicy} naming {@code StateReplication}, and a
     * {@code createState} method whose return type is the root. A class with
     * either missing (a driver, a connector, a hand-written class, an
     * event-sourced service) gets the one-parameter form.
     */
    static String stateTypeForHandlers(ClassOrInterfaceDeclaration clazz) {
        String stateType = null;
        if (clazz != null && isStateReplicated(clazz)) {
            // createState only from the factory the @AppStateFactoryAccessor
            // method returns, never from an unrelated nested class.
            stateType = clazz.getMethods().stream()
                .filter(m -> m.getAnnotations().stream().anyMatch(a -> a.getNameAsString().endsWith("AppStateFactoryAccessor")))
                .flatMap(m -> m.findAll(MethodDeclaration.class, c -> "createState".equals(c.getNameAsString())).stream())
                .map(c -> c.getType().asString())
                .filter(t -> !"Object".equals(t) && !t.contains("<"))
                .findFirst()
                .orElse(null);
        }
        return stateType;
    }

    /** The {@code @AppHAPolicy} value, read as an expression, names {@code StateReplication}. */
    private static boolean isStateReplicated(ClassOrInterfaceDeclaration clazz) {
        return "StateReplication".equals(haPolicyOf(clazz));
    }

    /**
     * The policy a class's {@code @AppHAPolicy} names ({@code StateReplication}, {@code EventSourcing}), read as an
     * expression, or null when the class carries no such annotation (a driver, a connector) or names no policy.
     */
    static String haPolicyOf(ClassOrInterfaceDeclaration clazz) {
        return clazz.getAnnotations().stream()
            .filter(a -> a.getNameAsString().endsWith("AppHAPolicy"))
            .map(JavaSourceEditor::annotationValue)
            .filter(v -> v != null)
            .map(JavaSourceEditor::lastNameOf)
            .filter(v -> v != null)
            .findFirst()
            .orElse(null);
    }

    /** The annotation text a file that does not parse is read with: {@code @AppHAPolicy(value = AepEngine.HAPolicy.X)}. */
    private static final java.util.regex.Pattern HA_POLICY_TEXT = java.util.regex.Pattern.compile(
        "@(?:[\\w.]+\\.)?AppHAPolicy\\s*\\(\\s*(?:value\\s*=\\s*)?(?:[\\w.]+\\.)?(\\w+)\\s*\\)");

    /**
     * The HA policy a service's {@code Main.java} declares (see {@link #haPolicyOf(ClassOrInterfaceDeclaration)}), or
     * null when it declares none or the file does not exist. A file that does not parse (a developer mid-edit) is read
     * as text instead, so a service with a syntax error is not taken for a different type of service.
     */
    static String haPolicyOf(Path mainJava) throws IOException {
        String policy = null;
        if (Files.exists(mainJava)) {
            final String source = new String(Files.readAllBytes(mainJava), StandardCharsets.UTF_8);
            ClassOrInterfaceDeclaration clazz = null;
            boolean parsed = false;
            try {
                clazz = primaryClass(StaticJavaParser.parse(source));
                parsed = true;
            } catch (Exception unparseable) {
                parsed = false;
            }
            if (parsed) {
                policy = clazz == null ? null : haPolicyOf(clazz);
            } else {
                final java.util.regex.Matcher m = HA_POLICY_TEXT.matcher(source);
                policy = m.find() ? m.group(1) : null;
            }
        }
        return policy;
    }

    private static Expression annotationValue(AnnotationExpr a) {
        Expression value = null;
        if (a.isSingleMemberAnnotationExpr()) {
            value = a.asSingleMemberAnnotationExpr().getMemberValue();
        } else if (a.isNormalAnnotationExpr()) {
            value = a.asNormalAnnotationExpr().getPairs().stream()
                .filter(pair -> "value".equals(pair.getNameAsString()))
                .map(MemberValuePair::getValue)
                .findFirst()
                .orElse(null);
        }
        return value;
    }

    private static String lastNameOf(Expression e) {
        String name = null;
        if (e.isFieldAccessExpr()) {
            name = e.asFieldAccessExpr().getNameAsString();
        } else if (e.isNameExpr()) {
            name = e.asNameExpr().getNameAsString();
        }
        return name;
    }

    /**
     * A handler that receives its state must not also fetch or declare it.
     * Bodies in the old style ({@code final Repository repository =
     * _engine.<Repository>getApplicationState(message);}) are in agents'
     * memories and older docs; written into a handler that already takes
     * {@code repository}, they fail javac on a duplicate variable, and in a
     * processor scaffolded since RUMI-533 on a missing {@code _engine} too.
     * Refuse up front, naming the fix, rather than minutes later in a build.
     */
    private static void refuseStateFetch(String stateType, String body) {
        if (stateType != null && body != null) {
            boolean fetches = false;
            try {
                final BlockStmt parsed = StaticJavaParser.parseBlock("{" + body + "\n}");
                fetches = parsed.findAll(VariableDeclarator.class).stream()
                              .anyMatch(v -> "repository".equals(v.getNameAsString()))
                          || parsed.findAll(MethodCallExpr.class).stream()
                              .anyMatch(c -> "getApplicationState".equals(c.getNameAsString()));
            } catch (Exception unparsable) {
                // An unparsable body is reported by the caller's own parse step;
                // only a real declaration or call is refused here, never a comment.
            }
            if (fetches) {
                throw new IllegalArgumentException(
                    "this handler receives the service state as its 'repository' parameter (" + stateType
                    + " repository); use it directly. Remove the line that declares 'repository' or calls "
                    + "getApplicationState from the body.");
            }
        }
    }

    private static boolean parsesAsBlock(final String body) {
        return parsesAs("{" + body + "\n}");
    }

    private static boolean parsesAs(final String block) {
        boolean parses = true;
        try {
            StaticJavaParser.parseBlock(block);
        } catch (Exception e) {
            parses = false;
        }
        return parses;
    }

    /**
     * Replaces the line holding the placeholder statement with the body, each line indented as the placeholder was.
     * The body is the caller's own text, already parsed, so it is written as given (RUMI-715).
     */
    static String spliceBody(final String rendered, final String placeholder, final String body) {
        final int at = rendered.indexOf(placeholder + "();");
        if (at < 0 || rendered.indexOf(placeholder, at + 1) >= 0) {
            throw new IllegalStateException("could not place the handler body: the placeholder was not printed exactly once");
        }
        final int lineStart = rendered.lastIndexOf('\n', at) + 1;
        final int lineEnd = rendered.indexOf('\n', at);
        final String prefix = rendered.substring(lineStart, at);
        // Normally the placeholder is alone on its line. If the printer ever puts code before it (a one-line method),
        // that code stays where it is and the body goes on lines of its own under it (review of #79).
        final boolean alone = prefix.isBlank();
        final String lineIndent = prefix.substring(0, prefix.length() - prefix.stripLeading().length());
        final String indent = alone ? prefix : lineIndent + "    ";
        final StringBuilder text = new StringBuilder(alone ? "" : prefix.stripTrailing() + "\n");
        boolean first = true;
        for (String line : body.strip().split("\\R", -1)) {
            if (!first) {
                text.append('\n');
            }
            if (!line.isBlank()) {
                text.append(indent).append(line);
            }
            first = false;
        }
        final int after = at + placeholder.length() + "();".length();
        final String rest = alone ? (lineEnd < 0 ? "" : rendered.substring(lineEnd))
                                  : "\n" + lineIndent + rendered.substring(after).stripLeading();
        return rendered.substring(0, lineStart) + text + rest;
    }

    /**
     * The handler method. With a {@code placeholder} its body is that one call, which {@link #spliceBody} replaces
     * with the body text after printing; without one (a body that does not parse) it is the old fallback comment.
     */
    private static MethodDeclaration buildHandlerMethod(String methodName, String messageType, String stateType,
                                                        String placeholder, String body) {
        MethodDeclaration method = new MethodDeclaration();
        method.setName(methodName);
        method.setType(new VoidType());
        method.addModifier(Modifier.Keyword.FINAL);
        method.addModifier(Modifier.Keyword.PUBLIC);
        method.addAnnotation(new MarkerAnnotationExpr(new Name("EventHandler")));

        Parameter p = new Parameter();
        p.setName("message");
        p.setType(new ClassOrInterfaceType(null, messageType));
        p.addModifier(Modifier.Keyword.FINAL);
        NodeList<Parameter> params = new NodeList<>();
        params.add(p);
        if (stateType != null) {
            Parameter state = new Parameter();
            state.setName("repository");
            state.setType(new ClassOrInterfaceType(null, stateType));
            state.addModifier(Modifier.Keyword.FINAL);
            params.add(state);
        }
        method.setParameters(params);

        BlockStmt blockStmt = new BlockStmt();
        if (placeholder != null) {
            blockStmt.addStatement(placeholder + "();");
        }
        else if (body != null && !body.isBlank()) {
            // Parse as a block to catch syntax errors early; if that fails, fall back to raw text.
            try {
                BlockStmt parsed = StaticJavaParser.parseBlock("{" + body + "\n}");
                blockStmt = parsed;
            } catch (Exception e) {
                blockStmt.addStatement("// invalid body provided; left empty for hand-editing: " + e.getMessage());
            }
        } else {
            blockStmt.addOrphanComment(
                new com.github.javaparser.ast.comments.LineComment(" TODO: implement handler"));
        }
        method.setBody(blockStmt);
        return method;
    }
}
