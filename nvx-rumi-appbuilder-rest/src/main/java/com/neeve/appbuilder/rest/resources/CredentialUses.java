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
package com.neeve.appbuilder.rest.resources;

import com.neeve.appbuilder.CredentialUseEditor;
import com.neeve.appbuilder.model.ChangeSet;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** RUMI-644: the connectors whose credentials a service uses, held in memory as the credential service publishes them. */
@Path("/v1/services/{svc}/credentials")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Credentials", description = "The credential service's connectors, and the services that use their credentials")
public class CredentialUses extends AbstractResource {

    @GET
    @Operation(summary = "List the connectors whose credentials a service uses")
    public List<String> list(@QueryParam("app_root") String appRoot, @PathParam("svc") String service) throws IOException {
        Map<String, List<String>> uses = CredentialUseEditor.listCredentialUses(requireAbsoluteAppRoot(appRoot), service);
        return uses.values().stream().findFirst().orElse(List.of());
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Make a service use connectors' credentials",
               description = "Body {\"connectors\": [\"crm\"]}. Joins the service to each connector's channel and writes its"
                           + " in-memory Credentials cache and onCredentialUpdate handler. Idempotent; supports dry_run.")
    @SuppressWarnings("unchecked")
    public ChangeSet use(@QueryParam("app_root") String appRoot,
                         @PathParam("svc") String service,
                         @QueryParam("dry_run") @DefaultValue("false") boolean dryRun,
                         Map<String, Object> body) throws IOException {
        Object connectors = body == null ? null : body.get("connectors");
        if (!(connectors instanceof List)) {
            throw new IllegalArgumentException("connectors is required: a list of connector ids");
        }
        return CredentialUseEditor.useCredentials(requireAbsoluteAppRoot(appRoot), service, (List<String>) connectors, dryRun);
    }

    @DELETE
    @Operation(summary = "Stop a service using connectors' credentials",
               description = "connectors: a comma-separated list. Its cache and handler stay, as its code; what it holds ages out."
                           + " Supports dry_run.")
    public ChangeSet stop(@QueryParam("app_root") String appRoot,
                          @PathParam("svc") String service,
                          @QueryParam("connectors") String connectors,
                          @QueryParam("dry_run") @DefaultValue("false") boolean dryRun) throws IOException {
        if (connectors == null || connectors.isBlank()) {
            throw new IllegalArgumentException("connectors is required: a comma-separated list of connector ids");
        }
        return CredentialUseEditor.stopUsingCredentials(requireAbsoluteAppRoot(appRoot), service,
                                                        Arrays.asList(connectors.split("\\s*,\\s*")), dryRun);
    }
}
