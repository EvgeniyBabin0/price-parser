package com.example.priceparser.tracing;

import com.example.priceparser.metrics.ParserMetrics.Stage;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Дополняет автоматическую HTTP/JDBC-инструментацию Java Agent собственными спанами.
 * Без агента OpenTelemetry API работает как no-op, обычный запуск не требует Jaeger.
 */
public final class ParserTracing {
    private static final Logger log = LoggerFactory.getLogger(ParserTracing.class);
    private static final Tracer TRACER = GlobalOpenTelemetry.getTracer("price-parser");

    private ParserTracing() {}

    public static Span batch(int size) {
        return TRACER.spanBuilder("parser.batch")
                .setAttribute("parser.batch.size", (long) size)
                .startSpan();
    }

    public static Span page() {
        return TRACER.spanBuilder("parser.page")
                .setAttribute("thread.name", Thread.currentThread().getName())
                .startSpan();
    }

    public static Span stage(Stage stage) {
        return TRACER.spanBuilder("parser." + stage.name().toLowerCase(Locale.ROOT))
                .setAttribute("parser.stage", stage.name().toLowerCase(Locale.ROOT))
                .setAttribute("thread.name", Thread.currentThread().getName())
                .startSpan();
    }

    public static void error(Span span, Throwable error) {
        span.setStatus(StatusCode.ERROR);
        // Тип исключения помогает диагностике; URL и содержимое страниц в атрибуты не записываем.
        span.setAttribute("error.type", error.getClass().getName());
    }

    public static void finishStage(Span span, Stage stage, long startedAt) {
        double durationMs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - startedAt) / 1000.0;
        try {
            if (span.getSpanContext().isSampled()) {
                log.info("parse_stage={} duration_ms={} trace_id={} span_id={} thread={}",
                        stage.name().toLowerCase(Locale.ROOT), durationMs,
                        span.getSpanContext().getTraceId(), span.getSpanContext().getSpanId(),
                        Thread.currentThread().getName());
            }
        } finally {
            span.end();
        }
    }
}
