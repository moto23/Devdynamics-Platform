package com.devdynamics.platform.sync;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

import org.springframework.beans.factory.annotation.Value;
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
    private final RestClient client;

    GitHubClient(RestClient.Builder builder, @Value("${GITHUB_TOKEN:}") String token) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(15));
        client = builder.requestFactory(factory).defaultHeaders(headers -> {
            headers.set(HttpHeaders.ACCEPT, "application/vnd.github+json");
            headers.set(HttpHeaders.USER_AGENT, "DevDynamics-Platform");
            headers.set("X-GitHub-Api-Version", "2026-03-10");
            if (!token.isBlank()) {
                headers.setBearerAuth(token);
            }
        }).build();
    }

    Fetched<Metadata> metadata(String fullName) {
        var response = fetch(path(fullName, ""), false);
        JsonNode body = requiredBody(response);
        if (!body.path("private").isBoolean()) {
            throw new Failure("GitHub returned incomplete repository metadata.");
        }
        return new Fetched<>(new Metadata(required(body, "id"), text(body, "description"),
                text(body, "html_url"), required(body, "default_branch"), body.path("private").asBoolean()),
                rateLimit(response.getHeaders()));
    }

    Fetched<String> head(String fullName) {
        var response = fetch(path(fullName, "/commits?per_page=1"), true);
        if (response.getStatusCode().value() == 409) {
            return new Fetched<>(null, rateLimit(response.getHeaders()));
        }
        var rows = array(response);
        return new Fetched<>(rows.isEmpty() ? null : required(rows.getFirst(), "sha"),
                rateLimit(response.getHeaders()));
    }

    URI commitsUrl(String fullName, String head, Instant since, Instant until) {
        return UriComponentsBuilder.fromUri(path(fullName, "/commits"))
                .queryParam("per_page", 100).queryParam("sha", head)
                .queryParam("since", since).queryParam("until", until).build().encode().toUri();
    }

    URI pullsUrl(String fullName) {
        // Creation order stays stable while existing PRs are edited or merged.
        return path(fullName, "/pulls?state=all&sort=created&direction=asc&per_page=100");
    }

    Page<Commit> commits(URI uri) {
        var response = fetch(uri, false);
        var items = array(response).stream().map(row -> {
            JsonNode commit = row.path("commit");
            JsonNode author = commit.path("author");
            return new Commit(required(row, "sha"), required(author, "name"), text(author, "email"),
                    required(commit, "message"), Instant.parse(required(author, "date")),
                    contributor(row.path("author")));
        }).toList();
        return new Page<>(items, next(response), rateLimit(response.getHeaders()));
    }

    Page<PullRequest> pulls(URI uri, Instant since, Instant windowEnd) {
        var response = fetch(uri, false);
        var rows = array(response);
        boolean reachedNewerPulls = rows.stream()
                .anyMatch(row -> Instant.parse(required(row, "created_at")).isAfter(windowEnd));
        var items = rows.stream()
                .filter(row -> !Instant.parse(required(row, "created_at")).isAfter(windowEnd))
                .filter(row -> !Instant.parse(required(row, "updated_at")).isBefore(since))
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
        return new Page<>(items, reachedNewerPulls ? null : next(response), rateLimit(response.getHeaders()));
    }

    private ResponseEntity<JsonNode> fetch(URI uri, boolean allowEmptyRepository) {
        trusted(uri);
        try {
            return client.get().uri(uri).retrieve()
                    .onStatus(status -> allowEmptyRepository && status.value() == 409, (request, response) -> {})
                    .toEntity(JsonNode.class);
        } catch (RestClientResponseException failure) {
            int status = failure.getStatusCode().value();
            HttpHeaders headers = failure.getResponseHeaders();
            Instant reset = rateLimit(headers);
            if (status == 429 || (status == 403 && (reset != null
                    || failure.getResponseBodyAsString().toLowerCase(java.util.Locale.ROOT)
                            .contains("secondary rate limit")))) {
                throw new Failure("GitHub rate limit reached.", reset == null ? Instant.now().plusSeconds(60) : reset, false);
            }
            throw new Failure("GitHub returned HTTP " + status + ".", null, status >= 500);
        } catch (RestClientException failure) {
            throw new Failure("GitHub request failed.", null, true);
        }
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
        return API.resolve("/repos/" + fullName + suffix);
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
    record Commit(String sha, String authorName, String authorEmail, String message, Instant committedAt,
                  Contributor contributor) {}
    record PullRequest(String externalId, int number, String title, String state, String authorLogin,
                       Instant createdAt, Instant updatedAt, Instant mergedAt, Instant closedAt,
                       Contributor contributor) {}
    record Fetched<T>(T value, Instant rateLimitedUntil) {}
    record Page<T>(List<T> items, URI next, Instant rateLimitedUntil) {}

    static class Failure extends RuntimeException {
        final Instant retryAt;
        final boolean transientFailure;

        Failure(String message) {
            this(message, null, false);
        }

        Failure(String message, Instant retryAt, boolean transientFailure) {
            super(message);
            this.retryAt = retryAt;
            this.transientFailure = transientFailure;
        }
    }
}
