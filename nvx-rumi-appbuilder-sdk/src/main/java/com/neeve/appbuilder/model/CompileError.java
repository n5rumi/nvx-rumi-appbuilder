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
 * One compile error, structured rather than log text (RUMI-416, AC2).
 */
public final class CompileError {
    private final String module;
    private final String file;
    private final Integer line;
    private final Integer column;
    private final String message;
    private final List<String> details;
    private final boolean generated;
    private final ErrorAttribution attribution;

    public CompileError(final String module, final String file, final Integer line, final Integer column, final String message,
                        final List<String> details, final boolean generated, final ErrorAttribution attribution) {
        this.module = module;
        this.file = file;
        this.line = line;
        this.column = column;
        this.message = message;
        this.details = Collections.unmodifiableList(new ArrayList<String>(details));
        this.generated = generated;
        this.attribution = attribution;
    }

    /** Copy with an attribution added. */
    public CompileError withAttribution(final ErrorAttribution attribution) {
        return new CompileError(module, file, line, column, message, details, generated, attribution);
    }

    /** The Maven module the error is in (its directory name), or null when Maven named none. */
    public String getModule() {
        return module;
    }

    /** The file, relative to the app root, or null for an error with no file (e.g. dependency resolution). */
    public String getFile() {
        return file;
    }

    public Integer getLine() {
        return line;
    }

    public Integer getColumn() {
        return column;
    }

    public String getMessage() {
        return message;
    }

    /** javac's continuation lines, e.g. {@code symbol: method getQty()} and {@code location: ...}. */
    public List<String> getDetails() {
        return details;
    }

    /** True when the file is generated code (never edit it; fix the model element instead). */
    public boolean isGenerated() {
        return generated;
    }

    /** The model element this error comes from, or null when it is not traceable to the model. */
    public ErrorAttribution getAttribution() {
        return attribution;
    }

    @Override
    public String toString() {
        return (file == null ? module : file + ":" + line + ":" + column) + " " + message
               + (attribution == null ? "" : " [" + attribution + "]");
    }
}
