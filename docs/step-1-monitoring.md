# Шаг 1. Micrometer, Prometheus и Grafana

**Дисциплина:** Управление производительностью приложений  
**Вариант:** 2 — многопоточный парсер цен  
**Исходная версия:** проект по дисциплине «Теория и практика многопоточности».

## 1. Что добавлено

- зависимости spring-boot-starter-actuator и micrometer-registry-prometheus;
- компонент ParserMetrics и инструментирование ParsingService / ParseController;
- endpoint /actuator/prometheus, гистограммы и системные JVM-метрики;
- конфигурация Prometheus, Docker Compose и автоматически загружаемый дашборд Grafana;
- интеграционный тест, сопоставляющий счетчики Micrometer с количеством записей H2.

## 2. Запуск приложения

Откройте проект с pom.xml в IntelliJ IDEA, импортируйте Maven и запустите
PriceParserApplication. Нужна JDK 17 или новее. Для повторения контрольного
эксперимента перед запуском укажите Program arguments:

```text
--parser.seed-demo-urls=false --parser.schedule-initial-delay=1h
```

Это отключает автоматическое заполнение демо-ссылок и откладывает
планировщик, чтобы не искажать счётчики ручного контрольного запроса.
Приложение использует H2 in-memory: при новом запуске база пуста.
Для обычной работы удалите аргументы.

Альтернативный запуск из PowerShell в корне проекта:

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--parser.seed-demo-urls=false --parser.schedule-initial-delay=1h"
```

Проверить: http://localhost:8080/actuator/health (UP).

## 3. Контрольный запрос в отдельном PowerShell

```powershell
$body = @{
    urls = @(
        "http://localhost:8080/demo-shop/products/1",
        "http://localhost:8080/demo-shop/products/2",
        "http://localhost:8080/demo-shop/no-price",
        "not a url"
    )
} | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/parse -ContentType 'application/json' -Body $body | ConvertTo-Json -Depth 6
```

Проверить ответы SUCCESS (2), FAILED (1), REJECTED (1).
Проверить http://localhost:8080/answer?latestOnly=false.
В H2 Console (http://localhost:8080/h2-console) JDBC URL:
jdbc:h2:mem:pricedb; пользователь sa, пароль пустой:

```sql
SELECT COUNT(*) FROM PRICE_RECORD;
```

На чистом запуске после одного запроса ожидается 2.

Экспорт метрик:
```powershell
(Invoke-WebRequest http://localhost:8080/actuator/prometheus).Content -split "`n" | Select-String '^price_parser_(parses_total|db_records_total|rejected_total|duration_seconds_(count|sum)|stage_seconds_count)'
```

Полный список: http://localhost:8080/actuator/prometheus.

| Метрика Prometheus | Значение |
|---|---|
| price_parser_parses_total{outcome="success"} | Завершился успешно, включая сохранение в БД |
| price_parser_parses_total{outcome="failed"} | Завершился с ошибкой |
| price_parser_parses_total{outcome="skipped"} | Ссылка уже обрабатывается; пропуск не считается ошибкой |
| price_parser_rejected_total | Некорректные URL, не переданные рабочим потокам |
| price_parser_timeouts_total | Таймаут ожидания ответа; задача может завершиться позже |
| price_parser_db_records_total | Успешные INSERT в H2 с момента запуска |
| price_parser_duration_seconds_count / sum / max | Число, сумма длительностей и максимум таймера работы (секунды) |
| price_parser_stage_seconds_count / sum | Число и сумма длительностей отдельных этапов |
| price_parser_executor_active / queue / pool | Активные потоки, очередь, размер пула |

Этапы: host_wait (ожидание разрешения семафора), fetch (HTTP),
extract (разбор HTML), persist (запись в БД, включая транзакцию).
Этапы измеряются и при завершении этапа исключением. Общее время
измеряется с начала выполнения parseOne (без времени ожидания в очереди);
пропуски не включаются в таймер. HTTP-таймер отражает время всего веб-запроса.
Таймаут ожидания не отменяет worker и учитывается отдельно от его итогового
статуса. Число сохранённых записей увеличивается только после успешного
завершения транзакции. Теги ограничены фиксированным набором значений,
URL и текст ошибки не используются в метриках.

## 4. Prometheus и Grafana (Docker Desktop)

Запустите Docker Desktop, пока приложение работает на порту 8080.
Из корня проекта в отдельном PowerShell:

```powershell
docker compose up -d
docker compose ps
```

1. http://localhost:9090/targets — цель price-parser должна иметь статус UP.
2. http://localhost:9090/query — для проверки введите PromQL:

```promql
price_parser_parses_total
price_parser_db_records_total
price_parser_duration_seconds_sum / price_parser_duration_seconds_count
```

Каждое выражение выполняется отдельно. Среднее время измеряется в секундах;
нулевой счётчик может дать NaN, пока ни одной задачи не выполнялось.

3. http://localhost:3000 — Grafana, локальный пользователь admin/admin
   (при первом входе может потребоваться смена пароля).
4. Dashboards → Price Parser → Price Parser — производительность.

Дашборд автоматически подключается к Prometheus. Для наполнения временных
рядов можно повторять контрольный запрос несколько раз с интервалами:

```powershell
1..8 | ForEach-Object {
    Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/parse -ContentType 'application/json' -Body $body | Out-Null
    Start-Sleep -Seconds 5
}
```

Панели средних и p95 считают показатели за последние 60 секунд,
счётчики накопительные. Данные не следует интерпретировать как полноценный
нагрузочный тест JMeter: это проверка инструментирования.

Для отчёта сохраните собственные скриншоты:
- /actuator/prometheus с пользовательскими метриками;
- Prometheus Targets со статусом UP;
- Grafana — графики длительности, успешных/ошибочных задач и записей в базе,
  а также графики пула, JVM memory, GC, CPU;
- при необходимости запрос SELECT COUNT(*) в H2 Console.

Остановка контейнеров: docker compose down. Данные Prometheus и Grafana
сохраняются в volumes для последующего анализа.

## 5. Контрольный результат в среде разработки

Выполнен реальный контрольный запуск приложения на Linux, Java 21,
-Xms128m -Xmx512m, порт 18080, с отключёнными демо-ссылками и
отложенным планировщиком. Все Java-исходники приложения скомпилированы
с target Java 17 компилятором Eclipse Compiler for Java. Приложение было
запущено с библиотеками Spring Boot из исходного архива и добавленными
библиотеками Actuator, Micrometer и Prometheus registry.

Дополнительно исходники тестов скомпилированы ECJ и запущены JUnit Platform
Console Launcher: 38 тестов из 38 успешно, 0 ошибок, 0 пропусков. Полный
Maven lifecycle в этой среде не запускался из-за недоступности Maven
Central для Java-процесса; на компьютере с JDK и Maven Wrapper
проверка выполняется командой `.\mvnw.cmd test`.

Результаты контрольной проверки:
- SUCCESS: 2, FAILED: 1, REJECTED: 1, SKIPPED: 0;
- price_parser_db_records_total: 2;
- /answer?latestOnly=false: totalElements = 2;
- среднее время успешной обработки: 1.223040649 / 2 = 0.6115203245 с;
- длительность одной ошибочной обработки: 0.402291048 с.

Такие времена получены на небольшом контрольном запросе в начале работы
приложения; они не являются репрезентативным результатом нагрузочного
тестирования. Повторяемые замеры до/после предстоит провести отдельно.

Исходные данные проверки:
- evidence-step-1/prometheus-before.txt и prometheus-after.txt — фактический экспорт;
- evidence-step-1/parse-response.json — фактический ответ POST;
- evidence-step-1/answer.json — фактический ответ GET /answer.

Конфигурация Prometheus проверена с помощью promtool версии 3.5.0.
Также запущен отдельный экземпляр Prometheus 3.5.0: в локальной копии
конфигурации адрес источника заменён на 127.0.0.1:18080 (вместо адреса
Docker host.docker.internal:8080). Цель UP, проверены PromQL-запросы,
значения соответствовали ответу API. Фактические ответы Prometheus сохранены
в evidence-step-1/prometheus-queries.json.

Для проверки на компьютере с Docker используется штатная конфигурация
из репозитория.

Grafana 12.1.1 также реально запущена в локальной среде разработки.
В копии её конфигурации для нативного запуска указан адрес локального
Prometheus (127.0.0.1:19090) и локальный путь к дашборду. Подтверждена
автоматическая загрузка 10 панелей. Для графиков выполнено 10
последовательных запросов (два успешных URL и одна страница без цены
в каждом запросе, интервал около трёх секунд): 20 SUCCESS, 10 FAILED,
20 записей H2. Фактический скриншот всех панелей сохранён в
evidence-step-1/grafana-overview.png, ответ API с конфигурацией
дашборда — в grafana-dashboard-response.json. Время на скриншоте
соответствует этому отдельному запуску, а не первому контрольному запросу.
Это демонстрация мониторинга, не сравнительный нагрузочный эксперимент.
Контейнерный запуск Docker Compose ещё следует проверить на компьютере
пользователя; нативные Prometheus и Grafana проверены.
