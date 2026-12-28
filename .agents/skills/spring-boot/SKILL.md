---
name: spring-boot
description: Применяй при изменении Spring DI, свойств, жизненного цикла или транзакций.
---

- Внедряй зависимости конструктором как в TradingEngine. Сохраняй границы между клиентами, сервисами и JDBC. Сверь TradingProperties с application.properties и .env.example, проверь диапазоны и безопасные значения по умолчанию.
- Проверь вызов @Transactional через Spring proxy, откат при ошибке и границы записи в PortfolioRepository. Не удерживай соединение во время HTTP.
- Сверь @Scheduled и TaskScheduler. Проверь resume на ApplicationReadyEvent, повтор start, stop во время работы, generation старого callback и освобождение busy даже при исключении.
