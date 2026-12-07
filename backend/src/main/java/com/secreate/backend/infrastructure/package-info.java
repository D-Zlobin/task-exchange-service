/**
 * Инфраструктурные основы основного backend: подключение к основной PostgreSQL
 * и проверки готовности сервиса. Конфигурация DataSource и Flyway задаётся
 * через application*.yml и переменные среды MAIN_DB_*; бизнес-логика здесь
 * не размещается.
 */
package com.secreate.backend.infrastructure;
