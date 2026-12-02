package org.werkpages.rest.handlers;

import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;

public class RateLimitHandler {

    private final int maxRequests;
    private final long windowMs;
    private final ConcurrentHashMap<String, ArrayDeque<Long>> requestLog = new ConcurrentHashMap<>();

    // Hard cap on tracked IPs — triggers an immediate full eviction sweep
    // to prevent unbounded memory growth even under a spoofing attack.
    private static final int MAX_TRACKED_IPS = 50_000;

    public RateLimitHandler(int maxRequests, long windowMs) {
        this.maxRequests = maxRequests;
        this.windowMs = windowMs;
    }

    public void handle(RoutingContext ctx) {
        String ip = getClientIp(ctx);
        long now = System.currentTimeMillis();
        long windowStart = now - windowMs;

        /*
          A REJECTED REQUEST MUST NOT EXTEND THE WINDOW THAT REJECTED IT.

          This used to addLast(now) unconditionally and compare afterwards, so a caller already
          over the limit pushed its own window forward with every rejection. Combined with any
          client that retries - the browser's auth context retried three times on a 429 until
          2026-12-02 - it became self-sustaining: the retries kept the count above the limit, so
          the lockout outlived the burst that caused it, and the "Retry-After: 60" this handler
          returns was a promise it then broke. One admin page load fires nine requests, so a few
          refreshes were enough to start it.

          The timestamp is now recorded only when the request is actually let through. Being
          refused costs the caller nothing further and the window drains on its own. A caller that
          keeps hammering while blocked still gets 429 every time; it just cannot lengthen its own
          block.

          Decided inside compute() rather than by re-reading the deque afterwards, because the map
          is concurrent and another request on the same IP can change the size between the two.
        */
        java.util.concurrent.atomic.AtomicBoolean allowed =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        requestLog.compute(ip, (key, timestamps) -> {
            if (timestamps == null) timestamps = new ArrayDeque<>();
            while (!timestamps.isEmpty() && timestamps.peekFirst() < windowStart) {
                timestamps.pollFirst();
            }
            if (timestamps.size() < maxRequests) {
                timestamps.addLast(now);
                allowed.set(true);
            }
            return timestamps;
        });

        // If the map has grown too large, sweep immediately regardless of the
        // probabilistic check below. This is the primary OOM defence.
        if (requestLog.size() > MAX_TRACKED_IPS) {
            requestLog.entrySet().removeIf(e -> {
                ArrayDeque<Long> ts = e.getValue();
                return ts.isEmpty() || ts.peekLast() < windowStart;
            });
        }

        // Routine probabilistic eviction (~1% of requests) to keep the map tidy
        // under normal traffic without adding lock pressure on every request.
        if (Math.random() < 0.01) {
            requestLog.entrySet().removeIf(e -> {
                ArrayDeque<Long> ts = e.getValue();
                return ts.isEmpty() || ts.peekLast() < windowStart;
            });
        }

        if (!allowed.get()) {
            ctx.response()
               .setStatusCode(429)
               .putHeader("Content-Type", "application/json")
               .putHeader("Retry-After", String.valueOf(windowMs / 1000))
               .end(new JsonObject().put("error", "Too many requests. Please try again later.").encode());
        } else {
            ctx.next();
        }
    }

    /**
     * Returns the real client IP.
     *
     * When the direct connection comes from a trusted proxy (private/loopback),
     * we first check the CF-Connecting-IP header set by Cloudflare, which always
     * reflects the real visitor IP and cannot be spoofed from outside Cloudflare.
     * Falls back to the first entry of X-Forwarded-For for non-Cloudflare proxies.
     */
    /**
     * The address behind this request, honouring the proxy chain.
     *
     * <p>Public and static because the ghost quota needs exactly this answer. Behind Cloudflare the
     * socket address is Cloudflare's, so a second implementation that read it directly would see
     * one address for every visitor on earth - and silently give the whole internet a single
     * shared quota.
     */
    public static String clientIpOf(RoutingContext ctx) {
        return new RateLimitHandler(0, 0).getClientIp(ctx);
    }

    private String getClientIp(RoutingContext ctx) {
        String remoteIp = ctx.request().remoteAddress().host();
        if (isTrustedProxy(remoteIp)) {
            String cfIp = ctx.request().getHeader("CF-Connecting-IP");
            if (cfIp != null && !cfIp.isBlank()) {
                return cfIp.trim();
            }
            String forwarded = ctx.request().getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
        }
        return remoteIp;
    }

    /** Returns true if the IP belongs to a private or loopback range. */
    private boolean isTrustedProxy(String ip) {
        if (ip == null) return false;
        return ip.startsWith("10.")       // RFC 1918 10.0.0.0/8
            || ip.startsWith("192.168.") // RFC 1918 192.168.0.0/16
            || ip.startsWith("127.")     // loopback
            || ip.equals("::1")          // IPv6 loopback
            || isIn172PrivateRange(ip);  // RFC 1918 172.16.0.0/12
    }

    private boolean isIn172PrivateRange(String ip) {
        if (!ip.startsWith("172.")) return false;
        try {
            int second = Integer.parseInt(ip.split("\\.")[1]);
            return second >= 16 && second <= 31;
        } catch (Exception e) {
            return false;
        }
    }
}
