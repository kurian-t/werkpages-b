package org.werkpages.rest.handlers;

import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * THE LIMITER MUST NOT LENGTHEN ITS OWN LOCKOUT.
 *
 * <p>{@link RateLimitHandler#handle} used to record a timestamp for every request and decide
 * afterwards, so a caller already over the limit pushed its own window forward with each
 * rejection. On its own that is merely wrong; with a client that retries it is self-sustaining,
 * and the browser's {@code AuthContext} retried three times on a 429 until 2026-12-02. One admin
 * page load fires nine requests, so a few refreshes started it and the retries kept it going:
 * every endpoint on the page answered 429 and stayed there, while this handler's own
 * {@code Retry-After: 60} promised it would clear.
 *
 * <p>Asserted at the handler rather than over HTTP because the defect is in the bookkeeping, and
 * a window measured in minutes is not something an HTTP test can wait out.
 *
 * <h2>Why these are hand-rolled proxies</h2>
 *
 * <p>{@code RestApi} has no Mockito on its test classpath - it is declared in {@code Api}'s pom
 * only - and adding a dependency needs approval that a test does not justify. {@link Proxy} is in
 * the JDK, these are three interfaces, and the whole fake is the twenty lines below.
 */
class RateLimitHandlerTest {

    /** What one request did: whether it was passed on, and what status it was refused with. */
    private static final class Call {
        final AtomicBoolean nexted = new AtomicBoolean(false);
        final AtomicInteger status = new AtomicInteger(0);
    }

    private static RoutingContext ctx(String ip, Call call) {
        SocketAddress addr = (SocketAddress) Proxy.newProxyInstance(
            RateLimitHandlerTest.class.getClassLoader(),
            new Class<?>[] { SocketAddress.class },
            (p, m, a) -> "host".equals(m.getName()) ? ip : defaultFor(m.getReturnType()));

        HttpServerRequest req = (HttpServerRequest) Proxy.newProxyInstance(
            RateLimitHandlerTest.class.getClassLoader(),
            new Class<?>[] { HttpServerRequest.class },
            (p, m, a) -> switch (m.getName()) {
                case "remoteAddress" -> addr;
                // No proxy headers: the socket address is the client, which is the simple case.
                case "getHeader" -> null;
                default -> defaultFor(m.getReturnType());
            });

        HttpServerResponse res = (HttpServerResponse) Proxy.newProxyInstance(
            RateLimitHandlerTest.class.getClassLoader(),
            new Class<?>[] { HttpServerResponse.class },
            new java.lang.reflect.InvocationHandler() {
                @Override public Object invoke(Object p, java.lang.reflect.Method m, Object[] a) {
                    if ("setStatusCode".equals(m.getName())) {
                        call.status.set((Integer) a[0]);
                        return p;                       // fluent, like the real response
                    }
                    if (m.getReturnType() == HttpServerResponse.class) return p;
                    return defaultFor(m.getReturnType());
                }
            });

        return (RoutingContext) Proxy.newProxyInstance(
            RateLimitHandlerTest.class.getClassLoader(),
            new Class<?>[] { RoutingContext.class },
            (p, m, a) -> switch (m.getName()) {
                case "request"  -> req;
                case "response" -> res;
                case "next"     -> { call.nexted.set(true); yield null; }
                default         -> defaultFor(m.getReturnType());
            });
    }

    /** Primitive returns must not be null or the proxy throws on unstubbed calls. */
    private static Object defaultFor(Class<?> t) {
        if (t == boolean.class) return false;
        if (t == int.class)     return 0;
        if (t == long.class)    return 0L;
        if (t == void.class)    return null;
        return null;
    }

    private static Call pass(RateLimitHandler limiter, String ip) {
        Call call = new Call();
        limiter.handle(ctx(ip, call));
        return call;
    }

    @Test
    void requestsUpToTheLimitPassAndTheNextIsRefused() {
        RateLimitHandler limiter = new RateLimitHandler(3, 60_000);

        for (int i = 1; i <= 3; i++) {
            assertTrue(pass(limiter, "203.0.113.9").nexted.get(), "request " + i + " must pass");
        }

        Call fourth = pass(limiter, "203.0.113.9");
        assertFalse(fourth.nexted.get(), "the fourth is over the limit");
        assertEquals(429, fourth.status.get());
    }

    /**
     * THE REGRESSION. A refused request leaves the window as it found it.
     *
     * <p>Two served requests fill a short window, twenty more are hammered in and refused, and
     * then the window is waited out. Before the fix those twenty carried timestamps newer than the
     * wait, so the caller was still blocked afterwards and would stay blocked for as long as it
     * kept asking. The window here is 150ms so the test can wait it out rather than sleeping for
     * the production minute.
     */
    @Test
    void beingRefusedDoesNotPushTheWindowOutFurther() throws Exception {
        RateLimitHandler limiter = new RateLimitHandler(2, 150);

        assertTrue(pass(limiter, "198.51.100.4").nexted.get());
        assertTrue(pass(limiter, "198.51.100.4").nexted.get());

        for (int i = 0; i < 20; i++) {
            assertFalse(pass(limiter, "198.51.100.4").nexted.get(),
                "attempt " + i + " while blocked must be refused");
        }

        Thread.sleep(200);

        assertTrue(pass(limiter, "198.51.100.4").nexted.get(),
            "the two served requests have aged out and the rejections must not have counted");
    }

    @Test
    void oneAddressBeingBlockedDoesNotBlockAnother() {
        RateLimitHandler limiter = new RateLimitHandler(1, 60_000);

        assertTrue(pass(limiter, "203.0.113.1").nexted.get());
        assertFalse(pass(limiter, "203.0.113.1").nexted.get());
        assertTrue(pass(limiter, "203.0.113.2").nexted.get(), "a different caller is unaffected");
    }
}
