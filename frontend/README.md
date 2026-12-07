# Секрет — основной frontend

Каркас React/TypeScript/Vite для SPA внутренних ролей. Сейчас содержит только
явно обозначенную placeholder-страницу; бизнес-страницы, маршруты и API-клиент
появятся на следующих этапах.

## Команды

```bash
npm ci              # чистая установка зависимостей из lockfile
npm run test -- --run   # Vitest одним прогоном
npm run build       # TypeScript-проверка и production-сборка в dist/
npm run dev         # локальный dev-сервер Vite
```

## Контейнер

Multi-stage `Dockerfile` собирает статические файлы (`dist/`) и отдаёт их
Nginx на порту 80.
