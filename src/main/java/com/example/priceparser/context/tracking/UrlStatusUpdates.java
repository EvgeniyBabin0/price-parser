package com.example.priceparser.context.tracking;

import com.example.priceparser.model.ParseStatus;
import java.time.Instant;

/** Контракт записи результата проверки. В монолите участвует в транзакции вызывающего сервиса. */
public interface UrlStatusUpdates {
    void markChecked(String url, ParseStatus status, String error, Instant checkedAt);
}
