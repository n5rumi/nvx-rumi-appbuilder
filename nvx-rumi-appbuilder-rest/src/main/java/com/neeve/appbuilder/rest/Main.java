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
package com.neeve.appbuilder.rest;

import com.neeve.aep.AepEngine;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.aep.event.AepEngineStoppedEvent;
import com.neeve.aep.event.AepMessagingPrestartEvent;
import com.neeve.config.Config;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.trace.Tracer;
import com.neeve.util.UtlThrowable;

/**
 * Rumi App Builder REST — Rumi AEP app entry point.
 *
 * <p>This class is loaded and invoked by Rumi's standalone launch
 * machinery (via {@code conf/config.xml}'s {@code mainClass} attribute).
 * The AEP framework injects engine references through
 * {@link AppInjectionPoint}-annotated setters and drives lifecycle via
 * {@link EventHandler}-annotated methods.
 *
 * <p>The HTTP server starts on {@link AepMessagingPrestartEvent} and
 * stops on {@link AepEngineStoppedEvent}.
 *
 * <p>Configuration is sourced via {@link Config#getValue} — so every
 * operator-tunable knob (port, host) comes from the Rumi config file
 * configured at launch time.
 */
public final class Main {
    private final Tracer _tracer;
    private final HttpServer _httpServer;
    private AepEngine _engine;

    /**
     * Well-known name for the service-wide {@link Tracer}. Every class in
     * the service calls {@code Tracer.get(NAME)} to reach the same
     * instance. The Rumi trace framework reads the level from the config
     * path matching this name — {@code <env><rumi><appbuilder><rest><trace>LEVEL</trace>}
     * — so no explicit {@code setLevel} call is needed.
     */
    public static final String NAME = "rumi.appbuilder.rest";

    /**
     * RUMI-532: loopback unless configured otherwise. The service is a local
     * tool, and every consumer calls it on 127.0.0.1.
     * Keep this and the
     * {@code conf/config.xml} default in step: {@code LoopbackDefaultTest}
     * checks both.
     */
    static final String DEFAULT_HOST = "127.0.0.1";

    public Main() {
        _tracer = Tracer.get(NAME);
        final String host = Config.getValue("rumi.appbuilder.rest.host", DEFAULT_HOST);
        final int port = Config.getValue("rumi.appbuilder.rest.port", 3200);
        _httpServer = new HttpServer(host, port, new ResourceConfig());
    }

    @AppInjectionPoint
    public void setAppEngine(final AepEngine engine) {
        _engine = engine;
    }

    @EventHandler
    public void onMessagingPrestart(final AepMessagingPrestartEvent event) {
        try {
            _httpServer.start();
            _tracer.log("Rumi App Builder REST listening on http://"
                + _httpServer.getHost() + ":" + _httpServer.getPort(), Tracer.Level.INFO);
        } catch (Exception e) {
            _tracer.log(UtlThrowable.prepareStackTrace(e), Tracer.Level.SEVERE);
            _tracer.log("Could not start HTTP server [" + e + "]", Tracer.Level.SEVERE);
            _engine.stop(e);
        }
    }

    @EventHandler
    public void onEngineStopped(final AepEngineStoppedEvent event) {
        try {
            _httpServer.stop();
        } catch (Exception e) {
            _tracer.log("Could not stop HTTP server cleanly: " + e.getMessage(), Tracer.Level.WARNING);
        }
    }

    /**
     * Jersey resource config for the App Builder REST service.
     *
     * <p>Resources are registered explicitly (not via package scan) so the
     * API surface is visible in one place and easy to audit.
     *
     * <p>The OpenAPI spec's global metadata lives on
     * {@code AbstractResource} via {@code @OpenAPIDefinition}. The
     * {@code swagger-maven-plugin-jakarta} picks it up during the
     * {@code resolve} goal and emits {@code META-INF/openAPI/appbuilder-api.yaml}.
     * {@code SwaggerUI} serves that YAML at runtime at {@code /openapi}
     * and the Swagger UI page at {@code /swagger}.
     */
    public static final class ResourceConfig extends org.glassfish.jersey.server.ResourceConfig {
        public ResourceConfig() {
            // Tiny custom Jackson provider; see JacksonJsonProvider for the
            // why-not-jersey-media-json-jackson note.
            register(JacksonJsonProvider.class);
            register(JacksonConfig.class);
            register(CompactResultFilter.class);

            // Resources.
            register(com.neeve.appbuilder.rest.resources.Health.class);
            register(com.neeve.appbuilder.rest.resources.Apps.class);
            register(com.neeve.appbuilder.rest.resources.Services.class);
            register(com.neeve.appbuilder.rest.resources.Handlers.class);
            register(com.neeve.appbuilder.rest.resources.Connectors.class);
            register(com.neeve.appbuilder.rest.resources.RestEndpoints.class);
            register(com.neeve.appbuilder.rest.resources.ServiceCallers.class);
            register(com.neeve.appbuilder.rest.resources.ServiceClients.class);
            register(com.neeve.appbuilder.rest.resources.RequestReplyTargets.class);
            register(com.neeve.appbuilder.rest.resources.CredentialConnectors.class);
            register(com.neeve.appbuilder.rest.resources.CredentialUses.class);
            register(com.neeve.appbuilder.rest.resources.Messages.class);
            register(com.neeve.appbuilder.rest.resources.Fields.class);
            register(com.neeve.appbuilder.rest.resources.Model.class);
            register(com.neeve.appbuilder.rest.resources.Operations.class);
            register(com.neeve.appbuilder.rest.resources.StateEntities.class);
            register(com.neeve.appbuilder.rest.resources.MessageEntities.class);
            register(com.neeve.appbuilder.rest.resources.Collections.class);
            register(com.neeve.appbuilder.rest.resources.Config.class);
            register(com.neeve.appbuilder.rest.resources.FactoryIds.class);
            register(com.neeve.appbuilder.rest.resources.Compile.class);
            register(com.neeve.appbuilder.rest.resources.XarUploads.class);

            // Swagger UI + OpenAPI YAML.
            register(com.neeve.appbuilder.rest.resources.SwaggerUI.class);

            // Central exception -> HTTP status mapping.
            register(com.neeve.appbuilder.rest.mappers.ExceptionMapper.class);
        }
    }
}
