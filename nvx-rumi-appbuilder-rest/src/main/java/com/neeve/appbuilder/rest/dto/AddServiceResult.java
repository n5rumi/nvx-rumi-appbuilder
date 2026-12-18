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
package com.neeve.appbuilder.rest.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * What {@code POST /v1/services} returns (RUMI-594): the new service, its fields at the top level exactly as before,
 * plus {@code otherServicesChanged}, the edits the add made to OTHER services. In an app with an agent every service
 * joins the agents' bus (RUMI-591), so adding the first agent changes every other service; before this, nothing
 * reported it. Absent when no other service changed.
 *
 * <p>Each part is the SDK object, or its compact view ({@link ServiceInfoView}, {@link CompactReceipt}) when the
 * {@code CompactResultFilter} shortens paths, so {@code detail=true} keeps its meaning here too.
 */
public final class AddServiceResult {
    private final Object service;
    private final Object otherServicesChanged;

    public AddServiceResult(Object service, Object otherServicesChanged) {
        this.service = service;
        this.otherServicesChanged = otherServicesChanged;
    }

    @JsonUnwrapped
    public Object getService() { return service; }

    /** A receipt of the other services' files, or null (left out) when none changed. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Object getOtherServicesChanged() { return otherServicesChanged; }
}
