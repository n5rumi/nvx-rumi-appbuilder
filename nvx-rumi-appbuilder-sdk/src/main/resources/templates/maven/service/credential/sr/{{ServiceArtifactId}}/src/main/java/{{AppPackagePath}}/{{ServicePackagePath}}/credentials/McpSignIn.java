package {{AppPackageName}}.{{ServicePackageName}}.credentials;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Signing a user in to an MCP server that registers its clients itself (oauth_dcr, RUMI-644), ported from N5 Cloud's
 * connector code: discovery (RFC 9728 protected-resource metadata, then RFC 8414 / OpenID authorization-server metadata)
 * and dynamic client registration (RFC 7591). Runs off the engine thread. Every address it reaches is https and public
 * ({@link ProviderHttps}); a server that does not advertise PKCE S256 is refused.
 */
public final class McpSignIn {
    private static final Pattern RESOURCE_METADATA = Pattern.compile("resource_metadata=\"([^\"]+)\"");

    private McpSignIn() {
    }

    /** Refused: the message is for the user, and never holds a secret. */
    public static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;

        Refused(final String message) {
            super(message);
        }
    }

    /**
     * Discovers where the server at {@code mcpUrl} signs users in, and registers this app there for {@code redirectUri}.
     * The result, kept by the credential service: {for, issuer, resource, auth_method, authorize, token, revoke?, scope?,
     * client_id, client_secret?, redirect_uri}.
     */
    public static ObjectNode discoverAndRegister(final String mcpUrl, final String redirectUri, final String clientName) throws Refused {
        final ObjectNode oauth = discover(mcpUrl);
        final String registration = oauth.path("registration").asText(null);
        if (registration == null) {
            throw new Refused("this server does not let apps register themselves");
        }
        final ObjectNode body = Entered.JSON.createObjectNode().put("client_name", clientName)
            .put("token_endpoint_auth_method", oauth.path("auth_method").asText("client_secret_post"));
        body.putArray("redirect_uris").add(redirectUri);
        body.putArray("grant_types").add("authorization_code").add("refresh_token");
        body.putArray("response_types").add("code");
        final ProviderHttps.Reply reply = send(uri(registration), "POST", body.toString());
        final JsonNode json = reply == null ? null : OAuthClient.json(reply);
        if (reply == null || reply.status / 100 != 2 || json == null || !json.path("client_id").isTextual()
            || !printable(json.get("client_id").asText(), 1024)) {
            throw new Refused("the server would not register this app" + (reply == null ? "" : " (HTTP " + reply.status + ")"));
        }
        final String secret = json.path("client_secret").isTextual() ? json.get("client_secret").asText() : null;
        if (secret != null && !printable(secret, 4096)) {
            throw new Refused("the server registered this app with a secret it cannot keep");
        }
        // RFC 7591: the server may grant another method than the one asked for; it is the one used from then on
        if (json.path("token_endpoint_auth_method").isTextual()) {
            oauth.put("auth_method", json.get("token_endpoint_auth_method").asText());
        }
        oauth.put("client_id", json.get("client_id").asText());
        if (secret != null) {
            oauth.put("client_secret", secret);
        }
        oauth.put("redirect_uri", redirectUri);
        oauth.remove("registration");
        return oauth;
    }

    /** Where the server at {@code mcpUrl} signs users in: {for, issuer, resource, auth_method, authorize, token, revoke?, registration?, scope?}. */
    static ObjectNode discover(final String mcpUrl) throws Refused {
        final URI mcp = uri(mcpUrl);
        final List<String> prms = new ArrayList<String>();
        final ObjectNode initialize = Entered.JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize");
        final ObjectNode params = initialize.putObject("params").put("protocolVersion", "2025-06-18");
        params.putObject("capabilities");
        params.putObject("clientInfo").put("name", "rumi-credential-service").put("version", "1");
        final ProviderHttps.Reply challenge = send(mcp, "POST", initialize.toString());
        final String www = challenge == null ? null : challenge.header("www-authenticate");
        final Matcher m = www == null ? null : RESOURCE_METADATA.matcher(www);
        if (m != null && m.find()) {
            prms.add(m.group(1));
        }
        final String origin = mcp.getScheme() + "://" + mcp.getRawAuthority();
        final String path = mcp.getRawPath() == null || "/".equals(mcp.getRawPath()) ? "" : mcp.getRawPath();
        if (!path.isEmpty()) {
            prms.add(origin + "/.well-known/oauth-protected-resource" + path);
        }
        prms.add(origin + "/.well-known/oauth-protected-resource");
        String issuer = null;
        String scope = null;
        String resource = null;
        final String bare = canonical(mcpUrl);
        for (int i = 0; issuer == null && i < prms.size(); i++) {
            final JsonNode prm = getJson(prms.get(i));
            final String named = prm == null ? null : prm.path("resource").asText(null);
            // RFC 9728 3.3: the metadata must be for THIS server (or, at the root, its origin); another's is skipped
            if (prm != null && prm.path("authorization_servers").path(0).isTextual()
                && (named == null || canonical(named).equals(bare) || canonical(named).equals(origin))) {
                issuer = prm.path("authorization_servers").path(0).asText();
                scope = scopes(prm.path("scopes_supported"));
                resource = named == null ? null : canonical(named);
            }
        }
        // a server older than RFC 9728 is its own authorization server, at its origin
        issuer = issuer != null ? issuer : origin;
        final JsonNode as = authorizationServer(issuer);
        if (as == null) {
            throw new Refused("this server's sign-in could not be found: it publishes no OAuth metadata");
        }
        // RFC 8414 3.3: the metadata must name the issuer it was fetched for
        if (as.path("issuer").isTextual() && !canonical(as.get("issuer").asText()).equals(canonical(issuer))) {
            throw new Refused("this server's sign-in metadata is for another issuer");
        }
        final ObjectNode out = Entered.JSON.createObjectNode().put("for", mcpUrl).put("issuer", issuer);
        out.put("resource", resource != null && resource.startsWith(origin) ? resource : bare);
        out.put("auth_method", authMethod(as.path("token_endpoint_auth_methods_supported")));
        out.put("authorize", https(as, "authorization_endpoint", true));
        out.put("token", https(as, "token_endpoint", true));
        final String revoke = https(as, "revocation_endpoint", false);
        if (revoke != null) {
            out.put("revoke", revoke);
        }
        final String registration = https(as, "registration_endpoint", false);
        if (registration != null) {
            out.put("registration", registration);
        }
        boolean s256 = false;
        for (JsonNode method : as.path("code_challenge_methods_supported")) {
            s256 = s256 || "S256".equals(method.asText());
        }
        if (!s256) {
            throw new Refused("this server's sign-in does not support PKCE (S256)");
        }
        if (scope != null) {
            out.put("scope", scope);
        }
        return out;
    }

    /** An address as a resource is compared: no query, no fragment, no trailing slash. */
    static String canonical(final String url) {
        String c = url == null ? "" : url;
        final int cut = Math.min(c.indexOf('?') < 0 ? c.length() : c.indexOf('?'), c.indexOf('#') < 0 ? c.length() : c.indexOf('#'));
        c = c.substring(0, cut);
        return c.endsWith("/") ? c.substring(0, c.length() - 1) : c;
    }

    /** The scopes to ask for: printable words, at most 50 of 100 characters, 1,000 in all; null when none. */
    static String scopes(final JsonNode list) {
        final StringBuilder kept = new StringBuilder();
        int count = 0;
        for (JsonNode s : list) {
            final String w = s.asText("");
            if (count < 50 && printable(w, 100) && kept.length() + w.length() + 1 <= 1000) {
                kept.append(kept.length() == 0 ? "" : " ").append(w);
                count++;
            }
        }
        return kept.length() == 0 ? null : kept.toString();
    }

    /** How the client proves itself at the token endpoint: in the body when the server takes it there, else HTTP Basic. */
    static String authMethod(final JsonNode supported) {
        boolean post = !supported.isArray();
        boolean basic = false;
        for (JsonNode method : supported) {
            post = post || "client_secret_post".equals(method.asText());
            basic = basic || "client_secret_basic".equals(method.asText());
        }
        return post || !basic ? "client_secret_post" : "client_secret_basic";
    }

    private static JsonNode authorizationServer(final String issuer) throws Refused {
        final URI u = uri(issuer);
        final String origin = u.getScheme() + "://" + u.getRawAuthority();
        final String path = u.getRawPath() == null || "/".equals(u.getRawPath()) ? "" : u.getRawPath();
        final List<String> tries = new ArrayList<String>();
        tries.add(origin + "/.well-known/oauth-authorization-server" + path);
        tries.add(origin + "/.well-known/openid-configuration" + path);
        if (!path.isEmpty()) {
            tries.add(origin + path + "/.well-known/openid-configuration");
        }
        JsonNode found = null;
        for (int i = 0; found == null && i < tries.size(); i++) {
            final JsonNode as = getJson(tries.get(i));
            found = as != null && as.path("authorization_endpoint").isTextual() && as.path("token_endpoint").isTextual() ? as : null;
        }
        return found;
    }

    private static String https(final JsonNode as, final String field, final boolean required) throws Refused {
        final String v = as.path(field).isTextual() ? as.path(field).asText() : null;
        if (v == null && required) {
            throw new Refused("this server's sign-in metadata has no " + field);
        }
        if (v != null) {
            uri(v);
        }
        return v;
    }

    private static URI uri(final String url) throws Refused {
        URI u;
        try {
            u = new URI(url);
        }
        catch (Exception bad) {
            u = null;
        }
        if (u == null || u.getHost() == null || u.getRawUserInfo() != null || !("https".equals(u.getScheme())
            || ("http".equals(u.getScheme()) && ("localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost()))))) {
            throw new Refused("an address in this server's sign-in is not an https URL");
        }
        return u;
    }

    private static JsonNode getJson(final String url) {
        JsonNode json = null;
        try {
            final ProviderHttps.Reply reply = ProviderHttps.request(uri(url), "GET", Collections.<String, String>emptyMap(), null, "application/json");
            json = reply.status == 200 ? OAuthClient.json(reply) : null;
        }
        catch (Exception unreadable) {
            json = null;
        }
        return json;
    }

    private static ProviderHttps.Reply send(final URI url, final String method, final String json) throws Refused {
        ProviderHttps.Reply reply;
        try {
            reply = ProviderHttps.request(url, method, Collections.singletonMap("Content-Type", "application/json"),
                json.getBytes(StandardCharsets.UTF_8), "application/json, text/event-stream");
        }
        catch (ProviderHttps.Refused refused) {
            throw new Refused(refused.getMessage());
        }
        catch (Exception unreachable) {
            reply = null;
        }
        return reply;
    }

    private static boolean printable(final String v, final int max) {
        boolean ok = v != null && !v.isEmpty() && v.length() <= max;
        for (int i = 0; ok && i < v.length(); i++) {
            ok = v.charAt(i) > 0x20 && v.charAt(i) < 0x7f;
        }
        return ok;
    }
}
