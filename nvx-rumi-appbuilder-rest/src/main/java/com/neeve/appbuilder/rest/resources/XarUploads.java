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

import com.neeve.appbuilder.XarSender;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.util.Map;

/**
 * Sends an app's built XAR to a one-time N5 Cloud upload link (RUMI-711).
 *
 * <p>The link travels in the BODY, never the query string, so it stays out of URLs and access logs; it is a
 * credential. A refusal by N5 Cloud is a 422 whose description gives N5 Cloud's code and message and the next step.
 */
@Path("/v1/xar-uploads")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Deploy", description = "Send a built app to N5 Cloud")
public class XarUploads extends AbstractResource {

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Send the app's built XAR to an N5 Cloud upload link",
               description = "The body is {\"upload_url\": the link N5 Cloud's begin_xar_upload returned, \"xar_path\": "
                             + "optional, the XAR to send}. Without xar_path, sends the one XAR the app's build wrote "
                             + "under its -system module's target. Streams the file over https with its SHA-256, follows "
                             + "no redirect, and returns N5 Cloud's reply unchanged: xar (its digest), system, version, "
                             + "size_bytes. The link is never logged or returned.")
    public Map<String, Object> send(@QueryParam("app_root") String appRoot, Map<String, Object> body)
        throws IOException, InterruptedException {
        if (body == null) {
            throw new IllegalArgumentException("the body is {\"upload_url\": ..., \"xar_path\": optional}");
        }
        Object uploadUrl = body.get("upload_url");
        Object xarPath = body.get("xar_path");
        return new XarSender().send(requireAbsoluteAppRoot(appRoot),
                                    xarPath == null ? null : String.valueOf(xarPath),
                                    uploadUrl == null ? null : String.valueOf(uploadUrl));
    }
}
