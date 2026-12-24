package com.example.priceparser.context.history;

import com.example.priceparser.dto.AnswerItem;
import com.example.priceparser.parser.ExtractedProduct;

/** Контракт фиксации результата парсинга. Принимает неизменяемые данные, а не JPA-сущности. */
public interface PriceResultStore {
    AnswerItem saveSuccess(String url, ExtractedProduct product, String threadName);
    void saveFailure(String url, String error);
}
