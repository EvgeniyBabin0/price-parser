# Парсер цен на товары (вариант 2)

Многопоточный сервис на Spring Boot: принимает ссылки на товары, обходит их параллельно и по расписанию, собирает заголовок, краткое описание, цену и дату публикации, сохраняет всё в H2 и отдаёт через REST.

## Запуск

Нужна JDK 17 или новее.

**В IntelliJ IDEA:** откройте папку проекта, дождитесь импорта Maven и запустите метод `main` в классе `com.example.priceparser.PriceParserApplication`.

**Из консоли:**

```bash
./mvnw spring-boot:run
```

В Windows PowerShell вместо `./mvnw` используйте `.\mvnw.cmd`. Если Java нет в PATH, сначала укажите путь к JDK: `$env:JAVA_HOME="путь\к\jdk"`. Если порт 8080 занят, добавьте `-Dspring-boot.run.arguments=--server.port=8081` и замените порт в примерах ниже.

## Как проверить

**1. Результаты обхода по расписанию.** Через 2 секунды после старта планировщик обойдёт 8 страниц демо-магазина. Откройте в браузере:

http://localhost:8080/answer

В поле `threadName` видно, какой поток пула обработал страницу.

**2. Сортировка, фильтры и пагинация:**

- http://localhost:8080/answer?sortBy=price&direction=asc
- http://localhost:8080/answer?currency=RUB&minPrice=30000&sortBy=title
- http://localhost:8080/answer?q=наушники
- http://localhost:8080/answer?size=3&page=1

**3. Свои ссылки.** Запрос ставит ссылки на отслеживание, сразу обходит их параллельно и возвращает итог по каждой.

Linux, macOS, Git Bash или cmd:

```bash
curl -X POST http://localhost:8080/api/parse -H "Content-Type: application/json" -d "{\"urls\":[\"https://books.toscrape.com/catalogue/a-light-in-the-attic_1000/index.html\",\"http://localhost:8080/demo-shop/products/1\",\"http://localhost:8080/demo-shop/no-price\",\"bad url\"]}"
```

Windows PowerShell (там `curl` — псевдоним другой команды, поэтому пример выше не сработает):

```powershell
$body = '{"urls":["https://books.toscrape.com/catalogue/a-light-in-the-attic_1000/index.html","http://localhost:8080/demo-shop/products/1","http://localhost:8080/demo-shop/no-price","bad url"]}'
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/parse -ContentType 'application/json' -Body $body | ConvertTo-Json -Depth 4
```

В этом примере первые две ссылки вернут `SUCCESS`, страница без цены — `FAILED`, а некорректная ссылка — `REJECTED`. Первой ссылке нужен интернет.


**4. История цены.** Обход повторяется каждые 60 секунд, а цена в демо-магазине при каждом запросе немного меняется. Подождите минуту и откройте:

http://localhost:8080/answer?url=http://localhost:8080/demo-shop/products/1&latestOnly=false

**5. Состояние пула и список ссылок:**

- http://localhost:8080/api/status — потоки, очередь, счётчики и число запусков по расписанию
- http://localhost:8080/api/urls — все ссылки с итогом последней проверки

**6. База данных.** Откройте http://localhost:8080/h2-console и укажите JDBC URL `jdbc:h2:mem:pricedb`, пользователя `sa` и пустой пароль. Таблицы: `PRICE_RECORD` и `TRACKED_URL`.

**7. Файл результатов.** Демон-поток `result-file-writer` пишет каждый результат в `data/parse-results.jsonl` в папке запуска. Файл сохраняется после перезапуска, а последние записи можно посмотреть здесь:

http://localhost:8080/api/results-file?limit=20


## Тесты

```bash
./mvnw test
```

## Архитектура и многопоточность

```text
REST-контроллеры / планировщик
              |
              v
    ParsingService (пул 8 потоков, очередь 200)
              |
      Semaphore на каждый хост
              |
       PageFetcher (WebClient)
              |
       PageExtractor (Jsoup)
              |
       ParseResultWriter (@Transactional) --> H2
              |
       ResultFileLog (очередь + поток записи) --> JSONL
```

- `tracked_url`: уникальная ссылка, дата регистрации и статус последней проверки.
- `price_record`: история успешных парсингов, URL (индексирован), заголовок,
  описание, цена, валюта, дата публикации, время парсинга и имя потока.
- `ConcurrentHashMap` предотвращает одновременную обработку одного URL;
  `Semaphore` ограничивает число запросов к одному хосту.
- `ScheduledExecutorService` выполняет обход с fixed delay.
- Транзакция открывается только на этапе сохранения; HTML скачивается вне БД.

## Управление производительностью — шаг 1

В проект добавлены Spring Boot Actuator, Micrometer и экспорт метрик в Prometheus.
Измеряются время полной обработки URL, отдельные этапы, количество завершившихся
парсингов по результату, число сохранённых записей и загрузка пула.
Код предыдущего проекта не оптимизирован на этом шаге: эта версия — исходный
измеряемый вариант для дальнейшего сравнения.

Подробные инструкции запуска мониторинга, проверки и контрольный результат:
[docs/step-1-monitoring.md](docs/step-1-monitoring.md).

Мониторинг предназначен только для локальной учебной среды (не для публичного
развёртывания без аутентификации). Prometheus и Grafana запускаются отдельно:
```powershell
docker compose up -d
```

## Управление производительностью — шаг 4

После профилирования устранена загрузка полной истории цен через `findAll()`:
`AnswerService` выполняет фильтрацию, сортировку и пагинацию в H2 с Criteria API,
а также отдельный COUNT для метаданных страницы. Добавлены составные индексы
цены и ID, времени парсинга и ID, URL и ID. Последовательное отображение небольшой
страницы в DTO заменяет parallelStream над всей таблицей. Сравнение for, Stream
и parallelStream остаётся в модуле JMH (`benchmarks`); многопоточный парсинг
по-прежнему выполняет выделенный пул. В контроллере используется асинхронное
ожидание, а в записи статуса — UPDATE без предварительного SELECT. HTML-парсер
не повторяет разбор JSON-LD и приоритетных источников.

- [Методика измерений и оптимизации](docs/performance/step-4-optimization.md)
- [Фактические результаты JMH и JMeter](docs/performance/step-4-results.md)
- [SQL для 10 000 тестовых строк](docs/performance/seed.sql)
- [JMH-бенчмарки](benchmarks/README.md)

## Управление производительностью — шаг 5

OpenTelemetry Java Agent автоматически трассирует HTTP-запросы и JDBC, а в
`ParsingService` созданы собственные спаны партии, страницы и этапов HOST_WAIT,
FETCH, EXTRACT, PERSIST. Экспорт OTLP/HTTP направлен в Jaeger (порт 4318).
В консольном журнале этапов выводятся время выполнения и идентификаторы спанов.

`docker compose up -d` поднимает Prometheus, Grafana и Jaeger, интерфейс
Jaeger — http://localhost:16686. Обычный запуск проекта без агента работает
как раньше; трассировка активируется отдельной командой. Полная инструкция:
[docs/performance/step-5-tracing.md](docs/performance/step-5-tracing.md).

## Итоговая диагностика и архитектура

- [Диагностика Actuator, сложность алгоритмов, индексы, bounded contexts и анализ GC](docs/performance/final-diagnostics-and-architecture.md).
- Для проверки Thread Dump активировать профиль `local-diagnostics` (только loopback, см. инструкцию). Для Prometheus/Grafana и обычной работы запускать без профиля.
- Бизнес-контексты выделены через контракты `context/tracking`, `context/parsing`, `context/history`. Приложение остаётся одним Spring Boot процессом; HTTP API и формат JSON сохранены.
- JMeter: `answer-load.jmx`, `parse-load.jmx`, четыре CSV-отчёта до/после; JMH: два CSV; сырьевые GC-логи и лог OpenTelemetry сохранены локально и игнорируются Git.
- Проверка после распаковки: `.\mvnw.cmd test` (Windows) или `./mvnw test` (Linux).
