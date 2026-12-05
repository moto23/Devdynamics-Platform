package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

class GitHubClientTest {
    @Test
    void dedicatedPublicCredentialVerifiesMetadataAndFeedsWithExplicitEmptyScopes() {
        var requests = new AtomicInteger();
        var github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
            int attempt = requests.incrementAndGet();
            if (attempt <= 2) {
                assertEquals("Bearer ghp_testtoken", request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
                var metadata = json(HttpStatus.OK, """
                        {"id":23,"default_branch":"main","private":false,"visibility":"public"}
                        """);
                metadata.getHeaders().set("X-OAuth-Scopes", "");
                return metadata;
            }
            assertEquals("Bearer ghp_testtoken", request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            var response = json(HttpStatus.OK, """
                    [{"sha":"abc","commit":{"author":{"name":"Fixture","date":"2026-01-05T00:00:00Z"},
                        "message":"commit"},"author":null}]
                    """);
            if (attempt == 3) response.getHeaders().set("X-OAuth-Scopes", "");
            if (attempt == 4) response.getHeaders().set("X-OAuth-Scopes", "repo");
            return response;
        }), "ordinary-token", null, "ghp_testtoken");
        github.visibility("owner/project");
        github.metadata("owner/project", true);
        github.requirePublicFeed(URI.create("https://api.github.com/repositories/23/commits?page=2"), "23", "commits");
        assertThrows(GitHubClient.Failure.class, () -> github.requirePublicFeed(
                URI.create("https://api.github.com/repositories/24/commits?page=2"), "23", "commits"));
        assertEquals("abc", github.commits(URI.create("https://api.github.com/repositories/23/commits"), true).items().getFirst().sha());
        assertThrows(GitHubClient.Failure.class, () -> github.head("23", true));
        assertThrows(GitHubClient.Failure.class, () -> github.head("23", true));
        assertEquals(5, requests.get());
    }

    @Test
    void deniedOrAmbiguousMetadataCannotVerifyPublication() {
        for (String outcome : new String[]{"private","internal","missing","conflict","scoped","no-header","revoked","hidden"}) {
            var github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
                assertEquals("Bearer ghp_public", request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
                if (outcome.equals("revoked")) return json(HttpStatus.UNAUTHORIZED, "{}");
                if (outcome.equals("hidden")) return json(HttpStatus.NOT_FOUND, "{}");
                var response = json(HttpStatus.OK, """
                        {"id":23,"default_branch":"main","private":%s%s}
                        """.formatted(outcome.equals("private") || outcome.equals("conflict"),
                        outcome.equals("missing") ? "" : ",\"visibility\":\"" +
                                (outcome.equals("internal") || outcome.equals("private") ? outcome : "public") + "\""));
                if (!outcome.equals("no-header")) response.getHeaders().set("X-OAuth-Scopes", outcome.equals("scoped") ? "repo" : "");
                return response;
            }), "ordinary-token", null, "ghp_public");
            assertThrows(GitHubClient.Failure.class, () -> github.visibility("owner/project"), outcome);
        }
    }

    @Test
    void updatedOrderIncludesLowerBoundaryTiesAndDefersEditsAfterTheFrozenWindow() {
        var github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertTrue(request.getURI().getQuery().contains("sort=updated&direction=desc"));
            var response = json(HttpStatus.OK, """
                    [{"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-09T00:00:00Z"},
                     {"id":9,"number":7,"title":"Boundary","state":"open","created_at":"2026-01-01T00:00:00Z",
                      "updated_at":"2026-01-07T00:00:00Z","merged_at":null}]
                    """);
            response.getHeaders().set(HttpHeaders.LINK,
                    "<https://api.github.com/repositories/23/pulls?sort=updated&page=2>; rel=\"next\"");
            return response;
        }), "");
        var result = github.recentPulls(github.recentPullsUrl("23", 100), Instant.parse("2026-01-07T00:00:00Z"),
                Instant.parse("2026-01-08T00:00:00Z"), true);
        assertEquals(1, result.items().size());
        assertEquals(7, result.items().getFirst().number());
        assertNotNull(result.next(), "equal timestamps can extend into the next page");
    }

    @Test
    void conditionalMetadataKeepsCredentialScopesSeparateAndReusesOnlyItsOwnResponse() {
        var requests = new AtomicInteger();
        var github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
            int attempt = requests.incrementAndGet();
            if (attempt == 1) {
                assertNotNull(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            } else {
                assertNull(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            }
            if (attempt == 3) {
                assertEquals("\"public\"", request.getHeaders().getFirst(HttpHeaders.IF_NONE_MATCH));
                return json(HttpStatus.NOT_MODIFIED, "");
            }
            assertNull(request.getHeaders().getFirst(HttpHeaders.IF_NONE_MATCH));
            var response = json(HttpStatus.OK, """
                    {"id":23,"default_branch":"main","private":%s}
                    """.formatted(attempt == 1));
            response.getHeaders().setETag(attempt == 1 ? "\"authenticated\"" : "\"public\"");
            return response;
        }), "test-only-token");
        assertTrue(github.metadata("owner/project").value().privateRepo());
        var publicMetadata = github.metadata("owner/project", true);
        assertEquals(publicMetadata, github.metadata("owner/project", true));
        assertEquals(3, requests.get());
    }

    @Test
    void fixedIncrementalWindowIncludesAnOldEditedPullAndDefersNewerEdits() {
        var github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) ->
                json(HttpStatus.OK, """
                        [{"id":2,"number":7,"title":"Old PR","state":"closed","created_at":"2025-01-01T00:00:00Z",
                          "updated_at":"2026-01-07T00:00:00Z","merged_at":null},
                         {"id":3,"number":8,"title":"Newer edit","state":"open","created_at":"2025-01-01T00:00:00Z",
                          "updated_at":"2026-01-09T00:00:00Z","merged_at":null}]
                        """)), "");
        var page = github.pulls(github.pullsUrl("23", 10, false), Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-01-08T00:00:00Z"), true, true, false);
        assertEquals(2, page.received());
        assertEquals(1, page.items().size());
        assertEquals(7, page.items().getFirst().number());
    }

    @Test
    void followsOnlyTrustedPaginationAndReadsTheAuthorDate() {
        URI next = URI.create("https://api.github.com/repositories/10/commits?page=2&sha=fixed");
        GitHubClient github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertEquals("Bearer token-for-test", request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            assertTrue(request.getURI().getQuery().contains("sha=fixed"));
            var response = json(HttpStatus.OK, """
                    [{"sha":"abc","commit":{"author":{"name":"Example","date":"2026-01-05T01:00:00Z"},
                      "committer":{"date":"2026-01-06T01:00:00Z"},"message":"commit"},"author":null}]
                    """);
            response.getHeaders().set(HttpHeaders.LINK, "<" + next + ">; rel=\"next\"");
            return response;
        }), "token-for-test");
        Instant end = Instant.parse("2026-02-01T00:00:00Z");
        var page = github.commits(github.commitsUrl("owner/project", "fixed", end.minusSeconds(60), end));
        assertEquals(next, page.next());
        assertEquals(Instant.parse("2026-01-05T01:00:00Z"), page.items().getFirst().committedAt());
        assertNull(page.items().getFirst().contributor());
        assertThrows(GitHubClient.Failure.class, () -> github.commits(URI.create("https://api.github.com@example.org/")));
    }

    @Test
    void unauthenticatedRequestsRespectRetryAfter() {
        GitHubClient github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertNull(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            var response = json(HttpStatus.TOO_MANY_REQUESTS, "{}");
            response.getHeaders().set(HttpHeaders.RETRY_AFTER, "60");
            return response;
        }), "");
        var failure = assertThrows(GitHubClient.Failure.class, () -> github.metadata("owner/project"));
        assertNotNull(failure.retryAt);
        assertTrue(failure.retryAt.isAfter(Instant.now()));
    }

    @Test
    void includesRecentEditsToOldPullRequestsAndStopsBeyondTheCreationBoundary() {
        GitHubClient github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertTrue(request.getURI().getQuery().contains("sort=created&direction=asc"));
            var response = json(HttpStatus.OK, """
                    [{"created_at":"2025-02-01T00:00:00Z","updated_at":"2025-02-03T00:00:00Z"},
                     {"id":101,"number":7,"title":"Old PR","state":"closed","created_at":"2025-06-01T00:00:00Z",
                      "updated_at":"2026-01-07T00:00:00Z","merged_at":"2026-01-06T00:00:00Z"},
                     {"created_at":"2026-01-09T00:00:00Z"}]
                    """);
            response.getHeaders().set(HttpHeaders.LINK,
                    "<https://api.github.com/repositories/10/pulls?page=2>; rel=\"next\"");
            return response;
        }), "");
        var page = github.pulls(github.pullsUrl("owner/project"), Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-01-08T00:00:00Z"));
        assertEquals(1, page.items().size());
        assertEquals(7, page.items().getFirst().number());
        assertEquals(Instant.parse("2026-01-06T00:00:00Z"), page.items().getFirst().mergedAt());
        assertNull(page.next());
    }

    private MockClientHttpResponse json(HttpStatus status, String body) {
        var response = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return response;
    }
}
