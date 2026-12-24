package com.example.priceparser.context.tracking;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Публичный контракт контекста управления отслеживаемыми ссылками. */
public interface UrlCatalog {
    Optional<String> normalizeUrl(String raw);
    void register(String url);
    void registerAll(Collection<String> urls);
    List<String> urlsForParsing();
    List<TrackedUrlView> list();
}
