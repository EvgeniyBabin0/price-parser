package com.example.priceparser.context.parsing;

import com.example.priceparser.dto.ParseResult;
import com.example.priceparser.dto.ParserStatus;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Публичный контракт контекста парсинга; пул и семафоры не видны вызывающим компонентам. */
public interface ParsingOperations {
    List<ParseResult> parseAll(Collection<String> urls);
    CompletableFuture<List<ParseResult>> parseAllAsync(Collection<String> urls);
    void recordScheduledRun();
    ParserStatus status();
}
