# Источники Trading Skills

Ссылки зафиксированы на проверенных коммитах. Для ta4j использован тег релиза 0.32.0. Файлы изучены как описания методов. Тексты навыков и реализация Java написаны самостоятельно. Код, промпты, наборы данных и зависимости upstream не включены. В частности, из Freqtrade использована идея проверки смещения на будущих данных.

| Проект и файл | Коммит | Лицензия | Что применено |
|---|---|---|---|
| [TradingAgents · SKILL.md](https://github.com/TauricResearch/TradingAgents/blob/d25ed9596a620534371509bad36966af32d732e0/specs/skills/risk-assessment/SKILL.md) | `d25ed9596a62` | [Apache-2.0](https://github.com/TauricResearch/TradingAgents/blob/d25ed9596a620534371509bad36966af32d732e0/LICENSE) | Разделение исторического риска и сценария ухудшения, условия опровержения. |
| [FinRobot · analyzer.py](https://github.com/AI4Finance-Foundation/FinRobot/blob/6b1a4f7588b9ce32aecd4bdd454f9d73c6b9b44e/finrobot_autogen/finrobot/functional/analyzer.py) | `6b1a4f7588b9` | [Apache-2.0](https://github.com/AI4Finance-Foundation/FinRobot/blob/6b1a4f7588b9ce32aecd4bdd454f9d73c6b9b44e/LICENSE) | Разделение исходных данных, вычислений и аналитического заключения. Финансовая отчётность в SBER-потоке отсутствует. |
| [freqtrade · lookahead-analysis.md](https://github.com/freqtrade/freqtrade/blob/fd9507962be699bd37c31e6c92c92d4c4b40579d/docs/lookahead-analysis.md) | `fd9507962be6` | [GPL v3](https://github.com/freqtrade/freqtrade/blob/fd9507962be699bd37c31e6c92c92d4c4b40579d/LICENSE) | Повтор на префиксе и проверка доступности признака на момент решения. |
| [Lean · MaximumDrawdownPercentPortfolio.cs](https://github.com/QuantConnect/Lean/blob/8f78048475d31ec59978aa93dd9a887ff1fe1fe4/Algorithm.Framework/Risk/MaximumDrawdownPercentPortfolio.cs) | `8f78048475d3` | [Apache-2.0](https://github.com/QuantConnect/Lean/blob/8f78048475d31ec59978aa93dd9a887ff1fe1fe4/LICENSE) | Независимый контроль портфельной просадки и защитного выхода. |
| [qlib · base.py](https://github.com/microsoft/qlib/blob/8a165037314818e6d6b93dc165841e5582063a74/qlib/contrib/rolling/base.py) | `8a1650373148` | [MIT](https://github.com/microsoft/qlib/blob/8a165037314818e6d6b93dc165841e5582063a74/LICENSE) | Хронологическое расширение обучающей выборки и повторная проверка. |
| [financial-services · SKILL.md](https://github.com/anthropics/financial-services/blob/18162e3e891fc005e5e44523e392e73a1a202da8/plugins/vertical-plugins/equity-research/skills/morning-note/SKILL.md) | `18162e3e891f` | [Apache-2.0](https://github.com/anthropics/financial-services/blob/18162e3e891fc005e5e44523e392e73a1a202da8/LICENSE) | Структура плана сессии. Новостные и фундаментальные поля исключены. |
| [agents · SKILL.md](https://github.com/wshobson/agents/blob/6bd882757248cbe78282d8625b61fec169bf3045/plugins/quantitative-trading/skills/backtesting-frameworks/SKILL.md) | `6bd882757248` | [MIT](https://github.com/wshobson/agents/blob/6bd882757248cbe78282d8625b61fec169bf3045/LICENSE) | Смещения выборки, издержки и чувствительность к параметрам. |
| [ta4j · BarSeriesManager.java](https://github.com/ta4j/ta4j/blob/356b0bb9e2ab6c61a66ac3bf5e475dafdd162df9/ta4j-core/src/main/java/org/ta4j/core/backtest/BarSeriesManager.java) | `356b0bb9e2ab` | [MIT](https://github.com/ta4j/ta4j/blob/356b0bb9e2ab6c61a66ac3bf5e475dafdd162df9/license-header.txt) | Момент исполнения на следующем открытии, альтернативные индикаторы. |

## ta4j

Проверены [релиз](https://github.com/ta4j/ta4j/releases/tag/0.32.0), [артефакт Maven Central](https://repo.maven.apache.org/maven2/org/ta4j/ta4j-core/0.32.0/), [RSIIndicator](https://github.com/ta4j/ta4j/blob/356b0bb9e2ab6c61a66ac3bf5e475dafdd162df9/ta4j-core/src/main/java/org/ta4j/core/indicators/RSIIndicator.java), [MovingMomentumStrategy](https://github.com/ta4j/ta4j/blob/356b0bb9e2ab6c61a66ac3bf5e475dafdd162df9/ta4j-examples/src/main/java/ta4jexamples/strategies/MovingMomentumStrategy.java) и [каталог примеров](https://github.com/ta4j/ta4j/tree/356b0bb9e2ab6c61a66ac3bf5e475dafdd162df9/ta4j-examples/src/main/java/ta4jexamples/strategies).

В отдельном временном Maven-проекте ta4j-core 0.32.0 скомпилировался в составе пробы и выполнил расчёты на JDK 25.0.5.1. В classpath также вошли slf4j-api 2.0.18, commons-math3 3.6.1, gson 2.14.0 и error_prone_annotations 2.48.0. В pom.xml AI Trader изменений нет.

Доступны EMA, MACD, RSI, Stochastic RSI, ADX и другие индикаторы. Примеры включают MovingMomentum, RSI2, ADX и CCI Correction. BarSeriesManager по умолчанию использует следующее открытие и нулевые издержки, позволяет передавать модели расходов и исполнения. Есть StrategyWalkForwardExecutor и расширяющиеся окна. Для интеграции потребовалось бы проверить адаптер лотов, лимиты RiskService, приоритет стопа, модель комиссий и границы сессий.

### Контрольная проба

Один запуск на вариант, отдельные процессы с `-Xms32m -Xmx192m -XX:+UseSerialGC`. Все четыре цены равны `300 + 0.02*i + 4*Math.sin(0.27*i)`, i начинается с нуля, объём 10, период 15 минут. Для проекта применён TechnicalIndicators.of на последних 128 закрытиях, для ta4j — BaseBarSeriesBuilder с withMaxBarCount(128), ClosePriceIndicator, MACDIndicator(12,26), getSignalLine(9), RSIIndicator(14). Расчёт с 35-й свечи. VmHWM прочитан из /proc/self/status.

| На 128-й свече | AI Trader | ta4j |
|---|---:|---:|
| EMA12 | 304.359436 | 304.359436 |
| EMA26 | 303.378605 | 303.379960 |
| MACD | 0.980831 | 0.979476 |
| Сигнальная линия | 0.837637 | 0.835644 |
| RSI14 | 72.069434 | 51.520461 |
| Пиковый RSS, КиБ | 49372 | 56376 |
| Пиковый RSS на 5000 свечах, КиБ | 50668 | 71372 |

Наш RSI суммирует изменения последнего окна. В ta4j используется MMAIndicator для прибылей и потерь. При верхней границе 70 это различие меняет прохождение фильтра ALGO. Для EMA важны также инициализация и сохранение состояния между окнами. RSS включает JVM и загрузку классов. Это разовая оценка, точный вклад библиотеки и производительность в Render не измерялись.

Решение — сохранить текущие расчёты. Поводом для повторного рассмотрения станет конкретный недостающий индикатор или модель исполнения с проверяемым преимуществом.
