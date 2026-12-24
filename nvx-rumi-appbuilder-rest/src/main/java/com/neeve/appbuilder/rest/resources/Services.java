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

import com.neeve.appbuilder.ServiceBuilder;
import com.neeve.appbuilder.ServiceIntrospector;
import com.neeve.appbuilder.ServiceRemover;
import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.model.ServiceInfo;
import com.neeve.appbuilder.rest.dto.AddServiceRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;

import com.neeve.appbuilder.AgentEditor;
import com.neeve.appbuilder.rest.dto.AddServiceResult;
import com.neeve.appbuilder.rest.dto.UpdateAgentConfigRequest;
import jakarta.ws.rs.PUT;

import java.io.IOException;
import java.util.List;

/**
 * Service-level endpoints: list, get, add, remove, and an agent service's configuration (RUMI-561).
 */
@Path("/v1/services")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Services", description = "Rumi service CRUD (processor, driver, connector, webservice, agent)")
public class Services extends AbstractResource {

    @GET
    @Operation(summary = "List services in an app",
               description = "Returns every service scaffolded under the app, each with its rolled-up handlers, messages, and state entities.")
    public List<ServiceInfo> list(@QueryParam("app_root") String appRoot) throws IOException {
        return ServiceIntrospector.listServices(requireAbsoluteAppRoot(appRoot));
    }

    @GET
    @Path("/{name}")
    @Operation(summary = "Get service detail",
               description = "Returns the full rolled-up view of a single service. 404 if the service isn't scaffolded.")
    @Parameter(in = ParameterIn.QUERY, name = "detail",
               description = "Return the full result: every key present and paths absolute. "
                           + "By default paths are relative to the app_root you supplied and "
                           + "empty collections are omitted (RUMI-414).")
    public ServiceInfo get(@QueryParam("app_root") String appRoot,
                           @PathParam("name") String name) throws IOException {
        ServiceInfo info = ServiceIntrospector.getService(requireAbsoluteAppRoot(appRoot), name);
        if (info == null) throw new NotFoundException("service not found: " + name);
        return info;
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Add a service to an app",
               description = "Scaffolds a new service under the app. Type must be processor, driver, connector, webservice or agent. HA model and partition settings apply to the clusterable types (processor, webservice, agent); an agent is state replication with one partition.")
    @Parameter(in = ParameterIn.QUERY, name = "detail",
               description = "Return the full result: every key present and paths absolute. "
                           + "By default paths are relative to the app_root you supplied and "
                           + "empty collections are omitted (RUMI-414).")
    public AddServiceResult add(@QueryParam("app_root") String appRoot,
                                AddServiceRequest req) throws Exception {
        java.nio.file.Path root = requireAbsoluteAppRoot(appRoot);
        if (req == null) throw new IllegalArgumentException("request body is required");
        if (req.getName() == null || req.getName().isBlank()) {
            throw new IllegalArgumentException("service name is required");
        }
        if (req.getType() == null || req.getType().isBlank()) {
            throw new IllegalArgumentException("service type is required (processor|driver|connector|webservice|agent)");
        }
        ServiceBuilder.ServiceParams params = req.toSdk(root.toString());
        // RUMI-642: refused before anything is written, like every other check of the request
        String purpose = com.neeve.appbuilder.ServicePurposeEditor.check(req.getPurpose());
        ServiceBuilder builder = new ServiceBuilder().createService(params);
        if (!purpose.isEmpty()) {
            com.neeve.appbuilder.ServicePurposeEditor.setPurpose(root, req.getName(), purpose, false);
        }
        ChangeSet others = builder.getOtherServicesChanged();
        // RUMI-594: in an app with an agent, adding the first agent changes every other service: say so.
        ServiceInfo service = ServiceIntrospector.getService(root, req.getName());
        if (service == null) {
            // A write reading back its own result must treat "not found" as a bug (RUMI-520). Wrapped, a null service
            // would serialise as {} with a 200, and the caller would take the failure for success (review of #53).
            throw new IllegalStateException("service '" + req.getName() + "' was created but cannot be read back from " + root);
        }
        // A noop is omitted, unless it names services left out (RUMI-642: partitioned ones, agents from an earlier App
        // Builder): then nothing else changed, and the caller must still learn why (review of #65).
        boolean leftOut = others.getReason() != null && others.getReason().contains("Left out:");
        return new AddServiceResult(service, others.isNoop() && !leftOut ? null : others);
    }

    @GET
    @Path("/{name}/purpose")
    @Operation(summary = "Get a service's purpose",
               description = "What the service is for, a sentence or two (RUMI-642). Agents allowed to call it are shown it, with its "
                           + "api.xml operations and the ROE documentation of their messages. Absent when it has none.")
    public com.neeve.appbuilder.rest.dto.ServicePurpose getPurpose(@QueryParam("app_root") String appRoot,
                                                                     @PathParam("name") String name) throws IOException {
        return new com.neeve.appbuilder.rest.dto.ServicePurpose(
            com.neeve.appbuilder.ServicePurposeEditor.getPurpose(requireAbsoluteAppRoot(appRoot), name));
    }

    @PUT
    @Path("/{name}/purpose")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Set a service's purpose",
               description = "Any service type. At most 500 characters, one paragraph, and never a secret: refused whole otherwise, "
                           + "never stored cut. Empty or null clears it. Supports dry_run.")
    public ChangeSet setPurpose(@QueryParam("app_root") String appRoot,
                                @PathParam("name") String name,
                                @QueryParam("dry_run") @DefaultValue("false") boolean dryRun,
                                com.neeve.appbuilder.rest.dto.ServicePurpose req) throws IOException {
        return com.neeve.appbuilder.ServicePurposeEditor.setPurpose(requireAbsoluteAppRoot(appRoot), name,
            req == null ? null : req.getPurpose(), dryRun);
    }

    @GET
    @Path("/{name}/allowed-engines")
    @Operation(summary = "Get the engines an agent may call",
               description = "Engine name to the messages the agent may send it (RUMI-642). 400 if the service is not an agent.")
    public com.neeve.appbuilder.rest.dto.AllowedEngines getAllowedEngines(@QueryParam("app_root") String appRoot,
                                                                         @PathParam("name") String name) throws IOException {
        java.nio.file.Path root = requireAbsoluteAppRoot(appRoot);
        if (com.neeve.appbuilder.AppIntrospector.resolveServiceType(root, name) != ServiceBuilder.ServiceType.AGENT) {
            throw new IllegalArgumentException("service '" + name + "' is not an agent service");
        }
        return new com.neeve.appbuilder.rest.dto.AllowedEngines(com.neeve.appbuilder.EngineAccessEditor.getAllowedEngines(root, name));
    }

    @PUT
    @Path("/{name}/allowed-engines")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Set the engines an agent may call",
               description = "Exactly these engines and messages (RUMI-642): each engine a service with no agent in it, each message in "
                           + "ROE and taken by the engine (an operation's request, or a handler's message). Enables request-reply with "
                           + "each engine and copies its purpose and api.xml into the agent at every build. An empty map allows none. "
                           + "Supports dry_run.")
    public ChangeSet setAllowedEngines(@QueryParam("app_root") String appRoot,
                                       @PathParam("name") String name,
                                       @QueryParam("dry_run") @DefaultValue("false") boolean dryRun,
                                       com.neeve.appbuilder.rest.dto.AllowedEngines req) throws IOException {
        return com.neeve.appbuilder.EngineAccessEditor.setAllowedEngines(requireAbsoluteAppRoot(appRoot), name,
            req == null || req.getEngines() == null ? java.util.Map.of() : req.getEngines(), dryRun);
    }

    @GET
    @Path("/{name}/connections")
    @Operation(summary = "Get the connectors an agent's turns may use",
               description = "Connector id to what its turns may do with it (RUMI-644): HTTP methods for a REST connector, tools"
                           + " (or *) for an MCP connector. 400 if the service is not an agent.")
    public java.util.Map<String, java.util.List<String>> getAgentConnections(@QueryParam("app_root") String appRoot,
                                                                            @PathParam("name") String name) throws IOException {
        java.nio.file.Path root = requireAbsoluteAppRoot(appRoot);
        if (com.neeve.appbuilder.AppIntrospector.resolveServiceType(root, name) != ServiceBuilder.ServiceType.AGENT) {
            throw new IllegalArgumentException("service '" + name + "' is not an agent service");
        }
        return com.neeve.appbuilder.AgentConnectionsEditor.getAgentConnections(root, name);
    }

    @PUT
    @Path("/{name}/connections")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Set the connectors an agent's turns may use",
               description = "Exactly these connectors of the credential service (RUMI-644), each with what its turns may do: HTTP"
                           + " methods for REST, tools or * for MCP. Each turn gets its user's connections to them. An empty map"
                           + " allows none. Supports dry_run.")
    public ChangeSet setAgentConnections(@QueryParam("app_root") String appRoot,
                                         @PathParam("name") String name,
                                         @QueryParam("dry_run") @DefaultValue("false") boolean dryRun,
                                         java.util.Map<String, java.util.List<String>> req) throws IOException {
        return com.neeve.appbuilder.AgentConnectionsEditor.setAgentConnections(requireAbsoluteAppRoot(appRoot), name,
            req == null ? java.util.Map.of() : req, dryRun);
    }

    @GET
    @Path("/{name}/agent")
    @Operation(summary = "Get an agent service's configuration",
               description = "Its model, max model turns per request, the tools it may use without asking, the purpose it "
                           + "tells its peers, and its system prompt. 400 if the service is not an agent service.")
    public AgentEditor.AgentConfig getAgent(@QueryParam("app_root") String appRoot,
                                            @PathParam("name") String name) throws IOException {
        return AgentEditor.getAgentConfig(requireAbsoluteAppRoot(appRoot), name);
    }

    @PUT
    @Path("/{name}/agent")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Update an agent service's configuration",
               description = "Sets any of model, maxTurns, allowedTools, purpose and systemPrompt; a field left out is left as "
                           + "it is. Every value is checked before anything is written, and an invalid one is refused (400) "
                           + "naming the rule. Supports dry_run.")
    public ChangeSet updateAgent(@QueryParam("app_root") String appRoot,
                                 @PathParam("name") String name,
                                 @QueryParam("dry_run") @DefaultValue("false") boolean dryRun,
                                 UpdateAgentConfigRequest req) throws IOException {
        if (req == null) throw new IllegalArgumentException("request body is required");
        return AgentEditor.updateAgentConfig(requireAbsoluteAppRoot(appRoot), name, req.getModel(), req.getMaxTurns(),
                                             req.getAllowedTools(), req.getPurpose(), req.getSystemPrompt(), dryRun);
    }

    @DELETE
    @Path("/{name}")
    @Operation(summary = "Remove a service from an app",
               description = "Orchestrated reverse of service add: removes the module directory, parent-POM entry, system-POM dep, config fragments, and releases factory IDs. Supports dry_run to preview the full blast radius.")
    @Parameter(in = ParameterIn.QUERY, name = "detail",
               description = "Return the full result: every key present and paths absolute. "
                           + "By default paths are relative to the app_root you supplied and "
                           + "empty collections are omitted (RUMI-414).")
    public ChangeSet remove(@QueryParam("app_root") String appRoot,
                            @PathParam("name") String name,
                            @QueryParam("dry_run") @DefaultValue("false") boolean dryRun) throws IOException {
        return ServiceRemover.removeService(requireAbsoluteAppRoot(appRoot), name, dryRun);
    }
}
