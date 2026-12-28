---
name: deployment
description: Проверяй изменения Dockerfile, Compose, GitHub Actions и эксплуатационные риски.
---

- Сверь .github/workflows/ci.yml с mvn -B -ntp verify на JDK 25 и тестовым PostgreSQL 17. Проверь docker compose config --quiet с тестовыми настройками и docker build -t ai-trader:ci .
- Сохрани .dockerignore с разрешением только JAR, Temurin JRE и UID 10001. Сравни размер образа, RSS с учётом -Xmx192m, пул JDBC и место под логи. Для малого хоста проверь лимиты RAM, персистентность диска и риск сна бесплатного тарифа.
- В изолированном demo проверь pg_isready, успешную миграцию и первый цикл по безопасным логам. Проверь SIGTERM, остановку задач, сохранность тома и reconcile после рестарта. Не деплой в production.
