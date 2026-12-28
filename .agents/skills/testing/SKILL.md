---
name: testing
description: Используй для JUnit, Mockito, торговых регрессий и интеграции PostgreSQL.
---

- Воспроизведи дефект ближайшим тестом. Запусти mvn -Dtest=TradingLogicTest test с нужным классом, затем mvn -B -ntp verify. Используй spring-boot-starter-test и фиктивные ответы без сети.
- В TradingLogicTest проверь сигнал на префиксе свечей, точное равенство лимиту и значения по обе стороны. В DecisionParserTest проверь обрыв JSON, чужой символ и некорректные числа.
- В TradingSchedulerTest синхронизируй два запуска барьером без sleep. Проверь stop, исключение и повторный старт.
- TradingDatabaseTest и TelegramMenuTest требуют TEST_DB_URL отдельной тестовой БД. Проверь Liquibase, повтор свечи, восстановление PENDING и итоговые строки orders/trades. Для гонок нужны независимые транзакции с видимыми данными. Проверь skipped в Surefire.
