package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.Vertx;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/**
 * Retrieves the page a finding names and extracts the passage that actually says it.
 *
 * <h2>Why this exists</h2>
 *
 * <p>A search result's URL plus a model's sentence about it is not evidence. It reads like
 * evidence, it passes every structural check a row can carry, and nothing in it was ever
 * retrieved. The example that forced the point: an article mentioning a company called Generac, a
 * person called Jonathan Smith, and a Director of Engineering establishes <b>none</b> of the three
 * relationships between them, and a model summarising it as "supports the submission" produces a
 * row that no later check can tell from a real one.
 *
 * <p>So the excerpt stored against a positive finding is <b>taken out of the retrieved document</b>
 * rather than out of the answer. By construction it is a passage somebody can go and read, and the
 * check that it names the person and the employer near each other is the claim relationship being
 * validated rather than a name appearing somewhere on a page.
 *
 * <h2>What it is not</h2>
 *
 * <p>It is not verification that the person holds the job. The sources that could establish that
 * are the professional networks on {@link AnthropicClient}'s blocked list, which this product may
 * not read. What it establishes is that a readable public page puts this person and this employer
 * together, which is the strongest thing available and is exactly what the source-backed policy
 * claims to require.
 *
 * <h2>Fetching somebody else's URL safely</h2>
 *
 * <p>The URL arrives from a search tool, so it is not attacker-chosen, but it is not ours either.
 * Four refusals, before any request leaves:
 *
 * <ul>
 *   <li>http and https only. No file, no ftp, no gopher;</li>
 *   <li>the host is re-checked against {@code BLOCKED_SOURCES}, because that list can gain an
 *       entry between a search and a later read;</li>
 *   <li>the host must not resolve to a loopback, link-local, site-local or any-local address.
 *       An internal service is not a source;</li>
 *   <li>the body is read to a hard ceiling and the whole thing is bounded by a short timeout.</li>
 * </ul>
 *
 * <p>Redirects are followed, and the destination is checked again: a public host redirecting to
 * {@code 169.254.169.254} is the oldest trick there is.
 */
public class SourcePassageVerifier {

    /** How it went. The vocabulary is the {@code candidate_evidence.verification} CHECK. */
    public static final String FETCHED_AND_MATCHED  = "fetched_and_matched";
    public static final String SUBJECT_ABSENT       = "subject_absent";
    public static final String RELATIONSHIP_ABSENT  = "relationship_absent";
    public static final String FETCH_FAILED         = "fetch_failed";
    public static final String BLOCKED_HOST         = "blocked_host";
    public static final String REFUSED_ADDRESS      = "refused_address";
    public static final String NOT_ATTEMPTED        = "not_attempted";

    /**
     * How far apart the person and the employer may be and still be about each other.
     *
     * <p>600 characters is roughly a paragraph. Wider and a staff list with two hundred unrelated
     * names "corroborates" every one of them against the company in its header; narrower and an
     * ordinary sentence with a subordinate clause between the two stops counting.
     */
    private static final int PROXIMITY_CHARS = 600;

    /** What is stored as the excerpt: enough to judge, short enough to read. */
    private static final int PASSAGE_CHARS = 400;

    /** A page larger than this is not read further. Nothing useful is in the last megabyte. */
    private static final int MAX_BODY_BYTES = 512 * 1024;

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /**
     * A plain, truthful client name and nothing else.
     *
     * <p>No contact address: a site asking automated clients to identify themselves is not a
     * reason to publish an operator's email to every host a search result names.
     */
    private static final String USER_AGENT = "WerkPages-SourceCheck/1.0";

    private final Vertx vertx;
    private final HttpClient http;

    public SourcePassageVerifier(Vertx vertx) {
        this.vertx = vertx;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    /**
     * The outcome of one attempt.
     *
     * @param verified   whether a passage was retrieved that names the subject and the employer
     * @param passage    the retrieved text, when verified. Never model prose
     * @param how        one of the vocabulary constants above
     * @param httpStatus the status, when a request was made
     */
    public record Passage(boolean verified, String passage, String how, Integer httpStatus) {
        static Passage no(String how) { return new Passage(false, null, how, null); }
        static Passage no(String how, int status) { return new Passage(false, null, how, status); }
    }

    /**
     * Fetches {@code url} and looks for a passage naming {@code person} near {@code employer}.
     *
     * <p>Never fails: every outcome is a {@link Passage}, because a source that cannot be reached
     * is a fact about the evidence rather than an error in the pipeline, and a failed future here
     * would abandon a research call that has already been paid for.
     */
    public Future<Passage> verify(String url, String person, String employer) {
        if (!DiscoveryFlags.sourceFetchEnabled()) {
            return Future.succeededFuture(Passage.no(NOT_ATTEMPTED));
        }
        if (url == null || url.isBlank() || person == null || person.isBlank()) {
            return Future.succeededFuture(Passage.no(NOT_ATTEMPTED));
        }
        /*
          THE SCHEME IS CHECKED FIRST, and the order is about the DIAGNOSIS rather than the answer.

          Both orders refuse file:///etc/passwd. With the blocked-host check first it was refused
          as `blocked_host`, which tells an operator reading the evidence row that a site is on the
          source list - when what actually happened is that the url was not a web address at all.
          A refusal whose stated reason is wrong is a refusal somebody will argue with.
        */
        final URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException malformed) {
            return Future.succeededFuture(Passage.no(FETCH_FAILED));
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return Future.succeededFuture(Passage.no(REFUSED_ADDRESS));
        }
        if (AnthropicClient.isBlockedSource(url)) {
            return Future.succeededFuture(Passage.no(BLOCKED_HOST));
        }

        return vertx.executeBlocking(() -> {
            if (!publiclyRoutable(uri.getHost())) return Passage.no(REFUSED_ADDRESS);

            HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(TIMEOUT)
                .header("user-agent", USER_AGENT)
                .header("accept", "text/html,text/plain;q=0.9,*/*;q=0.1")
                .GET()
                .build();

            HttpResponse<String> response =
                http.send(request, HttpResponse.BodyHandlers.ofString());

            // The redirect chain ended somewhere. Wherever that is, it must also be routable and
            // allowed: a public host redirecting inward is the oldest trick there is.
            URI landed = response.uri();
            if (landed != null) {
                if (AnthropicClient.isBlockedSource(landed.toString())) {
                    return Passage.no(BLOCKED_HOST, response.statusCode());
                }
                if (!publiclyRoutable(landed.getHost())) {
                    return Passage.no(REFUSED_ADDRESS, response.statusCode());
                }
            }

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Passage.no(FETCH_FAILED, response.statusCode());
            }

            String body = response.body();
            if (body == null || body.isBlank()) {
                return Passage.no(FETCH_FAILED, response.statusCode());
            }
            if (body.length() > MAX_BODY_BYTES) body = body.substring(0, MAX_BODY_BYTES);

            return extract(stripMarkup(body), person, employer, response.statusCode());
        }).recover(failure -> Future.succeededFuture(Passage.no(FETCH_FAILED)));
    }

    /**
     * Finds the passage, or says which half of the claim is missing.
     *
     * <p>Package-private rather than private so the tests can drive it on a fixed document without
     * a network: what this method decides is the whole of the evidence rule, and a rule only
     * testable through an HTTP call is a rule nobody tests.
     */
    static Passage extract(String text, String person, String employer, Integer status) {
        String haystack = text.toLowerCase(Locale.ROOT);
        String needle   = squash(person);
        if (needle.isEmpty()) return new Passage(false, null, NOT_ATTEMPTED, status);

        int at = haystack.indexOf(needle);
        if (at < 0) return new Passage(false, null, SUBJECT_ABSENT, status);

        /*
          THE EMPLOYER MUST BE NEAR THE PERSON, not merely on the page.

          A company's own staff directory names the company in its header and two hundred people
          below it. Requiring only that both strings appear would make that one page corroborate
          every one of those two hundred employments, including the ones it never claimed.
        */
        String company = employer == null ? "" : squash(employer);
        if (!company.isEmpty()) {
            int from = Math.max(0, at - PROXIMITY_CHARS);
            int to   = Math.min(haystack.length(), at + needle.length() + PROXIMITY_CHARS);
            if (haystack.substring(from, to).indexOf(company) < 0) {
                return new Passage(false, null, RELATIONSHIP_ABSENT, status);
            }
        }

        int start = Math.max(0, at - PASSAGE_CHARS / 2);
        int end   = Math.min(text.length(), at + needle.length() + PASSAGE_CHARS / 2);
        String passage = text.substring(start, end).trim();
        if (start > 0) passage = "..." + passage;
        if (end < text.length()) passage = passage + "...";
        return new Passage(true, passage, FETCHED_AND_MATCHED, status);
    }

    /**
     * Tags, scripts and styles out; whitespace collapsed.
     *
     * <p>Deliberately not an HTML parser. The question is whether two names appear near each other
     * in readable text, and a dependency that renders a DOM to answer it would be a new library on
     * a hot path for no gain. Script and style bodies are dropped first, because a name inside a
     * JSON blob in a tracking tag is not a passage anybody can read.
     */
    static String stripMarkup(String html) {
        String out = html
            .replaceAll("(?is)<script[^>]*>.*?</script>", " ")
            .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
            .replaceAll("(?is)<!--.*?-->", " ")
            .replaceAll("(?s)<[^>]+>", " ");
        out = out.replace("&nbsp;", " ").replace("&amp;", "&")
                 .replace("&quot;", "\"").replace("&#39;", "'")
                 .replace("&lt;", "<").replace("&gt;", ">");
        return out.replaceAll("\\s+", " ").trim();
    }

    /** Lower-cased and whitespace-collapsed, so a line break inside a name still matches. */
    private static String squash(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    /**
     * Whether a host is somewhere on the public internet.
     *
     * <p>Every resolved address is checked, not just the first: a name resolving to one public and
     * one loopback address is a refusal, because which one the stack picks is not ours to decide.
     */
    static boolean publiclyRoutable(String host) {
        if (host == null || host.isBlank()) return false;
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses.length == 0) return false;
            for (InetAddress address : addresses) {
                if (address.isLoopbackAddress() || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress() || address.isAnyLocalAddress()
                    || address.isMulticastAddress()) {
                    return false;
                }
                // 100.64.0.0/10, the carrier-grade NAT range, which isSiteLocalAddress misses.
                byte[] raw = address.getAddress();
                if (raw.length == 4 && (raw[0] & 0xFF) == 100
                    && (raw[1] & 0xFF) >= 64 && (raw[1] & 0xFF) <= 127) {
                    return false;
                }
            }
            return true;
        } catch (java.net.UnknownHostException unresolvable) {
            return false;
        }
    }
}
