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
package com.neeve.appbuilder.model;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * A service enabled for asynchronous request-reply with a target service, by
 * {@link com.neeve.appbuilder.RequestReplyEditor} (RUMI-666). A handler sends with
 * {@code <className>.of(_engine, _messageSender).<operation>(request, timeoutMillis)}, and the
 * reply arrives at the requester's handler for the reply type.
 */
public final class RequestReplyTargetDef {
    private final String requester;
    private final String target;
    private final String targetEngine;
    private final String bus;
    private final String className;
    private final Path javaFile;
    private final List<String> operations;

    public RequestReplyTargetDef(String requester, String target, String targetEngine, String bus, String className,
                                 Path javaFile, List<String> operations) {
        this.requester = Objects.requireNonNull(requester, "requester");
        this.target = Objects.requireNonNull(target, "target");
        this.targetEngine = targetEngine;
        this.bus = bus;
        this.className = Objects.requireNonNull(className, "className");
        this.javaFile = javaFile;
        this.operations = List.copyOf(operations);
    }

    /** The service that sends the requests. */
    public String getRequester() {
        return requester;
    }

    /** The service that answers them. */
    public String getTarget() {
        return target;
    }

    /** The engine that answers, {@code <service>-<partition>}, which keys the requests. */
    public String getTargetEngine() {
        return targetEngine;
    }

    /** The bus the requests go out on, {@code <requester>-to-<target>}, as the Rumi Monitor shows it. */
    public String getBus() {
        return bus;
    }

    /** The fully qualified generated class with a method per operation. */
    public String getClassName() {
        return className;
    }

    /** That class's source file. */
    public Path getJavaFile() {
        return javaFile;
    }

    /** One entry per operation, e.g. {@code lookupOrder(LookupOrderRequest) -> LookupOrderReply}. */
    public List<String> getOperations() {
        return operations;
    }
}
