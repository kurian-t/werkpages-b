package org.werkpages.integration;

import org.flywaydb.core.Flyway;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * ONE Postgres container for the whole test run, and one database per test class inside it.
 *
 * <h2>The defect this removes</h2>
 *
 * <p>Every integration test class used to declare its own {@code @Container}. With 98 classes that
 * is 98 container starts, and - because this project must run with
 * {@code TESTCONTAINERS_RYUK_DISABLED=true} (CLAUDE.md section 29) - nothing reaps a container
 * whose JVM did not exit cleanly. A run that is interrupted therefore leaves its containers
 * behind, and they accumulate across runs until the machine stops: 1200 of them were found live
 * on 2026-12-10, after which {@code docker0} ran out of interface slots and NO container could
 * start at all, test or otherwise.
 *
 * <p>It is also where the suite's time went. Each class paid roughly 25 seconds for a container
 * plus a full replay of every migration, before a single assertion ran.
 *
 * <h2>Isolation is kept, not traded away</h2>
 *
 * <p>The obvious shortcut - one container and one database shared by everything - would make the
 * classes visible to each other, and plenty of them assume tables nobody else has written to. So
 * each class gets its OWN database, created from a template that already holds the schema.
 * {@code CREATE DATABASE ... TEMPLATE} is a file copy inside one Postgres instance: milliseconds,
 * against 25 seconds for a container and a migration replay.
 *
 * <p>The migrations still run - once, into the template. A class that calls {@code Flyway.migrate}
 * afterwards finds its history already complete and does nothing, so existing setup code is left
 * exactly as it was.
 *
 * <h2>What a kill -9 still costs</h2>
 *
 * <p>One container, not ninety-eight. The shutdown hook stops it on any ordinary exit; a hard kill
 * skips the hook, and the single orphan is cheap to find and remove:
 *
 * <pre>docker ps -q --filter "label=org.testcontainers=true" | xargs -r docker rm -f</pre>
 */
public final class SharedPostgres {

    /** The database the migrations are applied to, and the template every class is cloned from. */
    private static final String TEMPLATE = "werkpages_test";

    /*
      ONE CONTAINER PER IMAGE, not one overall. Most classes ask for postgres:15-alpine, a few
      for 15 or 16-alpine, and silently moving a test onto a different server version is not a
      refactor - it is a change to what is being tested. Keyed by image, so the count is the
      number of DISTINCT images the suite asks for: three today, against ninety-eight before.
    */
    private static final java.util.Map<String, PostgreSQLContainer<?>> CONTAINERS =
        new java.util.HashMap<>();
    private static final java.util.Set<String> MIGRATED = new java.util.HashSet<>();

    private SharedPostgres() { }

    private static synchronized PostgreSQLContainer<?> container(String image) {
        PostgreSQLContainer<?> container = CONTAINERS.get(image);
        if (container == null) {
            container = new PostgreSQLContainer<>(image)
                .withDatabaseName(TEMPLATE)
                .withUsername("test")
                .withPassword("test");
            container.start();
            CONTAINERS.put(image, container);
            /*
              Stopped on a normal exit. Not a @Container field, deliberately: JUnit's extension
              stops that one after EACH class, which is the per-class container this exists to
              remove.
            */
            PostgreSQLContainer<?> started = container;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    started.stop();
                } catch (RuntimeException ignored) {
                    // Nothing useful to do while the JVM is going down.
                }
            }));
        }
        return container;
    }

    private static synchronized void ensureTemplate(String image) {
        if (!MIGRATED.add(image)) return;
        PostgreSQLContainer<?> c = container(image);
        Flyway.configure()
            .dataSource(c.getJdbcUrl(), c.getUsername(), c.getPassword())
            .locations("classpath:db/migrations")
            .load()
            .migrate();
    }

    /**
     * A fresh, fully migrated database for one test class.
     *
     * <p>Named from the class, so a failure names the database it happened in, and dropped first
     * in case a previous run left one behind.
     */
    public static Db databaseFor(Class<?> testClass) {
        return databaseFor(testClass, "postgres:15-alpine");
    }

    /** The same, for a class that asks for a particular server version. */
    public static synchronized Db databaseFor(Class<?> testClass, String image) {
        ensureTemplate(image);
        return make(testClass, image, TEMPLATE);
    }

    /** @param template the database to clone, or null for an empty one. */
    private static synchronized Db make(Class<?> testClass, String image, String template) {
        PostgreSQLContainer<?> c = container(image);
        String name = "t_" + testClass.getSimpleName().toLowerCase(Locale.ROOT);
        if (name.length() > 60) name = name.substring(0, 60);

        try (Connection admin = DriverManager.getConnection(
                c.getJdbcUrl(), c.getUsername(), c.getPassword());
             Statement st = admin.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + name);
            /*
              TEMPLATE, not a migration replay. Postgres refuses to copy a template that has
              other sessions on it, which is why nothing but this method ever connects to the
              template database.
            */
            st.execute("CREATE DATABASE " + name
                     + (template == null ? "" : " TEMPLATE " + template));
        } catch (SQLException e) {
            throw new IllegalStateException("could not create a test database for "
                                          + testClass.getSimpleName(), e);
        }
        return new Db(c, name);
    }

    /**
     * An EMPTY database, for a class that tests the migrations themselves.
     *
     * <p>Most classes want the schema already there, which is what {@link #databaseFor} gives
     * them. A migration test wants the opposite: it applies migrations itself, to a chosen
     * version, and asserts what each one did. Handing it the migrated template makes it assert
     * against work that was already finished - "phase 2 must not have run yet" fails because it
     * has.
     *
     * <p>Still inside the one shared container, so this costs a database rather than a container.
     */
    public static synchronized Db emptyDatabaseFor(Class<?> testClass) {
        return make(testClass, "postgres:15-alpine", null);
    }

    /**
     * Stands in for the container the test classes used to declare.
     *
     * <p>Exactly the six methods they call, so adopting this is a one-line change per class and
     * the setup below it is untouched.
     */
    public static final class Db {
        private final PostgreSQLContainer<?> container;
        private final String database;

        private Db(PostgreSQLContainer<?> container, String database) {
            this.container = container;
            this.database  = database;
        }

        public String getJdbcUrl() {
            return "jdbc:postgresql://" + getHost() + ":" + getMappedPort(5432) + "/" + database;
        }

        public String getUsername()     { return container.getUsername(); }
        public String getPassword()     { return container.getPassword(); }
        public String getDatabaseName() { return database; }
        public String getHost()         { return container.getHost(); }
        public int getMappedPort(int p) { return container.getMappedPort(p); }
        public int getFirstMappedPort() { return container.getFirstMappedPort(); }
    }
}
