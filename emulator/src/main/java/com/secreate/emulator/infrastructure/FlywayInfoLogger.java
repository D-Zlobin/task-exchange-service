package com.secreate.emulator.infrastructure;

import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class FlywayInfoLogger implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(FlywayInfoLogger.class);

    private final Flyway flyway;

    public FlywayInfoLogger(Flyway flyway) {
        this.flyway = flyway;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (var migration : flyway.info().all()) {
            log.info("Flyway {} {}: state={}, checksum={}",
                    migration.getVersion(), migration.getDescription(),
                    migration.getState(), migration.getChecksum());
        }
        log.info("Flyway schema is up to date, current version: {}", flyway.info().current().getVersion());
    }
}
