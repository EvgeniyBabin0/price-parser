package com.example.priceparser.context.history;

import com.example.priceparser.dto.AnswerPage;
import com.example.priceparser.dto.AnswerQuery;

/** Контракт чтения истории цен; внутреннее устройство БД скрыто. */
public interface PriceHistory {
    AnswerPage find(AnswerQuery query);
}
