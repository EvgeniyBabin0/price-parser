package com.example.priceparser.service;

import com.example.priceparser.model.TrackedUrl;
import com.example.priceparser.model.ParseStatus;
import com.example.priceparser.context.tracking.TrackedUrlView;
import com.example.priceparser.context.tracking.UrlCatalog;
import com.example.priceparser.context.tracking.UrlStatusUpdates;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.example.priceparser.repository.TrackedUrlRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Optional;

@Service
public class TrackedUrlService implements UrlCatalog, UrlStatusUpdates {

    private final TrackedUrlRepository repository;

    public TrackedUrlService(TrackedUrlRepository repository) {
        this.repository = repository;
    }

    /** Проверяет ссылку и приводит её к ASCII-виду. Пустой результат означает, что ссылка некорректна. */
    public static Optional<String> normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            URI uri = new URI(raw.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String url = uri.toASCIIString();
            boolean valid = (scheme.equals("http") || scheme.equals("https"))
                    && uri.getHost() != null
                    && url.length() <= TrackedUrl.MAX_URL_LENGTH;
            return valid ? Optional.of(url) : Optional.empty();
        } catch (URISyntaxException e) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<String> normalizeUrl(String raw) {
        return normalize(raw);
    }

    @Override
    public void register(String url) {
        if (repository.existsByUrl(url)) {
            return;
        }
        insertIfAbsent(url);
    }

    /** Одна выборка уже зарегистрированных URL вместо проверки существования для каждой ссылки. */
    @Override
    public void registerAll(Collection<String> urls) {
        if (urls.isEmpty()) return;
        Set<String> existing = new HashSet<>(repository.findRegisteredUrls(urls));
        for (String url : urls) {
            if (existing.add(url)) insertIfAbsent(url);
        }
    }

    private void insertIfAbsent(String url) {
        try {
            repository.save(new TrackedUrl(url, Instant.now()));
        } catch (DataIntegrityViolationException ignored) {
            // Параллельный запрос успел добавить ту же ссылку: нужная запись уже есть
        }
    }

    protected List<TrackedUrl> findAll() {
        return repository.findAll();
    }

    @Override
    public List<String> urlsForParsing() {
        return findAll().stream().map(TrackedUrl::getUrl).toList();
    }

    @Override
    public List<TrackedUrlView> list() {
        return findAll().stream().map(url -> new TrackedUrlView(url.getId(), url.getUrl(),
                url.getCreatedAt(), url.getLastStatus(), url.getLastError(), url.getLastCheckedAt())).toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void markChecked(String url, ParseStatus status, String error, Instant checkedAt) {
        String safeError = error == null || error.length() <= TrackedUrl.MAX_ERROR_LENGTH
                ? error : error.substring(0, TrackedUrl.MAX_ERROR_LENGTH);
        repository.updateLastCheck(url, status, safeError, checkedAt);
    }
}
