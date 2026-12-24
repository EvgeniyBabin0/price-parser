# Итоговая проверка, алгоритмическая сложность и bounded contexts

## 1. Actuator: локальный диагностический профиль

Основной режим (как в экспериментах JMeter/Prometheus) по-прежнему открывает
`health,info,metrics,prometheus`. Thread Dump потенциально содержит внутренние
данные процесса; поэтому добавлен профиль `local-diagnostics`, который открывает
также `threaddump` и привязывает HTTP-сервер к 127.0.0.1.

В PowerShell из корня проекта (остановить предыдущий запуск на 8080):

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--spring.profiles.active=local-diagnostics --parser.seed-demo-urls=false --parser.schedule-initial-delay=1h" "-Dspring-boot.run.jvmArguments=-Xms128m -Xmx512m -XX:+UseG1GC"
```

Проверить в браузере или отдельном окне PowerShell:

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
Invoke-RestMethod http://localhost:8080/actuator/info
Invoke-RestMethod http://localhost:8080/actuator/metrics
Invoke-RestMethod http://localhost:8080/actuator/prometheus | Select-Object -First 1
Invoke-RestMethod http://localhost:8080/answer
Invoke-RestMethod 'http://localhost:8080/actuator/metrics/http.server.requests?tag=uri:/answer'
$body = @{ urls = @('http://127.0.0.1:8080/demo-shop/products/1') } | ConvertTo-Json
Invoke-RestMethod -Uri http://localhost:8080/api/parse -Method Post -ContentType 'application/json' -Body $body
$dump = Invoke-RestMethod http://localhost:8080/actuator/threaddump
$dump.threads | Where-Object {$_.threadName -like 'parser-worker-*'} | Select-Object threadName,threadState
```

`health` сообщает о состоянии приложения; `info` доступен (без собственных
информационных contributors может возвращать пустой объект); `metrics` содержит
имена метрик. HTTP-таймер показывает COUNT, TOTAL_TIME (с) и MAX (с); среднее
можно вычислить как TOTAL_TIME / COUNT, а P95 берётся из гистограммы Grafana.
В Thread Dump WAITING у свободного worker означает ожидание задачи, а не
сам по себе deadlock. Анализировать следует стек, а не только состояние.

Сохранить скриншоты `health`, `info`, `metrics`, `http.server.requests` и
`threaddump` для защиты на своём компьютере. При завершении диагностики
перезапустить приложение без `local-diagnostics`: привязка к loopback может
мешать Prometheus из Docker подключаться к порту хоста.

## 2. Анализ алгоритмической сложности

`n` - число строк истории, `m` - число строк после фильтрации, `k` - размер страницы.

| Участок | До | После / обоснование |
|---|---|---|
| `GET /answer`, сортировка | `findAll()` переносит `n` строк в JVM, фильтрация O(n), сортировка O(m log m) в общем случае; временные данные O(n). | `COUNT` и `WHERE/ORDER BY/OFFSET/FETCH` исполняет H2; в JVM возвращается не более `k` сущностей (k ≤ 100), объём временных объектов O(k) по числу строк страницы. |
| Индекс цены | Сортировка выполнялась в Java. | Композитный индекс `(price,id)` для первого ASC/ASC-окна может дать упорядоченный проход по индексу O(log n + k) при подходящем плане и B-tree. Это не оценка сложности всей операции: `COUNT`, фильтры, большой OFFSET и другие сортировки могут обрабатывать много строк. |
| Повторные запросы | `existsByUrl` вызывался для каждой из `n` входных ссылок, затем вставка новых. | `findRegisteredUrls` получает существующие URL одним SELECT для пакета; `HashSet.add/contains` ожидаемо O(1), весь проход O(n) в среднем; вставки новых ссылок остаются отдельными. В `ParseResultWriter` прямой UPDATE вместо чтения сущности + изменения. Классического lazy-N+1 по JPA-связям нет. |
| Дедупликация и лимиты | `ConcurrentHashMap` уже использовался. | Сохранены `ConcurrentHashMap.newKeySet()` для атомарного добавления URL и `computeIfAbsent` для семафора каждого хоста. Поиск/добавление ожидаемо O(1) при нормальном распределении хешей, в отличие от O(n) в списке. В отличие от глобально синхронизированной Map, конкурирующие операции по разным ключам не обязаны удерживать один общий монитор. Сложность зависит от коллизий; ожидание семафора не исчезло. |

Пример: при 10 000 строках и размере страницы 20 исходная версия загружала
в JVM всю историю, новая возвращает 20 записей и одно число COUNT. Это до
500 раз меньше строк истории, передаваемых в память приложения, а не
гарантированное 500-кратное ускорение. Фактический замер JMeter: 40 -> 2 мс.

Проверка индексов на своей H2 Console (JDBC `jdbc:h2:mem:pricedb`, `sa`, пароль пуст):

```sql
SELECT INDEX_NAME, COLUMN_NAME, ORDINAL_POSITION
FROM INFORMATION_SCHEMA.INDEX_COLUMNS
WHERE TABLE_NAME = 'PRICE_RECORD'
ORDER BY INDEX_NAME, ORDINAL_POSITION;

EXPLAIN SELECT * FROM PRICE_RECORD
ORDER BY PRICE ASC, ID ASC FETCH FIRST 20 ROWS ONLY;
```

В контрольном запуске на чистой базе обнаружены четыре индекса,
включая IDX_PRICE_RECORD_PRICE_ID; EXPLAIN для указанного запроса содержит
`/* PUBLIC.IDX_PRICE_RECORD_PRICE_ID */` и `/* index sorted */`.
Данный план подтверждает выбор индекса в этом сценарии, но не ускорение всех
SQL-запросов.

## 3. Bounded contexts (границы бизнес-контекстов)

В учебном проекте выполнено логическое разделение в рамках одного Spring Boot
приложения. В `com.example.priceparser.context` выделены контракты:

| Контекст | Контракты | Ответственность и данные |
|---|---|---|
| Tracking | `UrlCatalog`, `UrlStatusUpdates`, `TrackedUrlView` | Нормализация и регистрация ссылок, состояние последней проверки; таблица `tracked_url`. |
| Parsing | `ParsingOperations` | Планирование и параллельная обработка, HTTP, выделенный пул, семафоры, получение неизменяемого `ExtractedProduct`; не обращается к репозиториям. |
| History | `PriceResultStore`, `PriceHistory` | Фиксация результатов, запросы истории, сортировка и пагинация; таблица `price_record`. |

`ParseController` использует `UrlCatalog` и `ParsingOperations`, планировщик
получает список URL через `UrlCatalog`; `ParsingService` фиксирует результат через
`PriceResultStore`. `ParseResultWriter` передаёт обновление состояния ссылки
владельцу через `UrlStatusUpdates`, а `AnswerController` читает историю через
`PriceHistory`. Возвращаемый `TrackedUrlView` сохраняет прежний JSON без передачи
наружу JPA-сущности. `@Transactional` в `ParseResultWriter` и `MANDATORY` внутри
`UrlStatusUpdates` обеспечивают одну локальную транзакцию для записи цены и
обновления состояния. Обработка HTML и метрики остаются прежними.

```mermaid
flowchart LR
    API[HTTP API / планировщик] --> T[Tracking: UrlCatalog]
    API --> P[Parsing: ParsingOperations]
    P --> H[History: PriceResultStore]
    H -->|UrlStatusUpdates| T
    A[GET /answer] -->|PriceHistory| H
    T --> TD[(tracked_url)]
    H --> HD[(price_record)]
    P -.-> O[Micrometer / OpenTelemetry]
```

Границы оформлены интерфейсами и DTO, но сервисы остаются в одном процессе
и используют одну физическую H2. Независимое развертывание, отдельные БД и
межсервисная REST/брокерная связь не реализованы. При выделении микросервисов
в будущем потребуется заменить локальные контракты адаптерами RPC/событий,
а общую транзакцию - согласованной доставкой событий (outbox/idempotency).
Jaeger в текущей работе показывает трассировку HTTP, JDBC и рабочих потоков
одной JVM. Отдельные межсервисные замеры не выполнялись.

## 4. Исходные измерения GC

Из `gc-jmeter-before.log` и `gc-jmeter-after.log` посчитаны завершённые
записи `[gc] GC(...) Pause Young/Full ... ms`, а продолжительность - по
последней строке журнала (uptime JVM).

| Показатель | До | После |
|---|---:|---:|
| Длительность сессии, с | 1999,108 | 1403,071 |
| Young GC | 53 | 20 |
| Full GC | 0 | 0 |
| Сумма пауз Young GC, мс | 173,551 | 88,591 |
| Young GC в минуту | 1,59 | 0,86 |
| Максимальная пауза, мс | 7,918 | 8,626 |

В полном `gc-baseline.log`: 39 Young GC и 1 Full GC, длительность 2769,996 с;
скриншот исходного наблюдения был сделан раньше (31 Young GC).
Логи включают всё время работы JVM и не ограничены одинаковым интервалом
JMeter, поэтому частота GC является описательным наблюдением, не доказательством
причинности. Максимальная пауза после не уменьшилась. В JMH одинаковая партия
HTML выделяет на 44-45% меньше B/op, что непосредственно подтверждает сокращение
аллокаций; это не равнозначно улучшению всех GC-метрик.

JMeter/JMH/GC измерены до итогового выделения Java-контрактов и диагностического
профиля. Их нельзя выдавать за повторное нагрузочное тестирование финальной сборки.

## 5. Итоговая проверка

Скомпилированы исходники и тесты с Java 21 (`--release 17`), запущен JUnit Platform: 44 теста успешно, 0 ошибок, 0 пропусков. Подтверждены 404 для Thread Dump в обычном режиме, 200 в локальном профиле, HTTP-метрики, рабочие потоки, индексы и EXPLAIN. Фактический вывод - `final-verification.txt`. Нагрузочные тесты после рефакторинга контрактов не повторялись.
