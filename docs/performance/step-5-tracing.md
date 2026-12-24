# Шаг 5. OpenTelemetry и Jaeger

## Архитектура

- OpenTelemetry Java Agent 2.34.0 автоматически создаёт спаны входящего HTTP, WebClient и JDBC, передаёт W3C Trace Context по HTTP.
- OpenTelemetry API в проекте создаёт спаны бизнес-операций (parser.batch, parser.page и четыре этапа). Контекст партии явно передаётся в собственный ExecutorService; Scope закрывается в том же потоке, где открыт.
- Спаны экспортируются по OTLP/HTTP (protobuf) в Jaeger, локальный порт 4318; UI доступен на 16686.
- Micrometer / Prometheus остаются единственным источником метрик в Grafana. Экспорт дублирующих метрик и логов агентом отключён.
- Лог каждого измеренного этапа содержит parse_stage, duration_ms, trace_id, span_id, thread. Логирование этапов включается при наличии sampled span, поэтому обычный запуск без агента по-прежнему работает автономно.
- URL и текст HTML не добавляются в собственные атрибуты спанов. Автоматическое HTTP-трейсирование может содержать URL; лаборатория работает локально, поэтому не передавайте секреты в URL.
- Jaeger all-in-one хранит трейсы в оперативной памяти. После перезапуска Jaeger их нужно создать заново.

Ожидаемая структура одного запроса (точные имена автоматических спанов зависят от инструментирования):

```text
POST /api/parse         [автоматический HTTP server]
  parser.batch
    parser.page         [parser-worker-1]
      parser.host_wait  [ожидание разрешения Semaphore]
      parser.fetch
        HTTP GET         [автоматический client]
          GET /demo-shop/products/{id}  [HTTP server]
      parser.extract    [Jsoup, JSON-LD]
      parser.persist    [транзакция, INSERT/UPDATE]
        JDBC ...        [автоматические SQL spans]
    parser.page         [parser-worker-2]
      ...
```

При ошибке span этапа отмечается ERROR, тип исключения записывается в атрибут error.type, а последующее сохранение статуса остаётся видимым. Для успешного этапа статус OpenTelemetry UNSET нормален. Партия завершается при получении всех ответов, включая таймауты; если таймаут ответа сработал раньше завершения работы, worker-спан может продолжаться после родительского спана.

## Воспроизведение (Windows PowerShell, корень price-parser2)

1. Остановить обычный Spring Boot через Ctrl+C. Сохранить результаты JMeter, JMH, графики Grafana и GC-логи: результаты этапа 4 измерены без агента.
2. Запустить весь мониторинг:

```powershell
docker compose up -d
docker compose ps
```

3. Загрузить agent в target/otel (не нужно хранить JAR в Git):

```powershell
.\mvnw.cmd org.apache.maven.plugins:maven-dependency-plugin:3.9.0:copy "-Dartifact=io.opentelemetry.javaagent:opentelemetry-javaagent:2.34.0" "-DoutputDirectory=target/otel"
```

4. Запустить Spring Boot с агентом. Конфигурация агента: monitoring/otel/agent.properties. Не использовать clean после скачивания JAR — target будет удалён.

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--parser.seed-demo-urls=false --parser.schedule-initial-delay=1h" "-Dspring-boot.run.jvmArguments=-Xms128m -Xmx512m -XX:+UseG1GC -javaagent:target/otel/opentelemetry-javaagent-2.34.0.jar -Dotel.javaagent.configuration-file=monitoring/otel/agent.properties -Dotel.service.name=price-parser -Dotel.traces.sampler=always_on" 2>&1 | Tee-Object -FilePath .\tracing.log
```

5. В другом PowerShell отправить запрос по локальным страницам:

```powershell
$body = '{"urls":["http://localhost:8080/demo-shop/products/1","http://localhost:8080/demo-shop/products/2","http://localhost:8080/demo-shop/no-price"]}'
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/parse -ContentType 'application/json' -Body $body | ConvertTo-Json -Depth 6
```

Две ссылки должны дать SUCCESS, одна FAILED. Выждать несколько секунд для фонового экспорта спанов. Открыть http://localhost:16686, выбрать Service: price-parser, Lookback: Last Hour и Find Traces. Открыть последний трейc POST /api/parse или parser.batch (после загрузки спанов названия операций могут различаться) и развернуть parser.page. Сохранить скриншот диаграммы и подробностей span.

6. Посмотреть журнал этапов:

```powershell
Select-String -Path .\tracing.log -Pattern 'parse_stage=' | Select-Object -Last 20
```

Сопоставить trace_id с идентификатором в Jaeger. Сохранить скриншот. Не сравнивать результаты производительности с агентом с результатами этапа 4 без агента: трассировка создаёт дополнительную нагрузку.

## Необязательная демонстрация двух процессов JVM

Для отдельного сервиса демо-магазина можно запустить второй экземпляр Spring Boot на порту 8081 с тем же Java Agent и системным свойством -Dotel.service.name=price-parser-demo-shop, отключённым seed и задержкой планировщика на 1h. Лучше запускать последовательно, дождаться полной готовности первого экземпляра. Указать отличающийся файл результатов второго процесса, например --parser.results-file=data/demo-shop-results.jsonl.

В первом приложении POST /api/parse направить URL на localhost:8081/demo-shop/products/1. Трейс должен содержать операции обоих сервисов (через traceparent). Обычная демонстрация на 8080 уже проверяет передачу trace-context через собственный пул и HTTP, но оба маршрута работают в одном процессе.

## Источники

- OpenTelemetry: https://opentelemetry.io/docs/zero-code/java/agent/getting-started/
- Настройка агента: https://opentelemetry.io/docs/zero-code/java/agent/configuration/
- Jaeger: https://www.jaegertracing.io/docs/2.23/getting-started/

