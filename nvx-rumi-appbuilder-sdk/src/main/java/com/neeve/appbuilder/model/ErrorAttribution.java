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

/**
 * The model element a compile error comes from (RUMI-416).
 *
 * <p>javac reports {@code OrderProcessor.java:84}; only App Builder knows that line came from a field
 * added to the {@code Order} state entity, because it wrote the file. This is that mapping. A caller
 * should fix the MODEL element named here, not the generated file.
 */
public final class ErrorAttribution {
    private final String modelFile;
    private final String kind;
    private final String type;
    private final String field;
    private final String note;

    public ErrorAttribution(final String modelFile, final String kind, final String type, final String field, final String note) {
        this.modelFile = modelFile;
        this.kind = kind;
        this.type = type;
        this.field = field;
        this.note = note;
    }

    /** The model file, relative to the app root, e.g. {@code demo-roe/src/main/models/.../messages.xml}. */
    public String getModelFile() {
        return modelFile;
    }

    /** {@code message}, {@code entity}, {@code collection} or {@code api}. */
    public String getKind() {
        return kind;
    }

    /** The model type's name, e.g. {@code NewOrder}. */
    public String getType() {
        return type;
    }

    /** The field the error traces to, or null when it cannot be told. */
    public String getField() {
        return field;
    }

    /** One sentence saying what to change in the model. */
    public String getNote() {
        return note;
    }

    @Override
    public String toString() {
        return kind + " " + type + (field == null ? "" : "." + field) + " in " + modelFile + ": " + note;
    }
}
