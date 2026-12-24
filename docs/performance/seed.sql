-- Запускать в свежей БД с отключёнными demo seed и планировщиком.
-- Перед измерением убедиться, что PRICE_RECORD содержит ровно 10 000 строк.
INSERT INTO PRICE_RECORD
    (URL, TITLE, DESCRIPTION, PRICE, CURRENCY, PARSED_AT, THREAD_NAME)
SELECT
    CONCAT('https://benchmark.local/products/', MOD(X - 1, 1000) + 1),
    CONCAT('Benchmark product ', X),
    'Synthetic record for performance testing',
    100 + MOD(X, 10000),
    'RUB',
    CURRENT_TIMESTAMP,
    'benchmark-seed'
FROM SYSTEM_RANGE(1, 10000);
SELECT COUNT(*) AS TOTAL_RECORDS FROM PRICE_RECORD;
