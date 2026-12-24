package com.example.priceparser.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Метрики без высококардинальных тегов (URL, текст ошибки и имя потока не добавляются). */
@Component
public class ParserMetrics {
    public enum Outcome { SUCCESS, FAILED, SKIPPED }
    public enum Stage { HOST_WAIT, FETCH, EXTRACT, PERSIST }

    private final EnumMap<Outcome, Counter> parses = new EnumMap<>(Outcome.class);
    private final EnumMap<Outcome, Timer> durations = new EnumMap<>(Outcome.class);
    private final EnumMap<Stage, Timer> stages = new EnumMap<>(Stage.class);
    private final Counter databaseRecords;
    private final Counter rejected;
    private final Counter timedOut;

    public ParserMetrics(MeterRegistry registry, ThreadPoolExecutor parserExecutor) {
        for (Outcome outcome : Outcome.values()) {
            String tag = tag(outcome);
            parses.put(outcome, Counter.builder("price.parser.parses")
                    .description("Completed parser executions and deduplication skips")
                    .tag("outcome", tag).register(registry));
            if (outcome != Outcome.SKIPPED) {
                durations.put(outcome, Timer.builder("price.parser.duration")
                        .description("Running parse duration including per-host wait and persistence")
                        .tag("outcome", tag).register(registry));
            }
        }
        for (Stage stage : Stage.values()) {
            stages.put(stage, Timer.builder("price.parser.stage")
                    .description("Duration of an individual parsing stage")
                    .tag("stage", tag(stage)).register(registry));
        }
        databaseRecords = Counter.builder("price.parser.db.records")
                .description("Committed price records since application startup").register(registry);
        rejected = Counter.builder("price.parser.rejected")
                .description("Invalid URL inputs rejected before parsing").register(registry);
        timedOut = Counter.builder("price.parser.timeouts")
                .description("Caller-side parse timeouts; worker may finish later").register(registry);
        Gauge.builder("price.parser.executor.active", parserExecutor, ThreadPoolExecutor::getActiveCount)
                .description("Active parser workers").register(registry);
        Gauge.builder("price.parser.executor.queue", parserExecutor, e -> e.getQueue().size())
                .description("Queued parser tasks").register(registry);
        Gauge.builder("price.parser.executor.pool", parserExecutor, ThreadPoolExecutor::getPoolSize)
                .description("Current parser worker count").register(registry);
    }

    public void completed(Outcome outcome, long startedAt) {
        parses.get(outcome).increment();
        Timer duration = durations.get(outcome);
        if (duration != null) {
            duration.record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        }
    }

    public void stage(Stage stage, long startedAt) {
        stages.get(stage).record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
    }

    public void recordCommitted() { databaseRecords.increment(); }
    public void recordRejected() { rejected.increment(); }
    public void recordTimeout() { timedOut.increment(); }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
