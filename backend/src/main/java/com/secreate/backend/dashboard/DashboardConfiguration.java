package com.secreate.backend.dashboard;

import com.secreate.backend.report.ActualSuccessQuery;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Проводка сводной панели: read-only сервис поверх JdbcTemplate
 * автоконфигурации Spring Boot. Реализация ActualSuccessQuery поставляется
 * пакетом report (WP-04-02) и подхватывается здесь без изменений кода
 * панели; до её появления контекст поднимается, а endpoint отвечает явной
 * ошибкой конфигурации.
 */
@Configuration
public class DashboardConfiguration {

    @Bean
    public DashboardRepository dashboardRepository(JdbcTemplate jdbcTemplate) {
        return new DashboardRepository(jdbcTemplate);
    }

    @Bean
    public DashboardService dashboardService(DashboardRepository repository,
                                             ObjectProvider<ActualSuccessQuery> actualSuccessQuery) {
        return new DashboardService(repository, actualSuccessQuery);
    }

    @Bean
    public DashboardController dashboardController(DashboardService service) {
        return new DashboardController(service);
    }
}
