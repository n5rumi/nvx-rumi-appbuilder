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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.JsonObject;
import com.neeve.appbuilder.CredentialConnectorEditor;
import com.neeve.appbuilder.model.ChangeSet;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** RUMI-644: the connectors the app's credential service sources credentials for. */
@Path("/v1/credential-connectors")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Credentials", description = "The credential service's connectors, and the services that use their credentials")
public class CredentialConnectors extends AbstractResource {
    private static final ObjectMapper JSON = new ObjectMapper();

    @GET
    @Operation(summary = "List the credential service's connectors",
               description = "Each connector's entry: id, name, kind (rest or mcp), url, auth (type and its settings) and the"
                           + " fields a user enters. No secret is ever in it.")
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> list(@QueryParam("app_root") String appRoot) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonObject entry : CredentialConnectorEditor.listCredentialConnectors(requireAbsoluteAppRoot(appRoot))) {
            out.add(JSON.readValue(entry.toString(), Map.class));
        }
        return out;
    }

    @PUT
    @Path("/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Add or replace a connector of the credential service",
               description = "The body is the connector's entry; its id must match the path. Declares the connector's channel"
                           + " on the credentials bus. Refused, naming the field, when anything is wrong. Supports dry_run.")
    public ChangeSet put(@QueryParam("app_root") String appRoot,
                         @PathParam("id") String id,
                         @QueryParam("dry_run") @DefaultValue("false") boolean dryRun,
                         Map<String, Object> entry) throws IOException {
        if (entry == null) {
            throw new IllegalArgumentException("the body is the connector's entry, a JSON object");
        }
        if (entry.get("id") != null && !id.equals(entry.get("id"))) {
            throw new IllegalArgumentException("the entry's id (" + entry.get("id") + ") differs from the path's (" + id + ")");
        }
        entry.put("id", id);
        return CredentialConnectorEditor.addCredentialConnector(requireAbsoluteAppRoot(appRoot), JSON.writeValueAsString(entry), dryRun);
    }

    @DELETE
    @Path("/{id}")
    @Operation(summary = "Remove a connector of the credential service",
               description = "Refused while a service uses its credentials (stop using them first). Supports dry_run.")
    public ChangeSet remove(@QueryParam("app_root") String appRoot,
                            @PathParam("id") String id,
                            @QueryParam("dry_run") @DefaultValue("false") boolean dryRun) throws IOException {
        return CredentialConnectorEditor.removeCredentialConnector(requireAbsoluteAppRoot(appRoot), id, dryRun);
    }
}
