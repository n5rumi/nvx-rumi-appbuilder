package {{AppPackageName}}.{{ServicePackageName}}.credentials;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The OAuth calls the credential service makes to providers (RUMI-644), ported from N5 Cloud's connector code: client
 * credentials (with the SVS variant and the Q2 scope recipe), the authorization-code exchange with PKCE, refresh, and
 * revoke. Every call goes through {@link ProviderHttps}, runs off the engine thread, and never throws: the
 * {@link Outcome} says what happened. No outcome, log line or message ever holds a token or a secret, only the
 * provider's error CODE and the HTTP status.
 */
public final class OAuthClient {
    /** A token with no expires_in lives this long. */
    static final long DEFAULT_LIFETIME_MILLIS = 3600000L;
    private static final SecureRandom RANDOM = new SecureRandom();

    private OAuthClient() {
    }

    /** What a call to the provider came to. */
    public static final class Outcome {
        public final String accessToken;
        public final String refreshToken;
        /** milliseconds the access token lives */
        public final long lifetimeMillis;
        public final String scopes;
        /** why there is no token: never a secret */
        public final String error;
        /** the user (or the connector) must fix it: retrying cannot help */
        public final boolean rejected;

        Outcome(final String accessToken, final String refreshToken, final long lifetimeMillis, final String scopes,
                final String error, final boolean rejected) {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.lifetimeMillis = lifetimeMillis;
            this.scopes = scopes;
            this.error = error;
            this.rejected = rejected;
        }

        public static Outcome failed(final String error, final boolean rejected) {
            return new Outcome(null, null, 0, null, error, rejected);
        }

        public boolean ok() {
            return accessToken != null;
        }
    }

    // ---- client credentials ----------------------------------------------------------------------------------------

    /**
     * One client-credentials exchange: Basic first, then the secret in the form if the server refused the client.
     * {@code scopes} space-joined, or null.
     */
    public static Outcome clientCredentials(final String tokenUrl, final String clientId, final String secret, final String scopes) {
        final StringBuilder form = new StringBuilder("grant_type=client_credentials");
        if (scopes != null && !scopes.trim().isEmpty()) {
            form.append("&scope=").append(enc(scopes));
        }
        return withClientAuth(tokenUrl, clientId, secret, form.toString(), false);
    }

    /**
     * SVS's variant: POST with headers Email and AccessToken and an empty body; the reply's Value is the bearer token and
     * ExpiresIn its life in seconds. A redirect or a 4xx but 408/429 is the user's to fix.
     */
    public static Outcome svs(final String tokenUrl, final String email, final String accessToken) {
        Outcome out;
        if (!printable(email) || !printable(accessToken)) {
            out = Outcome.failed("the email and access token must be printable ASCII", true);
        }
        else {
            try {
                final Map<String, String> headers = new LinkedHashMap<String, String>();
                headers.put("Email", email);
                headers.put("AccessToken", accessToken);
                final ProviderHttps.Reply reply = ProviderHttps.request(URI.create(tokenUrl), "POST", headers, new byte[0], "application/json");
                final JsonNode json = json(reply);
                if (reply.status >= 200 && reply.status < 300 && json != null && json.path("Value").isTextual()
                    && token(json.path("Value").asText())) {
                    final long life = json.path("ExpiresIn").canConvertToLong() && json.path("ExpiresIn").asLong() > 0
                        ? json.path("ExpiresIn").asLong() * 1000L : DEFAULT_LIFETIME_MILLIS;
                    out = new Outcome(json.path("Value").asText(), null, life, null, null, false);
                }
                else if (reply.status >= 200 && reply.status < 300) {
                    out = Outcome.failed("SVS answered HTTP " + reply.status + " without a token", true);
                }
                else {
                    out = Outcome.failed("SVS answered HTTP " + reply.status, (reply.status >= 300 && reply.status < 400)
                        || (reply.status >= 400 && reply.status < 500 && reply.status != 408 && reply.status != 429));
                }
            }
            catch (ProviderHttps.Refused refused) {
                out = Outcome.failed(refused.getMessage(), refused.permanent);
            }
            catch (Exception unreachable) {
                out = Outcome.failed("the token address could not be reached", false);
            }
        }
        return out;
    }

    /**
     * Q2's scope recipe: the chosen scopes that are not also extras; then the extras, the LAST rewritten as
     * {@code <extra>:<bank>}; then the environment scope. Each once, in that order.
     */
    public static List<String> q2Scopes(final List<String> chosen, final List<String> extras, final String bank, final String envScope) {
        if (bank == null || !bank.matches("[^\\s:]+")) {
            throw new IllegalArgumentException("bank_name must be one word with no colon");
        }
        if (envScope == null || !envScope.matches("\\S+")) {
            throw new IllegalArgumentException("environment_scope must be one word");
        }
        final LinkedHashSet<String> out = new LinkedHashSet<String>();
        for (String s : chosen) {
            if (!extras.contains(s)) {
                out.add(s);
            }
        }
        for (int i = 0; i < extras.size(); i++) {
            out.add(i == extras.size() - 1 ? extras.get(i) + ":" + bank : extras.get(i));
        }
        out.add(envScope);
        return new ArrayList<String>(out);
    }

    // ---- sign-in (authorization code with PKCE), refresh, revoke --------------------------------------------------

    /** A PKCE verifier: 32 random bytes, base64url without padding. */
    public static String newVerifier() {
        final byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The S256 challenge for a verifier. */
    public static String challenge(final String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        }
        catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** A random state for one sign-in. */
    public static String newState() {
        final byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The provider's sign-in address for one attempt. {@code resource} (RFC 8707) only for an MCP server. */
    public static String authorizeUrl(final String authorizeEndpoint, final String clientId, final String redirectUri,
                                      final String scopes, final String state, final String verifier, final String resource) {
        final StringBuilder url = new StringBuilder(authorizeEndpoint).append(authorizeEndpoint.contains("?") ? '&' : '?')
            .append("response_type=code&client_id=").append(enc(clientId))
            .append("&redirect_uri=").append(enc(redirectUri))
            .append("&state=").append(enc(state))
            .append("&code_challenge=").append(enc(challenge(verifier))).append("&code_challenge_method=S256");
        if (scopes != null && !scopes.isEmpty()) {
            url.append("&scope=").append(enc(scopes));
        }
        if (resource != null) {
            url.append("&resource=").append(enc(resource));
        }
        return url.toString();
    }

    /** Exchanges a sign-in's code for tokens. {@code clientSecret} may be null (a public client). */
    public static Outcome exchangeCode(final String tokenUrl, final String clientId, final String clientSecret, final String code,
                                       final String redirectUri, final String verifier, final String resource, final boolean basic) {
        final StringBuilder form = new StringBuilder("grant_type=authorization_code&code=").append(enc(code))
            .append("&redirect_uri=").append(enc(redirectUri)).append("&code_verifier=").append(enc(verifier));
        if (resource != null) {
            form.append("&resource=").append(enc(resource));
        }
        return withClientAuth(tokenUrl, clientId, clientSecret, form.toString(), !basic);
    }

    /** Renews an access token. A rotated refresh token comes back in the outcome; the old one is then dead. */
    public static Outcome refresh(final String tokenUrl, final String clientId, final String clientSecret, final String refreshToken,
                                  final String resource, final boolean basic) {
        final StringBuilder form = new StringBuilder("grant_type=refresh_token&refresh_token=").append(enc(refreshToken));
        if (resource != null) {
            form.append("&resource=").append(enc(resource));
        }
        return withClientAuth(tokenUrl, clientId, clientSecret, form.toString(), !basic);
    }

    /** Revokes a token (RFC 7009). True when done: any 2xx. Best effort: a failure is logged by the caller, never retried here. */
    public static boolean revoke(final String revokeUrl, final String clientId, final String clientSecret, final String token,
                                 final String hint, final boolean basic) {
        boolean done = false;
        try {
            final Map<String, String> headers = new LinkedHashMap<String, String>();
            headers.put("Content-Type", "application/x-www-form-urlencoded");
            String form = "token=" + enc(token) + (hint == null ? "" : "&token_type_hint=" + enc(hint));
            if (basic && clientSecret != null) {
                headers.put("Authorization", basicAuth(clientId, clientSecret));
            }
            else {
                form += "&client_id=" + enc(clientId) + (clientSecret == null ? "" : "&client_secret=" + enc(clientSecret));
            }
            final ProviderHttps.Reply reply = ProviderHttps.request(URI.create(revokeUrl), "POST", headers,
                form.getBytes(StandardCharsets.US_ASCII), "application/json");
            done = reply.status >= 200 && reply.status < 300;
        }
        catch (Exception failed) {
            done = false;
        }
        return done;
    }

    // ---- plumbing -------------------------------------------------------------------------------------------------

    /**
     * Posts a token request with the client's credentials: HTTP Basic first unless {@code formOnly}, then, if the server
     * refused the client, once more with them in the form.
     */
    private static Outcome withClientAuth(final String tokenUrl, final String clientId, final String secret, final String form,
                                          final boolean formOnly) {
        Outcome out;
        try {
            final URI url = URI.create(tokenUrl);
            final Map<String, String> headers = new LinkedHashMap<String, String>();
            headers.put("Content-Type", "application/x-www-form-urlencoded");
            final String inForm = form + "&client_id=" + enc(clientId) + (secret == null ? "" : "&client_secret=" + enc(secret));
            if (formOnly || secret == null) {
                out = outcome(ProviderHttps.request(url, "POST", headers, inForm.getBytes(StandardCharsets.US_ASCII), "application/json"));
            }
            else {
                final Map<String, String> basic = new LinkedHashMap<String, String>(headers);
                basic.put("Authorization", basicAuth(clientId, secret));
                out = outcome(ProviderHttps.request(url, "POST", basic, form.getBytes(StandardCharsets.US_ASCII), "application/json"));
                if (out.rejected) {
                    final Outcome second = outcome(ProviderHttps.request(url, "POST", headers,
                        inForm.getBytes(StandardCharsets.US_ASCII), "application/json"));
                    out = second.ok() || !second.rejected ? second : out;
                }
            }
        }
        catch (ProviderHttps.Refused refused) {
            out = Outcome.failed(refused.getMessage(), refused.permanent);
        }
        catch (Exception unreachable) {
            out = Outcome.failed("the token endpoint could not be reached", false);
        }
        return out;
    }

    private static Outcome outcome(final ProviderHttps.Reply reply) {
        Outcome out;
        final JsonNode json = json(reply);
        final String error = json == null ? "" : json.path("error").asText("");
        if (reply.status == 200 && json != null && json.path("access_token").isTextual() && !json.path("access_token").asText().isEmpty()) {
            final long life = json.path("expires_in").canConvertToLong() && json.path("expires_in").asLong() > 0
                ? json.path("expires_in").asLong() * 1000L : DEFAULT_LIFETIME_MILLIS;
            final String type = json.path("token_type").asText("bearer");
            final String refresh = json.path("refresh_token").isTextual() ? json.path("refresh_token").asText() : null;
            // the provider's own text, bounded before it goes into a message (review of #66)
            final String scopes = json.path("scope").isTextual() && json.path("scope").asText().length() <= 1000
                ? json.path("scope").asText().replaceAll("[^\\x20-\\x7e]", "") : null;
            out = !"bearer".equalsIgnoreCase(type)
                ? Outcome.failed("the token endpoint issued a " + type + " token; only bearer tokens are supported", true)
                // a token goes into a header line: printable ASCII only, and short enough for one message (review of #66)
                : !token(json.path("access_token").asText()) || (refresh != null && !token(refresh))
                ? Outcome.failed("the token endpoint issued a token that is not printable ASCII, or longer than " + MAX_TOKEN, true)
                : new Outcome(json.path("access_token").asText(), refresh, life, scopes, null, false);
        }
        else if (reply.status >= 300 && reply.status < 400) {
            out = Outcome.failed("the token endpoint redirects (HTTP " + reply.status + "); give the address it ends at", true);
        }
        else {
            // only the error CODE, never the description, which can echo what was sent
            final boolean rejected = "invalid_client".equals(error) || "unauthorized_client".equals(error) || "invalid_scope".equals(error)
                || "invalid_grant".equals(error) || "access_denied".equals(error) || reply.status == 401;
            out = Outcome.failed("the token endpoint answered HTTP " + reply.status
                + (error.matches("[a-z_]{1,40}") ? " (" + error + ")" : ""), rejected);
        }
        return out;
    }

    static JsonNode json(final ProviderHttps.Reply reply) {
        JsonNode node;
        try {
            node = Entered.JSON.readTree(reply.body);
        }
        catch (Exception notJson) {
            node = null;
        }
        return node;
    }

    private static String basicAuth(final String id, final String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((enc(id) + ":" + enc(secret)).getBytes(StandardCharsets.US_ASCII));
    }

    /** The longest token kept: it must fit, with its header name, in one Rumi string beside the others. */
    static final int MAX_TOKEN = 8192;

    /** RFC 6750's b64token characters, broadly: printable ASCII with no space, at most {@link #MAX_TOKEN}. */
    static boolean token(final String v) {
        boolean ok = v != null && !v.isEmpty() && v.length() <= MAX_TOKEN;
        for (int i = 0; ok && i < v.length(); i++) {
            ok = v.charAt(i) > 0x20 && v.charAt(i) < 0x7f;
        }
        return ok;
    }

    private static boolean printable(final String v) {
        boolean ok = v != null && !v.isEmpty();
        for (int i = 0; ok && i < v.length(); i++) {
            ok = v.charAt(i) >= 0x20 && v.charAt(i) < 0x7f;
        }
        return ok;
    }

    static String enc(final String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        }
        catch (UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
