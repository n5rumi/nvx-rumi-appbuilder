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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The verdict of compiling an app (RUMI-416): success, or the errors in terms of the model.
 */
public final class CompileResult {
    private final boolean success;
    private final int exitCode;
    private final boolean timedOut;
    private final long durationMillis;
    private final String scope;
    private final List<CompileError> errors;
    private final List<String> outputTail;
    private final Integer undeliveredLines;

    public CompileResult(final boolean success, final int exitCode, final boolean timedOut, final long durationMillis,
                         final String scope, final List<CompileError> errors, final List<String> outputTail) {
        this.success = success;
        this.exitCode = exitCode;
        this.timedOut = timedOut;
        this.durationMillis = durationMillis;
        this.scope = scope;
        this.errors = Collections.unmodifiableList(new ArrayList<CompileError>(errors));
        this.outputTail = Collections.unmodifiableList(new ArrayList<String>(outputTail));
        this.undeliveredLines = null;
    }

    private CompileResult(final CompileResult result, final int undeliveredLines) {
        this.success = result.success;
        this.exitCode = result.exitCode;
        this.timedOut = result.timedOut;
        this.durationMillis = result.durationMillis;
        this.scope = result.scope;
        this.errors = result.errors;
        this.outputTail = result.outputTail;
        this.undeliveredLines = undeliveredLines;
    }

    /** This result, saying how many lines of output a line listener did not receive (RUMI-634). */
    public CompileResult withUndeliveredLines(final int count) {
        return new CompileResult(this, count);
    }

    public boolean isSuccess() {
        return success;
    }

    public int getExitCode() {
        return exitCode;
    }

    public boolean isTimedOut() {
        return timedOut;
    }

    public long getDurationMillis() {
        return durationMillis;
    }

    /** What was compiled: {@code app}, or the service name. */
    public String getScope() {
        return scope;
    }

    /** The structured errors; empty on success. */
    public List<CompileError> getErrors() {
        return errors;
    }

    /**
     * The end of Maven's output, given ONLY when the build failed and no structured error could be read
     * from it, so a failure is never reported with nothing to go on. Empty otherwise.
     */
    public List<String> getOutputTail() {
        return outputTail;
    }

    /**
     * Only for a compile given a line listener (RUMI-634): how many lines of Maven's output the listener did not
     * receive, because it fell too far behind, was stuck, or threw. Zero when it saw every line. Null when there was
     * no listener, so it is absent from the REST service's JSON.
     */
    public Integer getUndeliveredLines() {
        return undeliveredLines;
    }
}
