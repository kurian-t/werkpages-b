package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Tuple;

import java.util.UUID;

/**
 * THE ONE ANSWER TO "MAY WE MAKE A PAID AI CALL RIGHT NOW".
 *
 * <p>Read by the enforcement points and written by one admin endpoint. Everything about the switch
 * that is not storage or caching lives here, so there is a single definition of the rule rather
 * than a condition repeated at each call site.
 *
 * <h2>Three states, and unknown is not "on"</h2>
 *
 * <p>An earlier version defaulted to permitting calls and kept permitting them if the row could
 * not be read, on the reasoning that a database blip should not silently pause the platform. That
 * was the wrong trade for a SPEND KILL SWITCH: an operator who turns this off has given an
 * instruction, and a transient error or a restart must not quietly countermand it. The budget caps
 * limit what can be spent; they are not a substitute for having been told to stop.
 *
 * <p>So the cached value is a {@link Boolean} and not a boolean:
 *
 * <ul>
 *   <li><b>TRUE</b> - loaded, and on. Paid calls permitted;</li>
 *   <li><b>FALSE</b> - loaded, and off. Refused;</li>
 *   <li><b>null</b> - never successfully loaded. <b>Refused</b>, and reported as unavailable rather
 *       than shown as on.</li>
 * </ul>
 *
 * <p>A failed refresh after a successful load keeps the last known value, so OFF stays OFF for as
 * long as the database is unreachable. A failed refresh before any successful load leaves it null,
 * so startup blocks paid work until an authoritative answer arrives. {@link #prime()} is called at
 * boot to make that window as short as possible.
 *
 * <h2>The propagation window</h2>
 *
 * <p>The value is re-read at most every {@link #REFRESH_MILLIS}, so a paid call never costs a
 * database round trip to find out whether it is allowed. A write updates this process's cache
 * immediately, so the admin who throws the switch sees it at once; <b>another backend instance may
 * take up to that long to observe the change</b>, and a request already sent may finish. Those are
 * the documented bounds of the switch, and they are why it is a pause rather than a kill.
 */
public class AiProcessingSetting {

    /**
     * How stale the cached answer may be, and therefore how long another instance may take to
     * observe a change. Short enough to be unnoticeable to an operator, long enough that a sweep
     * does not re-query per candidate.
     */
    public static final long REFRESH_MILLIS = 5_000;

    private final Pool db;

    /** null until an authoritative value has been read. Volatile: written and read across threads. */
    private volatile Boolean known = null;
    private volatile long lastReadAt = 0L;

    public AiProcessingSetting(Pool db) {
        this.db = db;
    }

    /**
     * Whether paid AI calls are currently permitted, without blocking.
     *
     * <p>Unknown refuses. That is the correction: the only states that permit spending are "loaded
     * and on".
     */
    public boolean enabled() {
        long now = System.currentTimeMillis();
        if (now - lastReadAt > REFRESH_MILLIS) {
            lastReadAt = now;                  // set first, so a slow read does not stampede
            refresh();
        }
        return Boolean.TRUE.equals(known);
    }

    /** Whether an authoritative value has ever been read. False means paid work is blocked. */
    public boolean available() {
        return known != null;
    }

    /**
     * Reads the row once at boot, so the blocked-until-known window is as short as possible.
     *
     * <p>Deliberately not fatal. A backend that cannot read this at startup still serves every
     * request that is not a paid AI call; what it will not do is spend money on an assumption.
     */
    public Future<Boolean> prime() {
        return refresh().onSuccess(ok -> System.out.println(
                "AI processing: " + (known == null ? "UNAVAILABLE, paid calls blocked until the "
                                                   + "setting can be read"
                                                   : known ? "on" : "off")));
    }

    /**
     * Re-reads the row, keeping the last known value if it cannot be read.
     *
     * <p>In particular a failed read never turns OFF into ON, and never turns unknown into on.
     */
    public Future<Boolean> refresh() {
        return db.query("SELECT ai_processing_enabled FROM platform_settings LIMIT 1")
            .execute()
            .map(rs -> {
                if (rs.iterator().hasNext()) {
                    Boolean value = rs.iterator().next().getBoolean("ai_processing_enabled");
                    if (value != null) known = value;
                }
                lastReadAt = System.currentTimeMillis();
                return Boolean.TRUE.equals(known);
            })
            .recover(failure -> {
                /*
                  THE LAST KNOWN VALUE STANDS, and if there is none, paid calls stay blocked. A
                  blip must not countermand an operator's instruction to stop.
                */
                System.err.println("could not read ai_processing_enabled, keeping "
                                 + (known == null ? "UNAVAILABLE (blocked)" : String.valueOf(known))
                                 + ": " + failure.getMessage());
                return Future.succeededFuture(Boolean.TRUE.equals(known));
            });
    }

    /**
     * The switch and its provenance, for the admin screen.
     *
     * <p>Reports {@code available: false} when no authoritative value has been read, rather than
     * an {@code enabled} the caller would render as ON. A read failure here is recovered into that
     * same unavailable answer for the same reason: the screen must never show a reassuring state
     * it cannot vouch for.
     */
    public Future<JsonObject> current() {
        return db.query("""
                SELECT ai_processing_enabled, ai_processing_changed_at, ai_processing_changed_by
                  FROM platform_settings LIMIT 1
                """)
            .execute()
            .map(rs -> {
                if (!rs.iterator().hasNext()) return unavailable();
                var row = rs.iterator().next();
                Boolean value = row.getBoolean("ai_processing_enabled");
                if (value == null) return unavailable();
                known = value;
                lastReadAt = System.currentTimeMillis();
                return new JsonObject()
                    .put("available", true)
                    .put("enabled", value)
                    .put("changedAt", row.getOffsetDateTime("ai_processing_changed_at") == null
                        ? null
                        : row.getOffsetDateTime("ai_processing_changed_at").toString())
                    .put("changedBy", row.getUUID("ai_processing_changed_by") == null
                        ? null : row.getUUID("ai_processing_changed_by").toString());
            })
            .recover(failure -> {
                System.err.println("could not read the AI processing setting: "
                                 + failure.getMessage());
                return Future.succeededFuture(unavailable());
            });
    }

    /** No authoritative answer: paid work is blocked and the screen says so. */
    private JsonObject unavailable() {
        return new JsonObject()
            .put("available", false)
            .put("blocked", true)
            .put("reason", "The AI processing setting could not be read, so paid AI requests are "
                         + "blocked until it can.");
    }

    /**
     * Sets the switch, recording who and when, and updates the cache only once the write landed.
     *
     * <p>A FAILED SAVE CHANGES NOTHING. The cache is written inside the continuation of a
     * successful statement, so a failure propagates to the caller with the cached value and the
     * row both untouched - the screen must not show a state the database never accepted.
     *
     * <p>An upsert because the row can be absent: V105 seeds it, but with no row an UPDATE matches
     * nothing and returns success, which would mean the switch silently did not change. That is
     * the worst failure this endpoint could have.
     */
    public Future<JsonObject> set(boolean value, UUID adminUserId) {
        return db.preparedQuery("""
                INSERT INTO platform_settings
                    (only_row, ai_processing_enabled, ai_processing_changed_at,
                     ai_processing_changed_by)
                VALUES (TRUE, $1, now(), $2)
                ON CONFLICT (only_row) DO UPDATE
                   SET ai_processing_enabled    = EXCLUDED.ai_processing_enabled,
                       ai_processing_changed_at = EXCLUDED.ai_processing_changed_at,
                       ai_processing_changed_by = EXCLUDED.ai_processing_changed_by
                RETURNING ai_processing_enabled, ai_processing_changed_at, ai_processing_changed_by
                """)
            .execute(Tuple.of(value, adminUserId))
            .map(rs -> {
                if (!rs.iterator().hasNext()) {
                    // Unreachable with RETURNING on an upsert. If it ever happens, the write is
                    // not confirmed, so nothing is cached and the caller is told.
                    throw new IllegalStateException("the setting was not written");
                }
                var row = rs.iterator().next();
                known = row.getBoolean("ai_processing_enabled");
                lastReadAt = System.currentTimeMillis();
                return new JsonObject()
                    .put("available", true)
                    .put("enabled", Boolean.TRUE.equals(known))
                    .put("changedAt", row.getOffsetDateTime("ai_processing_changed_at") == null
                        ? null
                        : row.getOffsetDateTime("ai_processing_changed_at").toString())
                    .put("changedBy", row.getUUID("ai_processing_changed_by") == null
                        ? null : row.getUUID("ai_processing_changed_by").toString());
            });
    }
}
