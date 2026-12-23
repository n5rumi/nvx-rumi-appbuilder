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

import com.neeve.appbuilder.RequestReplyEditor;
import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.model.RequestReplyTargetDef;
import com.neeve.appbuilder.rest.dto.EnableRequestReplyRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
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
import java.util.List;

/**
 * Asynchronous request-reply between services (RUMI-666): prepare a service to send requests to another service
 * without blocking, with Rumi's own request-reply. The counterpart of {@link ServiceClients}, which gives a webservice
 * a blocking client for its HTTP threads.
 */
@Path("/v1/services/{svc}/request-reply-targets")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Request-reply", description = "Prepare a service for asynchronous request-reply with another service")
public class RequestReplyTargets extends AbstractResource {

    @GET
    @Operation(summary = "List the services a service is enabled to send requests to",
               description = "Returns each target: its engine, the bus the requests go out on, the generated class and the "
                           + "operations it offers.")
    public List<RequestReplyTargetDef> list(@QueryParam("app_root") String appRoot,
                                            @PathParam("svc") String service) throws IOException {
        return RequestReplyEditor.listRequestReplyTargets(requireAbsoluteAppRoot(appRoot), service);
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Prepare a service for asynchronous request-reply with another service",
               description = "Writes the requester's bus to the target (requests keyed by the target's engine name, replies "
                           + "filtered to the requester, request-reply metadata), the target's client bus if missing, a class "
                           + "with a method per operation in the target's api.xml, and a handler per reply type plus one for "
                           + "timeouts. The reason says how to send and where replies arrive. Idempotent; supports dry_run.")
    @Parameter(in = ParameterIn.QUERY, name = "detail",
               description = "Return the full result: every key present and paths absolute. "
                           + "By default paths are relative to the app_root you supplied and "
                           + "empty collections are omitted (RUMI-414).")
    public ChangeSet enable(@QueryParam("app_root") String appRoot,
                            @PathParam("svc") String service,
                            @QueryParam("dry_run") @DefaultValue("false") boolean dryRun,
                            EnableRequestReplyRequest req) throws IOException {
        if (req == null || req.getTarget() == null || req.getTarget().isBlank()) {
            throw new IllegalArgumentException("target is required");
        }
        return RequestReplyEditor.enableRequestReplyWith(requireAbsoluteAppRoot(appRoot), service, req.getTarget(), dryRun);
    }

    @DELETE
    @Path("/{target}")
    @Operation(summary = "Undo a service's request-reply with another service",
               description = "Removes the generated class and the requester's bus; the reply handlers stay, as the app's code. "
                           + "Refused while other code uses the class, unless force=true. Supports dry_run.")
    @Parameter(in = ParameterIn.QUERY, name = "detail",
               description = "Return the full result: every key present and paths absolute. "
                           + "By default paths are relative to the app_root you supplied and "
                           + "empty collections are omitted (RUMI-414).")
    public ChangeSet disable(@QueryParam("app_root") String appRoot,
                             @PathParam("svc") String service,
                             @PathParam("target") String target,
                             @QueryParam("force") @DefaultValue("false") boolean force,
                             @QueryParam("dry_run") @DefaultValue("false") boolean dryRun) throws IOException {
        return RequestReplyEditor.disableRequestReplyWith(requireAbsoluteAppRoot(appRoot), service, target, force, dryRun);
    }
}
