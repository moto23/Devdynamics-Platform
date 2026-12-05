package com.devdynamics.platform.sync;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import com.fasterxml.jackson.databind.JsonNode;

@Component
class GitHubClient {
    static final URI API = URI.create("https://api.github.com");
    private static final Pattern NEXT = Pattern.compile("<([^>]+)>\\s*;\\s*rel=\"next\"");
    private static final Pattern PUBLIC_FEED = Pattern.compile("/repositories/[0-9]+/(commits|pulls)");
    private static final Pattern PUBLIC_METADATA = Pattern.compile("/repos/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    private final RestClient client;
    private final String token;
    private final String publicFetchToken;
    private final GitHubQuota quota;
    // The worker is sequential. Bound the cache and key it by resource and credential scope.
    private final Map<ValidatorKey, Validator> validators = new LinkedHashMap<>(32, 0.75f, true);

    GitHubClient(RestClient.Builder builder, @Value("${GITHUB_TOKEN:}") String token) {
        this(builder, token, null);
    }

    GitHubClient(RestClient.Builder builder, @Value("${GITHUB_TOKEN:}") String token, GitHubQuota quota) {
        this(builder, token, quota, "");
    }

    @Autowired
    GitHubClient(RestClient.Builder builder, @Value("${GITHUB_TOKEN:}") String token, GitHubQuota quota,
            @Value("${GITHUB_PUBLIC_FETCH_TOKEN:}") String publicFetchToken) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(15));
        this.token = token;
        if (!publicFetchToken.isBlank() && !publicFetchToken.matches("gh[op]_[a-zA-Z0-9]+")) {
            throw new IllegalArgumentException("Public fetch requires a dedicated unscoped GitHub OAuth or classic token.");
        }
        this.publicFetchToken = publicFetchToken;
        this.quota = quota;
        client = builder.requestFactory(factory).defaultHeaders(headers -> {
            headers.set(HttpHeaders.ACCEPT, "application/vnd.github+json");
            headers.set(HttpHeaders.USER_AGENT, "DevDynamics-Platform");
            headers.set("X-GitHub-Api-Version", "2026-03-10");
        }).build();
    }

    Fetched<Metadata> metadata(String fullName) {
        return metadata(fullName, token.isBlank() && authenticatedPublicFetchEnabled());
    }

    Fetched<Metadata> metadata(String fullName, boolean publicOnly) {
        URI uri = path(fullName, "");
        return validated(uri, publicOnly, false, false, response -> parseMetadata(response, publicFetch(uri, publicOnly)));
    }

    Fetched<Metadata> visibility(String fullName) {
        return validated(path(fullName, ""), true, false, true, response -> parseMetadata(response, authenticatedPublicFetchEnabled()));
    }

    boolean authenticatedPublicFetchEnabled() {
        return !publicFetchToken.isBlank();
    }

    void requirePublicFeed(URI uri, String repositoryId, String feed) {
        trusted(uri);
        if (repositoryId == null || !repositoryId.matches("[0-9]+")
                || !uri.getRawPath().equals("/repositories/" + repositoryId + "/" + feed)) {
            throw new Failure("GitHub public feed changed repository or feed.");
        }
    }

    private Metadata parseMetadata(ResponseEntity<JsonNode> response, boolean requireExplicitPublic) {
        JsonNode body = requiredBody(response);
        if (!body.path("private").isBoolean()) {
            throw new Failure("GitHub returned incomplete repository metadata.");
        }
        if (requireExplicitPublic && (body.path("private").booleanValue() || !"public".equals(body.path("visibility").textValue()))) {
            throw new Failure("GitHub did not confirm public repository visibility.", null, false, true);
        }
        String id = required(body, "id");
        if (!id.matches("[0-9]{1,30}")) {
            throw new Failure("GitHub returned an invalid repository identity.");
        }
        return new Metadata(id, text(body, "description"),
                text(body, "html_url"), required(body, "default_branch"), body.path("private").asBoolean());
    }

    Fetched<String> head(String fullName) {
        return head(fullName, false);
    }

    Fetched<String> head(String repository, boolean publicOnly) {
        return validated(path(repository, "/commits?per_page=1"), publicOnly, true, false, this::parseHead);
    }

    private String parseHead(ResponseEntity<JsonNode> response) {
        if (response.getStatusCode().value() == 409) {
            return null;
        }
        var rows = array(response);
        return rows.isEmpty() ? null : required(rows.getFirst(), "sha");
    }

    @SuppressWarnings("unchecked") // Each URI has one parser and response type.
    private <T> Fetched<T> validated(URI uri, boolean publicOnly, boolean allowEmpty, boolean visibility,
                                     java.util.function.Function<ResponseEntity<JsonNode>, T> parse) {
        var key = new ValidatorKey(uri, publicOnly);
        // Successful public OAuth responses must prove scope each time rather than relying on 304 headers.
        Validator previous = publicFetch(uri, publicOnly) ? null : validators.get(key);
        var response = fetch(uri, allowEmpty, publicOnly, previous == null ? null : previous.etag(), visibility);
        Instant rate = responseRateLimit(response.getHeaders());
        if (response.getStatusCode().value() == 304 && previous != null) {
            return new Fetched<>((T) previous.value(), rate);
        }
        T value = parse.apply(response);
        String etag = response.getHeaders().getETag();
        if (etag == null) {
            validators.remove(key);
        } else {
            validators.put(key, new Validator(etag, value));
            if (validators.size() > 128) {
                validators.remove(validators.keySet().iterator().next());
            }
        }
        return new Fetched<>(value, rate);
    }

    URI commitsUrl(String fullName, String head, Instant since, Instant until) {
        return commitsUrl(fullName, head, since, until, 100);
    }

    URI commitsUrl(String fullName, String head, Instant since, Instant until, int pageSize) {
        return UriComponentsBuilder.fromUri(path(fullName, "/commits"))
                .queryParam("per_page", pageSize).queryParam("sha", head)
                .queryParam("since", since).queryParam("until", until).build().encode().toUri();
    }

    URI pullsUrl(String fullName) {
        // Creation order stays stable while existing PRs are edited or merged.
        return path(fullName, "/pulls?state=all&sort=created&direction=asc&per_page=100");
    }

    URI pullsUrl(String repository, int pageSize, boolean historical) {
        return path(repository, "/pulls?state=all&sort=created&direction="
                + (historical ? "desc" : "asc") + "&per_page=" + pageSize);
    }

    URI recentPullsUrl(String repository, int pageSize) {
        return path(repository, "/pulls?state=all&sort=updated&direction=desc&per_page=" + pageSize);
    }

    Page<Commit> commits(URI uri) {
        return commits(uri, false);
    }

    Page<Commit> commits(URI uri, boolean publicOnly) {
        var response = fetch(uri, false, publicOnly, null);
        var rows = array(response);
        var items = rows.stream().map(row -> {
            JsonNode commit = row.path("commit");
            JsonNode author = commit.path("author");
            return new Commit(required(row, "sha"), required(author, "name"),
                    required(commit, "message"), Instant.parse(required(author, "date")),
                    contributor(row.path("author")));
        }).toList();
        return new Page<>(items, next(response), responseRateLimit(response.getHeaders()), rows.size());
    }

    Page<PullRequest> pulls(URI uri, Instant since, Instant windowEnd) {
        return pulls(uri, since, windowEnd, false, false, false);
    }

    Page<PullRequest> pulls(URI uri, Instant since, Instant windowEnd, boolean publicOnly, boolean bounded,
                            boolean historical) {
        return pullPage(uri, since, windowEnd, publicOnly, bounded, historical, false);
    }

    Page<PullRequest> recentPulls(URI uri, Instant since, Instant windowEnd, boolean publicOnly) {
        return pullPage(uri, since, windowEnd, publicOnly, true, false, true);
    }

    private Page<PullRequest> pullPage(URI uri, Instant since, Instant windowEnd, boolean publicOnly, boolean bounded,
                                       boolean historical, boolean recent) {
        var response = fetch(uri, false, publicOnly, null);
        var rows = array(response);
        boolean complete = rows.stream().anyMatch(row -> {
            if (recent) return Instant.parse(required(row, "updated_at")).isBefore(since);
            Instant created = Instant.parse(required(row, "created_at"));
            return historical ? created.isBefore(since) : created.isAfter(windowEnd);
        });
        var items = rows.stream()
                .filter(row -> !Instant.parse(required(row, "created_at")).isAfter(windowEnd))
                .filter(row -> historical ? !instant(row, "created_at").isBefore(since)
                        : !Instant.parse(required(row, "updated_at")).isBefore(since))
                .filter(row -> !bounded || historical || !Instant.parse(required(row, "updated_at")).isAfter(windowEnd))
                .map(row -> {
                    int number = row.path("number").asInt();
                    if (number <= 0 || !row.has("merged_at")) {
                        throw new Failure("GitHub returned an incomplete pull request.");
                    }
                    return new PullRequest(required(row, "id"), number,
                            required(row, "title"), required(row, "state"), text(row.path("user"), "login"),
                            Instant.parse(required(row, "created_at")), Instant.parse(required(row, "updated_at")),
                            instant(row, "merged_at"), instant(row, "closed_at"), contributor(row.path("user")));
                }).toList();
        return new Page<>(items, complete ? null : next(response), responseRateLimit(response.getHeaders()), rows.size());
    }

    private ResponseEntity<JsonNode> fetch(URI uri, boolean allowEmptyRepository, boolean publicOnly, String etag) {
        return fetch(uri, allowEmptyRepository, publicOnly, etag, false);
    }

    private ResponseEntity<JsonNode> fetch(URI uri, boolean allowEmptyRepository, boolean publicOnly, String etag,
                                           boolean visibility) {
        trusted(uri);
        boolean publicFeed = publicFetch(uri, publicOnly);
        String credential = publicOnly ? (publicFeed ? publicFetchToken : "") : token;
        boolean authenticated = !credential.isBlank();
        if (quota != null) {
            quota.reserve(authenticated, visibility);
            quota.sent(authenticated);
        }
        try {
            var response = client.get().uri(uri).headers(headers -> {
                if (authenticated) {
                    headers.setBearerAuth(credential);
                }
                if (etag != null) {
                    headers.setIfNoneMatch(etag);
                }
            }).retrieve()
                    .onStatus(status -> allowEmptyRepository && status.value() == 409, (request, ignored) -> {})
                    .toEntity(JsonNode.class);
            if (quota != null) quota.observe(authenticated, response.getHeaders());
            if (publicFeed) {
                List<String> scopes = response.getHeaders().get("X-OAuth-Scopes");
                if (scopes == null || scopes.isEmpty() || scopes.stream().anyMatch(scope -> !scope.isEmpty())) {
                    throw new PublicFetchAuthorizationFailure();
                }
            }
            if (response.getStatusCode().is3xxRedirection() && response.getStatusCode().value() != 304) {
                throw new Failure("GitHub repository moved or is unavailable.", null, false, true);
            }
            return response;
        } catch (RestClientResponseException failure) {
            int status = failure.getStatusCode().value();
            HttpHeaders headers = failure.getResponseHeaders();
            if (quota != null) quota.observe(authenticated, headers);
            Instant reset = rateLimit(headers);
            if (status == 429 || (status == 403 && (reset != null
                    || failure.getResponseBodyAsString().toLowerCase(java.util.Locale.ROOT)
                            .contains("secondary rate limit")))) {
                throw new Failure("GitHub rate limit reached.", reset == null ? Instant.now().plusSeconds(60) : reset, false,
                        false, trackedPrimary(headers));
            }
            boolean accessLost = status == 401 || status == 403 || status == 404 || status == 410 || status == 451;
            if (publicFeed && status == 401) {
                throw new PublicFetchAuthorizationFailure();
            }
            throw new Failure("GitHub returned HTTP " + status + ".", null, status >= 500, accessLost);
        } catch (RestClientException failure) {
            throw new Failure("GitHub request failed.", null, true);
        }
    }

    private boolean publicFetch(URI uri, boolean publicOnly) {
        return publicOnly && authenticatedPublicFetchEnabled() && (PUBLIC_FEED.matcher(uri.getRawPath()).matches()
                || PUBLIC_METADATA.matcher(uri.getRawPath()).matches());
    }

    private Instant responseRateLimit(HttpHeaders headers) {
        return trackedPrimary(headers) ? null : rateLimit(headers);
    }

    private boolean trackedPrimary(HttpHeaders headers) {
        return quota != null && headers != null && "core".equalsIgnoreCase(headers.getFirst("X-RateLimit-Resource"))
                && "0".equals(headers.getFirst("X-RateLimit-Remaining")) && headers.getFirst(HttpHeaders.RETRY_AFTER) == null
                && headers.getFirst("X-RateLimit-Reset") != null;
    }

    private static Instant rateLimit(HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        Instant now = Instant.now();
        String retry = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (retry != null) {
            try {
                return now.plusSeconds(Math.max(1, Long.parseLong(retry)));
            } catch (NumberFormatException ignored) {
                try {
                    return ZonedDateTime.parse(retry, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                } catch (java.time.DateTimeException invalidDate) {
                    return now.plusSeconds(60);
                }
            }
        }
        if ("0".equals(headers.getFirst("X-RateLimit-Remaining"))) {
            try {
                Instant reset = Instant.ofEpochSecond(Long.parseLong(headers.getFirst("X-RateLimit-Reset")));
                return reset.isAfter(now) ? reset.plusSeconds(1) : now.plusSeconds(60);
            } catch (NumberFormatException | java.time.DateTimeException invalidReset) {
                return now.plusSeconds(60);
            }
        }
        return null;
    }

    private static URI path(String fullName, String suffix) {
        return API.resolve((fullName.matches("[0-9]+") ? "/repositories/" : "/repos/") + fullName + suffix);
    }

    private static URI next(ResponseEntity<JsonNode> response) {
        for (String link : response.getHeaders().getOrEmpty(HttpHeaders.LINK)) {
            var match = NEXT.matcher(link);
            if (match.find()) {
                return trusted(API.resolve(match.group(1)));
            }
        }
        return null;
    }

    private static URI trusted(URI uri) {
        if (!"https".equals(uri.getScheme()) || !API.getHost().equalsIgnoreCase(uri.getHost())
                || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getUserInfo() != null
                || uri.getFragment() != null) {
            throw new Failure("GitHub returned an invalid pagination URL.");
        }
        return uri;
    }

    private static JsonNode requiredBody(ResponseEntity<JsonNode> response) {
        JsonNode body = response.getBody();
        if (body == null || !response.getStatusCode().is2xxSuccessful()) {
            throw new Failure("GitHub returned an unexpected response.");
        }
        return body;
    }

    private static List<JsonNode> array(ResponseEntity<JsonNode> response) {
        JsonNode body = requiredBody(response);
        if (!body.isArray()) {
            throw new Failure("GitHub returned an unexpected page.");
        }
        return StreamSupport.stream(body.spliterator(), false).toList();
    }

    private static Contributor contributor(JsonNode node) {
        return node.isObject() ? new Contributor(required(node, "id"), required(node, "login"),
                text(node, "avatar_url"), text(node, "html_url"), "Bot".equals(text(node, "type"))) : null;
    }

    private static String required(JsonNode node, String key) {
        String value = text(node, key);
        if (value == null) {
            throw new Failure("GitHub returned an incomplete record.");
        }
        return value;
    }

    private static String text(JsonNode node, String key) {
        return node.path(key).asText(null);
    }

    private static Instant instant(JsonNode node, String key) {
        String value = text(node, key);
        return value == null ? null : Instant.parse(value);
    }

    record Metadata(String externalId, String description, String htmlUrl, String defaultBranch, boolean privateRepo) {}
    record Contributor(String externalId, String login, String avatarUrl, String htmlUrl, boolean bot) {}
    record Commit(String sha, String authorName, String message, Instant committedAt,
                  Contributor contributor) {}
    record PullRequest(String externalId, int number, String title, String state, String authorLogin,
                       Instant createdAt, Instant updatedAt, Instant mergedAt, Instant closedAt,
                       Contributor contributor) {}
    record Fetched<T>(T value, Instant rateLimitedUntil) {}
    record Page<T>(List<T> items, URI next, Instant rateLimitedUntil, int received) {
        Page(List<T> items, URI next, Instant rateLimitedUntil) {
            this(items, next, rateLimitedUntil, items.size());
        }
    }

    private record ValidatorKey(URI uri, boolean publicOnly) {}

    static final class PublicFetchAuthorizationFailure extends Failure {
        PublicFetchAuthorizationFailure() {
            super("GitHub did not authorize an unscoped public fetch.");
        }
    }
    private record Validator(String etag, Object value) {}

    static class Failure extends RuntimeException {
        final Instant retryAt;
        final boolean transientFailure;
        final boolean accessLost;
        final boolean scopeLimited;

        Failure(String message) {
            this(message, null, false);
        }

        Failure(String message, Instant retryAt, boolean transientFailure) {
            this(message, retryAt, transientFailure, false);
        }

        Failure(String message, Instant retryAt, boolean transientFailure, boolean accessLost) {
            this(message, retryAt, transientFailure, accessLost, false);
        }

        Failure(String message, Instant retryAt, boolean transientFailure, boolean accessLost, boolean scopeLimited) {
            super(message);
            this.retryAt = retryAt;
            this.transientFailure = transientFailure;
            this.accessLost = accessLost;
            this.scopeLimited = scopeLimited;
        }
    }
}
