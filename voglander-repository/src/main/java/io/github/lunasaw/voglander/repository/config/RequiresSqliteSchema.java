package io.github.lunasaw.voglander.repository.config;

import org.springframework.beans.factory.annotation.Autowired;

/** Orders independent startup writes after the base SQLite initializer when it is enabled. */
public interface RequiresSqliteSchema {

    @Autowired(required = false)
    default void awaitBaseSchemaInitialization(SqliteSchemaInitializer initializer) {
        // Resolving the initializer completes its @PostConstruct before this bean can write.
    }
}
