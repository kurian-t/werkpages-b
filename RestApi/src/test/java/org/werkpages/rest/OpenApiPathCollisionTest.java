package org.werkpages.rest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No literal path segment may sit where a sibling path has a template.
 *
 * <h2>The bug this exists to stop</h2>
 *
 * <p>Two paths were added together:
 *
 * <pre>
 *   /api/admin/discovery/candidates/{id}/roles/{roleId}
 *   /api/admin/discovery/candidates/{id}/roles/order
 * </pre>
 *
 * <p>They look unambiguous to a reader. They are not to the router: pressing an arrow to reorder a
 * candidate's roles matched the FIRST path, which then validated {@code "order"} against
 * {@code roleId}'s int64 rule, and answered <b>400 Bad Request before the handler ran</b>. The
 * message named {@code roleId}, a parameter the request never meant to set, which is why reading
 * the browser's error told nobody anything.
 *
 * <h2>The rule is ORDER, and the spec already relies on it</h2>
 *
 * <p>A first draft of this test forbade the pairing outright and failed immediately on paths that
 * have worked in production for years: {@code /api/managers/similar} beside
 * {@code /api/managers/{id}}, {@code /api/notifications/unread-count} beside
 * {@code /api/notifications/{id}/read}. What separates those from the broken one is declaration
 * order. In every working pair the literal is written FIRST - similar at line 1909, {id} at 2981;
 * unread-count at 7038, {id}/read at 7069 - and the router takes the first match. The reorder path
 * was written after its template, so the template won.
 *
 * <h2>Why a test about the document and not about that route</h2>
 *
 * <p>A test for {@code /role-order} would prove that one path works and say nothing about the next
 * pair somebody adds. This is a property of the document, it is the property that was violated,
 * and it costs milliseconds: no container, no database, no HTTP.
 *
 * <p>It is also a layer a service test cannot reach. The service method was correct throughout and
 * every one of its tests passed; the request never arrived.
 */
@DisplayName("No API path is ambiguous with another")
class OpenApiPathCollisionTest {

    private static final Path SPEC = Paths.get("src/main/resources/openapi.yaml");
    /** A top-level path key: two spaces, a slash, then the path, then a colon. */
    private static final Pattern PATH_LINE = Pattern.compile("^  (/\\S*):\\s*$");
    private static final Pattern TEMPLATE  = Pattern.compile("^\\{[^}]+}$");
    /** An operation under a path: four spaces, a verb, a colon. */
    private static final Pattern METHOD_LINE =
        Pattern.compile("^    (get|post|put|patch|delete|head|options):\\s*$");

    /** A path in declaration order, with the HTTP methods declared under it. */
    private record Route(String path, Set<String> methods) { }

    private static List<Route> routes() {
        try {
            List<Route> out = new ArrayList<>();
            Set<String> methods = null;
            for (String line : Files.readAllLines(SPEC, StandardCharsets.UTF_8)) {
                Matcher m = PATH_LINE.matcher(line);
                if (m.matches()) {
                    methods = new LinkedHashSet<>();
                    out.add(new Route(m.group(1), methods));
                    continue;
                }
                Matcher op = METHOD_LINE.matcher(line);
                if (methods != null && op.matches()) methods.add(op.group(1));
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException("could not read " + SPEC, e);
        }
    }

    @Test
    @DisplayName("a literal segment is declared before any template that would swallow it")
    void aLiteralIsDeclaredBeforeItsSiblingTemplate() {
        List<Route> routes = routes();
        assertTrue(routes.size() > 50, "the spec should have been read; found " + routes.size());

        List<String> shadowed = new ArrayList<>();
        for (int later = 0; later < routes.size(); later++) {
            for (int earlier = 0; earlier < later; earlier++) {
                Route candidate = routes.get(later);
                Route before    = routes.get(earlier);
                if (!swallows(before.path(), candidate.path())) continue;
                /*
                  AND ONLY WHERE THEY SHARE A METHOD. /api/managers/{id} is GET and PUT while
                  /api/managers/observe is POST, so the template cannot take the literal's
                  requests however they are ordered. Without this the test reports a path that
                  has worked in production for as long as it has existed.
                */
                Set<String> shared = new LinkedHashSet<>(candidate.methods());
                shared.retainAll(before.methods());
                if (shared.isEmpty()) continue;
                shadowed.add(candidate.path() + " " + shared + " is unreachable: "
                           + before.path() + " is declared earlier and matches it, then rejects "
                           + "the literal as a malformed parameter");
            }
        }

        assertTrue(shadowed.isEmpty(),
            "These paths are shadowed by an earlier one. Move them above it, or give them a "
          + "segment that cannot collide:\n  " + String.join("\n  ", shadowed));
    }

    /**
     * Whether {@code pattern} would match {@code concrete} and take it.
     *
     * <p>Only paths of the same SHAPE can collide, which is the distinction a first draft of this
     * test missed: {@code /api/managers/{managerId}/proof-challenge} has four segments and
     * {@code /api/managers/similar} has three, so neither can ever swallow the other however they
     * are ordered. Within one shape, a template segment matches any literal, and a literal
     * matches only itself.
     *
     * <p>A pattern with no template at all is just a different path and swallows nothing.
     */
    private static boolean swallows(String pattern, String concrete) {
        String[] p = pattern.split("/");
        String[] c = concrete.split("/");
        if (p.length != c.length) return false;

        /*
          SHARED TEMPLATE SLOTS ARE NOT THE COLLISION, and getting this wrong made an earlier
          version of this test pass on the very bug it was written for. Both of
          /candidates/{id}/roles/{roleId} and /candidates/{id}/roles/order carry {id} in the
          same place; that position agrees and says nothing. The collision is a position where
          the pattern has a template and the other path has a LITERAL, because the template
          matches the literal and the route is taken before the literal's own is reached.
        */
        boolean shadowsALiteral = false;
        for (int i = 0; i < p.length; i++) {
            if (TEMPLATE.matcher(p[i]).matches()) {
                if (!TEMPLATE.matcher(c[i]).matches()) shadowsALiteral = true;
            } else if (!p[i].equals(c[i])) {
                return false;
            }
        }
        return shadowsALiteral;
    }
}
