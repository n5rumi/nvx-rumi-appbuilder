package {{AppPackageName}}.{{ServicePackageName}}.credentials;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The connectors this credential service sources credentials for (RUMI-644), read once from
 * {@code /credentials/{{ServiceTokenName}}/connectors.json} in this service's jar. App Builder writes that file
 * ({@code add_credential_connector}); it holds no secret. An OAuth app's own client id and secret, when a connector has
 * one, come from this service's environment, named by {@code clientIdEnv} / {@code clientSecretEnv}.
 */
public final class Catalog {
    public static final String RESOURCE = "/credentials/{{ServiceTokenName}}/connectors.json";

    /** One connector. */
    public static final class Connector {
        public final String id;
        public final String name;
        /** mcp (an MCP server URL) or rest (a base URL) */
        public final String kind;
        public final String url;
        /** header, bearer, basic, none, oauth_client_credentials, oauth_user or oauth_dcr */
        public final String authType;
        public final JsonNode auth;
        public final List<JsonNode> fields;

        Connector(final JsonNode entry) {
            id = entry.path("id").asText();
            name = entry.path("name").asText(id);
            kind = entry.path("kind").asText("rest");
            url = entry.path("url").asText();
            auth = entry.path("auth");
            authType = auth.path("type").asText("none");
            final List<JsonNode> list = new ArrayList<JsonNode>();
            for (JsonNode field : entry.path("fields")) {
                list.add(field);
            }
            fields = Collections.unmodifiableList(list);
        }

        /** A text setting of the connector's auth block, or {@code otherwise}. */
        public String auth(final String name, final String otherwise) {
            final JsonNode value = auth.get(name);
            return value == null || value.isNull() ? otherwise : value.asText();
        }

        /** The connector's scopes (auth.scopes), in order. */
        public List<String> scopes() {
            final List<String> out = new ArrayList<String>();
            for (JsonNode scope : auth.path("scopes")) {
                out.add(scope.asText());
            }
            return out;
        }

        public boolean isOAuth() {
            return authType.startsWith("oauth_");
        }

        /** Signed in at the provider (oauth_user, oauth_dcr), rather than entered. */
        public boolean isSignIn() {
            return "oauth_user".equals(authType) || "oauth_dcr".equals(authType);
        }
    }

    private static final Map<String, Connector> CONNECTORS = load();

    private Catalog() {
    }

    /** The connector with this id, or null. */
    public static Connector get(final String id) {
        return id == null ? null : CONNECTORS.get(id);
    }

    public static Iterable<Connector> all() {
        return CONNECTORS.values();
    }

    private static Map<String, Connector> load() {
        final Map<String, Connector> out = new LinkedHashMap<String, Connector>();
        try (InputStream in = Catalog.class.getResourceAsStream(RESOURCE)) {
            if (in != null) {
                for (JsonNode entry : new ObjectMapper().readTree(in).path("connectors")) {
                    final Connector connector = new Connector(entry);
                    out.put(connector.id, connector);
                }
            }
        }
        catch (IOException unreadable) {
            throw new IllegalStateException(RESOURCE + " could not be read: " + unreadable.getMessage(), unreadable);
        }
        return Collections.unmodifiableMap(out);
    }
}
