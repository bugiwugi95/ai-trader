# Codex для AI Trader

С телефона открой задачу Codex Cloud с этим репозиторием и нужной веткой. На Windows после слияния выполни `git switch main`, затем `git pull --ff-only`, открой Codex из корня проекта в новой сессии. Для инструкций и готовой карты ничего устанавливать не нужно.

[AGENTS.md](../AGENTS.md) содержит список десяти навыков и их назначение. Codex может выбрать навык по описанию. Для явного выбора напиши «$trading-safety проверь повтор заявки после рестарта». Если автопоиск недоступен, напиши «Прочитай AGENTS.md и .agents/skills/trading-safety/SKILL.md и примени к diff». Не прикладывай все инструкции к запросу.

## Карта Java

`git grep -w TradingEngine -- docs/java-graph.txt` показывает зависимости файла и обратные ссылки. Сверяй их с исходниками. Это локальная проекция Graphify по imports, references, implements и extends на имена файлов. Возможны ложные совпадения, пропуски вложенных типов, динамических вызовов и связей Spring. При недоступности инструмента используй `git grep -n -w TradingEngine -- src`.

После добавления, удаления, перемещения типов или изменения зависимостей обнови карту из корня. Требуется [uv](https://docs.astral.sh/uv/getting-started/installation/) (проверен 0.13.9, Windows через `winget install --id astral-sh.uv -e`). Проверь `uv --version`. В новой облачной сессии повтори установку при необходимости. Нужен доступ к Python 3.12 и PyPI. Команды одинаковы в Linux и PowerShell. При ошибке остановись. Каталог .venv-graphify выделен только для графа, sync удаляет лишние пакеты внутри него.

```
uv venv --allow-existing --python 3.12 .venv-graphify
uv pip sync --python .venv-graphify --only-binary :all: --require-hashes scripts/graphify.txt
uv pip check --python .venv-graphify
```

- Linux / Cloud — `.venv-graphify/bin/python scripts/graph.py`
- Windows PowerShell — `.\.venv-graphify\Scripts\python.exe scripts\graph.py`

Проверь `git diff -- docs/java-graph.txt` и включи изменения карты в тот же PR. Генерацию можно выполнять без сети. Скрипт читает Java в src/main/java. Не передавай ему конфигурацию, секреты или внешние документы.

## Происхождение и обновление

- [Graphify](https://github.com/Graphify-Labs/graphify) 0.9.137, пакет graphifyy, Apache-2.0. Используем Python API extract_java с Tree-sitter отдельно от Maven. Штатный `graphify install --project --platform codex` может менять инструкции и добавлять хуки. Здесь его пропускаем, используем проектный SKILL.md без LLM и агентов извлечения. При обновлении изучи изменения API и лицензии, запиши graphifyy==НОВАЯ_ВЕРСИЯ во временный файл graphify.in, выполни `uv pip compile --universal --generate-hashes graphify.in -o scripts/graphify.txt`. Проверь источники, хеши, доступность wheels на обеих ОС и diff карты.
- [Ponytail](https://github.com/DietrichGebert/ponytail/tree/c01848810e995f356b91dfcf5d1d24fa8c5dda67) MIT. Скопированы skills/ponytail/SKILL.md и LICENSE без изменений. При обновлении сравни оба файла с выбранным коммитом и обнови ссылку. Полный Codex-плагин с Node.js-хуками, переключателями режима и командами не установлен. Для Java сначала ищи готовый Spring-компонент и тест. Упрощая решение, сохраняй транзакции и защиту от повторных заявок.

## Проверки

Проверь `java -version` и `mvn -version` (JDK 25, Maven 3.9). Запусти `mvn -B -ntp verify`. Без TEST_DB_URL пропускаются TradingDatabaseTest и TelegramMenuTest. Для них используй отдельную тестовую PostgreSQL 17 по образцу [.github/workflows/ci.yml](../.github/workflows/ci.yml). CI уже компилирует, запускает оба вида тестов и собирает образ. Инструменты агента не нужны в CI или контейнере.

Отдельных проверок стиля, статического анализа, секретов и зависимостей в workflow нет. В настройках GitHub проверь доступность Secret scanning с push protection и Dependabot alerts. Не передавай исходники внешним сканерам. Для пилота на JDK 25 сначала запусти SpotBugs с поддержкой class format 69 в режиме отчёта. PMD частично пересекается с ним. Для правил исходников проверь поддержку синтаксиса Java 25 у PMD и Checkstyle, для Spotless — у выбранного форматтера. Оцени diff без автоисправлений. JaCoCo 0.8.14 поддерживает Java 25, сначала собери базовый отчёт без порога. Эти проверки пока не подключены.
