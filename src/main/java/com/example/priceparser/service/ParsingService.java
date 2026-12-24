package com.example.priceparser.service;

import com.example.priceparser.client.FetchedPage;
import com.example.priceparser.context.parsing.ParsingOperations;
import com.example.priceparser.context.history.PriceResultStore;
import com.example.priceparser.client.PageFetchException;
import com.example.priceparser.client.PageFetcher;
import com.example.priceparser.config.ParserProperties;
import com.example.priceparser.dto.ParseResult;
import com.example.priceparser.dto.ParserStatus;
import com.example.priceparser.dto.ResultLogEntry;
import com.example.priceparser.model.ParseStatus;
import com.example.priceparser.metrics.ParserMetrics;
import com.example.priceparser.metrics.ParserMetrics.Outcome;
import com.example.priceparser.metrics.ParserMetrics.Stage;
import com.example.priceparser.parser.ExtractedProduct;
import com.example.priceparser.parser.PageExtractor;
import com.example.priceparser.parser.PageParseException;
import com.example.priceparser.tracing.ParserTracing;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Service
public class ParsingService implements ParsingOperations {

    private static final Logger log = LoggerFactory.getLogger(ParsingService.class);

    private final PageFetcher fetcher;
    private final PageExtractor extractor;
    private final PriceResultStore writer;
    private final ResultFileLog fileLog;
    private final ThreadPoolExecutor executor;
    private final ParserProperties properties;
    private final ParserMetrics metrics;

    /** Ссылки в работе: одну страницу не обрабатывают одновременно планировщик и POST-запрос. */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    /** Ограничение одновременных запросов к одному сайту. */
    private final ConcurrentMap<String, Semaphore> hostLimits = new ConcurrentHashMap<>();

    private final AtomicLong succeeded = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();
    private final AtomicLong scheduledRuns = new AtomicLong();
    private final AtomicReference<Instant> lastScheduledRunAt = new AtomicReference<>();

    public ParsingService(PageFetcher fetcher, PageExtractor extractor, PriceResultStore writer, ResultFileLog fileLog,
                          ThreadPoolExecutor parserExecutor, ParserProperties properties, ParserMetrics metrics) {
        this.fetcher = fetcher;
        this.extractor = extractor;
        this.writer = writer;
        this.fileLog = fileLog;
        this.executor = parserExecutor;
        this.properties = properties;
        this.metrics = metrics;
    }

    /** Запускает обход параллельно и ждёт все результаты. Порядок результатов совпадает с порядком ссылок. */
    @Override
    public List<ParseResult> parseAll(Collection<String> urls) {
        return parseAllAsync(urls).join();
    }

    /** MVC может ждать результат асинхронно, не удерживая servlet-поток на join(). */
    @Override
    public CompletableFuture<List<ParseResult>> parseAllAsync(Collection<String> urls) {
        Span batch = ParserTracing.batch(urls.size());
        try (Scope ignored = batch.makeCurrent()) {
            Context parent = Context.current();
            List<CompletableFuture<ParseResult>> futures = urls.stream()
                    .map(url -> submit(url, parent)).toList();
            return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .thenApply(done -> futures.stream().map(CompletableFuture::join).toList())
                    .whenComplete((results, error) -> {
                        try {
                            if (error != null) {
                                ParserTracing.error(batch, error);
                            } else {
                                long failures = results.stream().filter(r -> r.status() == ParseStatus.FAILED).count();
                                long timeouts = results.stream().filter(r -> r.status() == ParseStatus.TIMEOUT).count();
                                batch.setAttribute("parser.batch.failed", failures);
                                batch.setAttribute("parser.batch.timeouts", timeouts);
                                if (failures + timeouts > 0) batch.setStatus(StatusCode.ERROR);
                            }
                        } finally {
                            batch.end();
                        }
                    });
        } catch (RuntimeException e) {
            ParserTracing.error(batch, e);
            batch.end();
            throw e;
        }
    }

    @Override
    public void recordScheduledRun() {
        scheduledRuns.incrementAndGet();
        lastScheduledRunAt.set(Instant.now());
    }

    @Override
    public ParserStatus status() {
        return new ParserStatus(
                executor.getPoolSize(),
                executor.getActiveCount(),
                executor.getQueue().size(),
                executor.getCompletedTaskCount(),
                succeeded.get(),
                failed.get(),
                skipped.get(),
                scheduledRuns.get(),
                lastScheduledRunAt.get(),
                inFlight.size());
    }

    private CompletableFuture<ParseResult> submit(String url, Context parent) {
        return CompletableFuture
                .supplyAsync(() -> {
                    // Scope открывается и закрывается непосредственно в рабочем потоке.
                    try (Scope ignored = parent.makeCurrent()) {
                        return parseOne(url);
                    }
                }, executor)
                .completeOnTimeout(ParseResult.timedOut(url), properties.taskTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .thenApply(result -> {
                    if (result.status() == ParseStatus.TIMEOUT) metrics.recordTimeout();
                    return result;
                });
    }

    private ParseResult parseOne(String url) {
        Span page = ParserTracing.page();
        try (Scope ignored = page.makeCurrent()) {
            ParseResult result = parseOneInternal(url);
            page.setAttribute("parser.outcome", result.status().name());
            if (result.status() == ParseStatus.FAILED) page.setStatus(StatusCode.ERROR);
            return result;
        } catch (RuntimeException e) {
            ParserTracing.error(page, e);
            throw e;
        } finally {
            page.end();
        }
    }

    private ParseResult parseOneInternal(String url) {
        long startedAt = System.nanoTime();
        if (!inFlight.add(url)) {
            skipped.incrementAndGet();
            metrics.completed(Outcome.SKIPPED, startedAt);
            return ParseResult.skipped(url);
        }
        Outcome outcome = Outcome.FAILED;
        try {
            FetchedPage page = fetchWithHostLimit(url);
            ExtractedProduct product = measure(Stage.EXTRACT, () -> extractor.extract(page));
            ParseResult result = measure(Stage.PERSIST, () -> {
                ParseResult saved = ParseResult.success(
                        url, writer.saveSuccess(url, product, Thread.currentThread().getName()));
                // saveSuccess вызван через Spring-прокси: транзакция уже завершилась.
                metrics.recordCommitted();
                return saved;
            });
            succeeded.incrementAndGet();
            fileLog.append(new ResultLogEntry(Instant.now(), url, ParseStatus.SUCCESS, product.title(), product.price(),
                    product.currency(), null, Thread.currentThread().getName()));
            log.info("Обработана ссылка {}: {} {}", url, product.price(), product.currency());
            outcome = Outcome.SUCCESS;
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail(url, "Обработка прервана");
        } catch (PageFetchException | PageParseException e) {
            return fail(url, e.getMessage());
        } catch (RuntimeException e) {
            log.debug("Ошибка обработки {}", url, e);
            return fail(url, e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            inFlight.remove(url);
            metrics.completed(outcome, startedAt);
        }
    }

    private FetchedPage fetchWithHostLimit(String url) throws InterruptedException {
        Semaphore limit = hostLimits.computeIfAbsent(hostKey(url),
                host -> new Semaphore(properties.maxConcurrentPerHost(), true));
        acquire(limit);
        try {
            return measure(Stage.FETCH, () -> fetcher.fetch(url));
        } finally {
            limit.release();
        }
    }

    private static String hostKey(String url) {
        return URI.create(url).getHost().toLowerCase(Locale.ROOT);
    }

    private ParseResult fail(String url, String error) {
        failed.incrementAndGet();
        log.warn("Не удалось обработать {}: {}", url, error);
        fileLog.append(new ResultLogEntry(Instant.now(), url, ParseStatus.FAILED, null, null, null, error,
                Thread.currentThread().getName()));
        measure(Stage.PERSIST, () -> {
            writer.saveFailure(url, error);
            return null;
        });
        return ParseResult.failed(url, error);
    }

    private void acquire(Semaphore limit) throws InterruptedException {
        long startedAt = System.nanoTime();
        Span span = ParserTracing.stage(Stage.HOST_WAIT);
        try (Scope ignored = span.makeCurrent()) {
            limit.acquire();
        } catch (InterruptedException e) {
            ParserTracing.error(span, e);
            throw e;
        } finally {
            finishStage(span, Stage.HOST_WAIT, startedAt);
        }
    }

    private <T> T measure(Stage stage, Supplier<T> action) {
        long startedAt = System.nanoTime();
        Span span = ParserTracing.stage(stage);
        try (Scope ignored = span.makeCurrent()) {
            return action.get();
        } catch (RuntimeException e) {
            ParserTracing.error(span, e);
            throw e;
        } finally {
            finishStage(span, stage, startedAt);
        }
    }

    private void finishStage(Span span, Stage stage, long startedAt) {
        try {
            metrics.stage(stage, startedAt);
        } finally {
            ParserTracing.finishStage(span, stage, startedAt);
        }
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
            executor.shutdownNow();
        }
    }
}
