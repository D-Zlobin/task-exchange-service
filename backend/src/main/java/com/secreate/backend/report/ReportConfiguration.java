package com.secreate.backend.report;

import com.secreate.backend.report.persistence.ExecutionReportRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Проводка отчёта фактического успеха: репозиторий и сервис поверх
 * JdbcTemplate автоконфигурации Spring Boot. Сервис экспонируется как
 * ActualSuccessQuery для dashboard WP-04-03 — единый критерий актуального
 * успеха без параллельной отчётной логики. Контроллер регистрируется
 * component-scan.
 */
@Configuration
public class ReportConfiguration {

    @Bean
    public ExecutionReportRepository executionReportRepository(JdbcTemplate jdbcTemplate) {
        return new ExecutionReportRepository(jdbcTemplate);
    }

    @Bean
    public ExecutionReportService executionReportService(ExecutionReportRepository repository) {
        return new ExecutionReportService(repository);
    }
}
