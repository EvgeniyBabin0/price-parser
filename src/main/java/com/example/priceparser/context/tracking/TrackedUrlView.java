package com.example.priceparser.context.tracking;

import com.example.priceparser.model.ParseStatus;
import java.time.Instant;

/** DTO каталога: наружу не передаётся JPA-сущность. Поля совпадают с прежним JSON. */
public record TrackedUrlView(Long id, String url, Instant createdAt, ParseStatus lastStatus,
                             String lastError, Instant lastCheckedAt) {}
