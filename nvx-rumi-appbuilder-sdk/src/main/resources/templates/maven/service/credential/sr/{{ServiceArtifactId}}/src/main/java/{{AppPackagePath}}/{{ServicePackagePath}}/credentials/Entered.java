package {{AppPackageName}}.{{ServicePackageName}}.credentials;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * What a user enters for a connector (RUMI-644), checked before it is stored, and the headers a stored credential
 * becomes. Ported from N5 Cloud accounts' REST connector rules. Every refusal names the field, never its value.
 */
public final class Entered {
    static final ObjectMapper JSON = new ObjectMapper();

    /** An HTTP header name: an RFC 7230 token, at most 64 characters. */
    private static final String HEADER_NAME = "[!#$%&'*+.^_`|~0-9A-Za-z-]{1,64}";

    private Entered() {
    }

    /**
     * The secret to store for {@code connector} from the fields a user entered, as JSON, for the auth types a user
     * enters: header ({@code value}), bearer ({@code token}), basic ({@code username}, {@code password}), none, and
     * oauth_client_credentials ({@code client_id}, {@code client_secret} and the connector's declared fields).
     *
     * @throws IllegalArgumentException naming what is wrong, never a value
     */
    public static String secretFor(final Catalog.Connector connector, final String fieldsJson) {
        final JsonNode fields;
        try {
            fields = JSON.readTree(fieldsJson == null || fieldsJson.trim().isEmpty() ? "{}" : fieldsJson);
        }
        catch (java.io.IOException notJson) {
            throw new IllegalArgumentException("the fields are not a JSON object");
        }
        if (!fields.isObject()) {
            throw new IllegalArgumentException("the fields are not a JSON object");
        }
        final ObjectNode secret = JSON.createObjectNode();
        if ("header".equals(connector.authType)) {
            secret.put("value", printable(fields, "value", 4096));
        }
        else if ("bearer".equals(connector.authType)) {
            secret.put("token", printable(fields, "token", 8192));
        }
        else if ("basic".equals(connector.authType)) {
            final String user = required(fields, "username");
            if (user.indexOf(':') >= 0 || user.length() > 256 || !latin1(user, false)) {
                throw new IllegalArgumentException("username must be at most 256 Latin-1 characters, with no colon");
            }
            final String password = required(fields, "password");
            if (!latin1(password, true)) {
                throw new IllegalArgumentException("password must be Latin-1, with no control characters");
            }
            secret.put("username", user);
            secret.put("password", password);
        }
        else if ("oauth_client_credentials".equals(connector.authType)) {
            secret.put("client_id", printable(fields, "client_id", 1024));
            secret.put("client_secret", printable(fields, "client_secret", 4096));
            final ObjectNode declared = secret.putObject("fields");
            for (JsonNode field : connector.fields) {
                final String name = field.path("name").asText();
                final JsonNode value = fields.get(name);
                if (value == null || value.isNull() || value.asText().isEmpty()) {
                    if (field.path("required").asBoolean(false)) {
                        throw new IllegalArgumentException(name + " is required");
                    }
                }
                else {
                    declared.set(name, value);
                }
            }
        }
        else if (!"none".equals(connector.authType)) {
            throw new IllegalArgumentException(connector.id + " is connected by signing in at the provider (startConnect), not by entering a key");
        }
        return secret.toString();
    }

    /**
     * The headers to send with a call to {@code connector} for a stored secret, one {@code Name: value} per line: what a
     * CredentialUpdate carries. Values are printable ASCII (checked on entry), so a line never breaks inside one.
     */
    public static String headersFor(final Catalog.Connector connector, final String secretJson) {
        final JsonNode secret = read(secretJson);
        String headers = "";
        if ("header".equals(connector.authType)) {
            headers = connector.auth("header", "X-Api-Key") + ": " + secret.path("value").asText();
        }
        else if ("basic".equals(connector.authType)) {
            final String pair = secret.path("username").asText() + ":" + secret.path("password").asText();
            headers = "Authorization: Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.ISO_8859_1));
        }
        else if ("bearer".equals(connector.authType)) {
            headers = "Authorization: Bearer " + secret.path("token").asText();
        }
        else if (connector.isOAuth()) {
            headers = "Authorization: Bearer " + secret.path("access_token").asText();
        }
        return headers;
    }

    /** True when {@code name} is a header name App Builder can send. */
    public static boolean isHeaderName(final String name) {
        return name != null && name.matches(HEADER_NAME);
    }

    public static JsonNode read(final String json) {
        JsonNode node;
        try {
            node = JSON.readTree(json == null || json.isEmpty() ? "{}" : json);
        }
        catch (java.io.IOException unreadable) {
            node = JSON.createObjectNode();
        }
        return node;
    }

    private static String required(final JsonNode fields, final String name) {
        final JsonNode value = fields.get(name);
        if (value == null || value.isNull() || value.asText().isEmpty()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.asText();
    }

    private static String printable(final JsonNode fields, final String name, final int max) {
        final String value = required(fields, name);
        boolean ok = value.length() <= max;
        for (int i = 0; ok && i < value.length(); i++) {
            ok = value.charAt(i) >= 0x21 && value.charAt(i) <= 0x7e;
        }
        if (!ok) {
            throw new IllegalArgumentException(name + " must be printable ASCII with no spaces, at most " + max + " characters");
        }
        return value;
    }

    private static boolean latin1(final String value, final boolean allowColon) {
        boolean ok = true;
        for (int i = 0; ok && i < value.length(); i++) {
            final char c = value.charAt(i);
            ok = c <= 0xff && c >= 0x20 && c != 0x7f && (allowColon || c != ':');
        }
        return ok;
    }
}
