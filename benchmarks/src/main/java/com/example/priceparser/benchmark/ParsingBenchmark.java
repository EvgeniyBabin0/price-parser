package com.example.priceparser.benchmark;

import com.example.priceparser.client.FetchedPage;
import com.example.priceparser.parser.ExtractedProduct;
import com.example.priceparser.parser.PageExtractor;
import org.openjdk.jmh.annotations.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** Сравнивает обработку одной и той же пачки реальным PageExtractor. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Benchmark)
@Threads(1)
@Warmup(iterations = 2, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 3, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 2, jvmArgsAppend = {
        "-Xms128m", "-Xmx512m", "-XX:+UseG1GC",
        "-Djava.util.concurrent.ForkJoinPool.common.parallelism=4"
})
public class ParsingBenchmark {

    @Param({"32", "256"})
    public int batchSize;

    private List<FetchedPage> pages;
    private PageExtractor extractor;

    @Setup(Level.Trial)
    public void setup() {
        extractor = new PageExtractor();
        pages = IntStream.range(0, batchSize)
                .mapToObj(ParsingBenchmark::fixture)
                .toList();

        List<ExtractedProduct> expected = forLoop();
        if (expected.size() != batchSize
                || !expected.equals(stream())
                || !expected.equals(parallelStream())) {
            throw new IllegalStateException("Implementations returned different results");
        }
    }

    @Benchmark
    public List<ExtractedProduct> forLoop() {
        List<ExtractedProduct> result = new ArrayList<>(pages.size());
        for (FetchedPage page : pages) {
            result.add(extractor.extract(page));
        }
        return result;
    }

    @Benchmark
    public List<ExtractedProduct> stream() {
        return pages.stream().map(extractor::extract).toList();
    }

    @Benchmark
    public List<ExtractedProduct> parallelStream() {
        return pages.parallelStream().map(extractor::extract).toList();
    }

    private static FetchedPage fixture(int index) {
        String title = "Товар " + index;
        int price = 1000 + index;
        String html = switch (index % 3) {
            case 0 -> """
                    <html><head><script type="application/ld+json">
                    {"@type":"Product","name":"%s","description":"Описание товара",
                     "offers":{"price":%d,"priceCurrency":"RUB"},
                     "datePublished":"2026-01-01T10:00:00Z"}
                    </script></head><body><h1>%s</h1></body></html>
                    """.formatted(title, price, title);
            case 1 -> """
                    <html><head>
                    <meta property="og:title" content="%s">
                    <meta property="og:description" content="Описание товара">
                    <meta property="product:price:amount" content="%d">
                    <meta property="product:price:currency" content="RUB">
                    <meta property="article:published_time" content="2026-01-01T10:00:00Z">
                    </head><body><h1>%s</h1></body></html>
                    """.formatted(title, price, title);
            default -> """
                    <html><body><h1>%s</h1><p>Описание товара</p>
                    <span class="price">%d ₽</span>
                    <time datetime="2026-01-01T10:00:00Z">Дата</time></body></html>
                    """.formatted(title, price);
        };
        return new FetchedPage("https://benchmark.local/products/" + index,
                html.getBytes(StandardCharsets.UTF_8), "UTF-8", null);
    }
}
