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

import com.neeve.appbuilder.AppCompiler;
import com.neeve.appbuilder.model.CompileResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;

/**
 * Compiles an app and returns a verdict in terms of the model (RUMI-416).
 *
 * <p>The compile is a TRANSIENT process: started, waited for and reaped inside this request (see "The
 * process rule" in CLAUDE.md). A failed compile is a normal 200 response with {@code success: false}
 * and the errors; it is not an HTTP error, because the request did what was asked.
 */
@Path("/v1/compile")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Compile", description = "Compile an app and get a verdict in terms of the model")
public class Compile extends AbstractResource {

    @POST
    @Operation(summary = "Compile the app, or one service",
               description = "Runs the app's Maven test-compile (code generation, main and test code; tests are not run), "
                             + "for the whole app or for one service and what it depends on. Returns success, or the errors "
                             + "as module/file/line/column/message, each attributed where possible to the model element "
                             + "that produced it (model file, message/entity/api, type, field) with a note on what to change.")
    public CompileResult compile(@QueryParam("app_root") String appRoot,
                                 @QueryParam("service") String service,
                                 @QueryParam("timeout_seconds") @DefaultValue("600") long timeoutSeconds)
        throws IOException, InterruptedException {
        if (timeoutSeconds <= 0 || timeoutSeconds > 3600) {
            throw new IllegalArgumentException("timeout_seconds must be between 1 and 3600, was " + timeoutSeconds);
        }
        return AppCompiler.compile(requireAbsoluteAppRoot(appRoot), service, timeoutSeconds * 1000L);
    }
}
