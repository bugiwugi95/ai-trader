---
name: postgresql
description: Применяй при изменениях Liquibase, JDBC, финансовых записей или SQL.
---

- Добавляй новый changeset в существующий formatted SQL schema.sql. Проверь на пустой и предыдущей схеме, оцени блокировки, резервную копию и восстановление до разрушительных операций.
- Сохрани UNIQUE(portfolio,candle), one_pending и PK trades.order_id. Проверь конфликт двух писателей, откат и атомарность записи исполнения и состояния portfolios.state.
- Для денег используй numeric и BigDecimal с явной шкалой и округлением, проверь JSONB round-trip. Параметризуй JdbcTemplate. Обоснуй индекс планом EXPLAIN на тестовых данных и проверь существующие индексы.
