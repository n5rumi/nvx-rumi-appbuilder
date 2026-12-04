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
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.Position;
import java.util.Optional;
import com.neeve.appbuilder.model.HandlerDef;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Read-only introspection over a service's {@code Main.java}. Returns the
 * {@code @EventHandler}-annotated methods declared on the service class.
 *
 * <p>An {@code @EventHandler} method is expected to take exactly one
 * parameter — the message type it handles. Methods with a matching
 * annotation but no parameters or multiple parameters are included in
 * the result with {@code messageType = null}; callers can filter if they
 * only want canonical handlers.
 *
 * <p>Annotation matching is by simple name (unqualified). Both
 * {@code @EventHandler} and {@code @EventHandler(...)} are recognized.
 * Fully-qualified annotation references (e.g. {@code @com.foo.EventHandler})
 * are matched too.
 */
public final class HandlerIntrospector {
    private static final String EVENT_HANDLER = "EventHandler";

    private HandlerIntrospector() {}

    /**
     * Return every handler declaration in the service's {@code Main.java},
     * in source order.
     */
    public static List<HandlerDef> listHandlers(Path appRoot, String serviceName) throws IOException {
        return listHandlers(appRoot, serviceName, false);
    }

    /**
     * As {@link #listHandlers(Path, String)}, optionally carrying each
     * handler's body.
     *
     * <p>Bodies are <b>off by default</b> and that is deliberate. A list call
     * answers "what handlers are there?", and returning every body turns a
     * cheap signature listing into a full dump of the service's logic — the
     * exact shape of waste this surface exists to remove. Ask for one handler's
     * body with {@link #getHandler}, or opt in here when you genuinely want
     * them all.
     */
    public static List<HandlerDef> listHandlers(Path appRoot, String serviceName, boolean includeBodies)
            throws IOException {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, serviceName);
        if (!Files.exists(mainJava)) return Collections.emptyList();
        String source;
        CompilationUnit cu;
        try {
            source = new String(Files.readAllBytes(mainJava), java.nio.charset.StandardCharsets.UTF_8);
            cu = StaticJavaParser.parse(source);
        } catch (Exception e) {
            throw new IOException("failed to parse " + mainJava, e);
        }
        return parseHandlers(cu, includeBodies ? source : null);
    }

    /**
     * Return the named handler, or {@code null} if no {@code @EventHandler}
     * method with that name exists in the service's {@code Main.java}.
     */
    public static HandlerDef getHandler(Path appRoot, String serviceName, String methodName) throws IOException {
        // Bodies on: fetching one named handler is the case where the body is
        // the point (RUMI-411), unlike the bulk listing.
        for (HandlerDef h : listHandlers(appRoot, serviceName, true)) {
            if (methodName.equals(h.getMethodName())) return h;
        }
        return null;
    }

    static List<HandlerDef> parseHandlers(CompilationUnit cu) {
        return parseHandlers(cu, null);
    }

    /**
     * @param source the original file text, or {@code null} to skip body
     *        extraction. Bodies are sliced out of this rather than printed
     *        from the AST so they survive a read/write round trip unchanged.
     */
    static List<HandlerDef> parseHandlers(CompilationUnit cu, String source) {
        List<HandlerDef> out = new ArrayList<>();
        cu.findAll(MethodDeclaration.class).forEach(method -> {
            if (!hasEventHandlerAnnotation(method)) return;
            String name = method.getNameAsString();
            String messageType = extractMessageType(method,
                JavaSourceEditor.stateTypeForHandlers(method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null)));
            String returnType = method.getType().asString();
            int startLine = method.getBegin().map(p -> p.line).orElse(-1);
            out.add(new HandlerDef(name, messageType, returnType, startLine,
                                   source == null ? null : extractBody(method, source)));
        });
        return out;
    }

    /**
     * The verbatim text between a handler's braces, or {@code null} for an
     * abstract/interface method that has no body at all.
     */
    static String extractBody(MethodDeclaration method, String source) {
        int[] braces = bodyBraceOffsets(method.getBody().orElse(null), source);
        if (braces == null) return null;
        // begin sits on '{' and end on '}', so the inner text excludes both.
        return source.substring(braces[0] + 1, braces[1]);
    }

    /**
     * Character offset of a JavaParser {@link Position} (1-based line and
     * column) in {@code source}, or -1 if it cannot be resolved.
     *
     * <p>Counts line breaks directly rather than splitting, so it is correct
     * for {@code \n} and {@code \r\n} alike — a split-and-rejoin would
     * silently shift every offset on a CRLF file by one per preceding line.
     */
    static int offsetOf(String source, Position pos) {
        if (pos == null) return -1;
        int line = 1;
        int i = 0;
        while (line < pos.line && i < source.length()) {
            char c = source.charAt(i);
            if (c == '\n') {
                line++;
                i++;
            } else if (c == '\r') {
                // A bare CR is a line terminator to JavaParser's char stream, and
                // CRLF is ONE break, not two. Counting only '\n' put every offset
                // after a lone CR out by a line, and since a CR reaches a Java file
                // most easily inside a block comment, the mismatch landed in the
                // middle of a method rather than anywhere obviously wrong.
                line++;
                i++;
                if (i < source.length() && source.charAt(i) == '\n') i++;
            } else {
                i++;
            }
        }
        if (line != pos.line) return -1;
        int offset = i + (pos.column - 1);
        return offset <= source.length() ? offset : -1;
    }

    /**
     * Offsets of a body's opening and closing brace, or {@code null} if they
     * cannot be trusted.
     *
     * <p>The brace check is the point. Everything else in this feature validates
     * the <em>body</em>; nothing validated the <em>splice point</em>, so a
     * position mismatch did not fail — it wrote a mangled {@code Main.java}.
     * Confirming the characters really are {@code &#123;} and {@code &#125;}
     * turns any future arithmetic slip into a refusal instead of corruption.
     */
    static int[] bodyBraceOffsets(BlockStmt block, String source) {
        if (block == null) return null;
        int open = offsetOf(source, block.getBegin().orElse(null));
        int close = offsetOf(source, block.getEnd().orElse(null));
        if (open < 0 || close < 0 || close <= open || close >= source.length()) return null;
        if (source.charAt(open) != '{' || source.charAt(close) != '}') return null;
        return new int[] { open, close };
    }

    /**
     * Every {@code @EventHandler} method with this name anywhere in the file,
     * including nested and inner classes.
     *
     * <p>Shared by the read and write paths deliberately: they used to disagree
     * — the introspector walked the whole compilation unit while the editor
     * looked only at the primary class — so a handler on a nested class could
     * be read and then silently fail to update, reported as a no-op that reads
     * like success.
     */
    static Optional<MethodDeclaration> findHandler(CompilationUnit cu, String methodName) {
        return cu.findAll(MethodDeclaration.class).stream()
            .filter(m -> methodName.equals(m.getNameAsString()))
            .filter(HandlerIntrospector::hasEventHandlerAnnotation)
            .findFirst();
    }

    static boolean hasEventHandlerAnnotation(MethodDeclaration method) {
        for (AnnotationExpr a : method.getAnnotations()) {
            String name = a.getNameAsString();
            // Handles "EventHandler" and "com.neeve.aep.annotations.EventHandler" alike.
            if (EVENT_HANDLER.equals(name) || name.endsWith("." + EVENT_HANDLER)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Extract the message type from an {@code @EventHandler} method. Rumi
     * dispatches a message to a handler that takes it alone, or, in a
     * state-replication service, followed by the state root (RUMI-533). So:
     * one parameter, its type; two, the first, unless the class's state root is
     * known and the second is not it; anything else, {@code null}. Requiring
     * exactly one parameter, as this did, hid every handler add_handler writes
     * for such a service from the listing and from the remove-message check.
     */
    static String extractMessageType(MethodDeclaration method, String stateType) {
        String type = null;
        final int n = method.getParameters().size();
        final boolean stateShaped = n == 2
            && (stateType == null || simpleName(stateType).equals(simpleName(method.getParameters().get(1).getType().asString())));
        if (n == 1 || stateShaped) {
            Parameter p = method.getParameters().get(0);
            type = p.getType().asString();
        }
        return type;
    }

    /** {@code com.example.state.Repository} and {@code Repository} name the same root. */
    private static String simpleName(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }
}
