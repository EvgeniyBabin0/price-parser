package com.example.priceparser.web;

import com.example.priceparser.dto.ParseRequest;
import com.example.priceparser.dto.ParseResult;
import com.example.priceparser.dto.ParserStatus;
import com.example.priceparser.dto.ResultLogEntry;
import com.example.priceparser.context.tracking.TrackedUrlView;
import com.example.priceparser.context.tracking.UrlCatalog;
import com.example.priceparser.context.parsing.ParsingOperations;
import com.example.priceparser.metrics.ParserMetrics;
import com.example.priceparser.service.ResultFileLog;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

@RestController
@RequestMapping("/api")
public class ParseController {

    private final UrlCatalog trackedUrls;
    private final ParsingOperations parsingService;
    private final ResultFileLog fileLog;
    private final ParserMetrics metrics;

    public ParseController(UrlCatalog trackedUrls, ParsingOperations parsingService, ResultFileLog fileLog, ParserMetrics metrics) {
        this.trackedUrls = trackedUrls;
        this.parsingService = parsingService;
        this.fileLog = fileLog;
        this.metrics = metrics;
    }

    /** Ставит ссылки на отслеживание, сразу обходит их параллельно и возвращает результат по каждой. */
    @PostMapping("/parse")
    public CompletableFuture<List<ParseResult>> parse(@Valid @RequestBody ParseRequest request) {
        Set<String> accepted = new LinkedHashSet<>();
        List<ParseResult> results = new ArrayList<>();
        for (String raw : request.urls()) {
            Optional<String> url = trackedUrls.normalizeUrl(raw);
            if (url.isPresent()) {
                accepted.add(url.get());
            } else {
                metrics.recordRejected();
                results.add(ParseResult.rejected(raw));
            }
        }
        trackedUrls.registerAll(accepted);
        return parsingService.parseAllAsync(accepted).thenApply(parsed -> {
            results.addAll(parsed);
            return results;
        });
    }

    /** Отслеживаемые ссылки с итогом последней проверки, включая ошибки. */
    @GetMapping("/urls")
    public List<TrackedUrlView> urls() {
        return trackedUrls.list();
    }

    /** Последние записи файла результатов, сначала самые новые. */
    @GetMapping("/results-file")
    public List<ResultLogEntry> resultsFile(@RequestParam(defaultValue = "20") @Min(1) @Max(1000) int limit) {
        return fileLog.readLast(limit);
    }

    @GetMapping("/status")
    public ParserStatus status() {
        return parsingService.status();
    }
}
