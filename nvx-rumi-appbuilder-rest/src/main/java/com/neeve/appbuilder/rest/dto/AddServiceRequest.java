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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.neeve.appbuilder.ServiceBuilder;

/**
 * Request body for {@code POST /v1/services}.
 *
 * <p>{@code type} is one of {@code processor}, {@code driver}, {@code connector},
 * {@code webservice}, {@code agent}. The HA/partition fields are consumed by the
 * clusterable types ({@code processor}, {@code webservice}, {@code agent}); the
 * other types ignore them. An agent is state replication with one partition.
 */
public final class AddServiceRequest {
    private final String name;
    private final String type;
    private final String haModel;
    private final boolean clustered;
    private final Integer partitions;
    private final Boolean includeSamples;
    private final String purpose;

    @JsonCreator
    public AddServiceRequest(@JsonProperty("name") String name,
                             @JsonProperty("type") String type,
                             @JsonProperty("haModel") String haModel,
                             @JsonProperty("clustered") boolean clustered,
                             @JsonProperty("partitions") Integer partitions,
                             @JsonProperty("includeSamples") Boolean includeSamples,
                             @JsonProperty("purpose") String purpose) {
        this.name = name;
        this.type = type;
        this.haModel = haModel;
        this.clustered = clustered;
        this.partitions = partitions;
        this.includeSamples = includeSamples;
        this.purpose = purpose;
    }

    public ServiceBuilder.ServiceParams toSdk(String appRoot) throws java.io.IOException {
        ServiceBuilder.ServiceType resolvedType = ServiceBuilder.ServiceType.valueOf(type.toUpperCase());
        ServiceBuilder.ServiceHAModel resolvedHa = null;
        if (resolvedType.isClusterable()) {
            // fromString, not valueOf: it accepts the policy spelling the
            // generated @AppHAPolicy uses ("StateReplication") and the short
            // template name ("sr") as well as the enum constant, and its
            // message lists what is accepted.
            resolvedHa = haModel == null
                ? ServiceBuilder.ServiceHAModel.STATE_REPLICATION
                : ServiceBuilder.ServiceHAModel.fromString(haModel);
        }
        int p = partitions == null ? 1 : partitions;
        return new ServiceBuilder.ServiceParams(appRoot, name, resolvedType, resolvedHa, clustered, p, includeSamples);
    }

    public String getName() { return name; }

    /** RUMI-642: what the service is for, a sentence or two; shown to agents allowed to call it. Optional. */
    public String getPurpose() { return purpose; }
    public String getType() { return type; }
    public String getHaModel() { return haModel; }
    public boolean isClustered() { return clustered; }
    public Integer getPartitions() { return partitions; }

    /**
     * Whether this service's scaffold carries worked example code. Absent means
     * "inherit the mode the app was scaffolded in", which is what keeps a
     * sample-free app sample-free without the caller having to remember.
     */
    public Boolean getIncludeSamples() { return includeSamples; }
}
