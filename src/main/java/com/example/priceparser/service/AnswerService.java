package com.example.priceparser.service;

import com.example.priceparser.dto.AnswerItem;
import com.example.priceparser.dto.AnswerPage;
import com.example.priceparser.dto.AnswerQuery;
import com.example.priceparser.model.PriceRecord;
import jakarta.persistence.EntityManager;
import com.example.priceparser.context.history.PriceHistory;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Order;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Фильтрация, сортировка и пагинация выполняются в H2; в JVM загружается только нужная страница. */
@Service
public class AnswerService implements PriceHistory {

    public static final int MAX_PAGE_SIZE = 100;
    private final EntityManager entityManager;

    public AnswerService(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    @Transactional(readOnly = true)
    public AnswerPage find(AnswerQuery query) {
        if (query.page() < 0 || query.size() < 1 || query.size() > MAX_PAGE_SIZE) {
            throw badRequest("page должен быть >= 0, size от 1 до " + MAX_PAGE_SIZE);
        }
        boolean descending = switch (query.direction().toLowerCase(Locale.ROOT)) {
            case "asc" -> false;
            case "desc" -> true;
            default -> throw badRequest("direction должен быть asc или desc");
        };
        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<PriceRecord> pageQuery = cb.createQuery(PriceRecord.class);
        Root<PriceRecord> row = pageQuery.from(PriceRecord.class);
        Expression<?> sortKey = switch (query.sortBy()) {
            case "price", "publishedAt", "parsedAt" -> row.get(query.sortBy());
            case "title" -> cb.lower(row.get("title"));
            default -> throw badRequest("sortBy должен быть одним из: price, title, publishedAt, parsedAt");
        };
        List<Order> orders = new ArrayList<>();
        // publishedAt допускает null: такие записи идут в конце в обоих направлениях.
        if ("publishedAt".equals(query.sortBy())) {
            orders.add(cb.asc(cb.<Integer>selectCase().when(cb.isNull(sortKey), 1).otherwise(0)));
        }
        orders.add(descending ? cb.desc(sortKey) : cb.asc(sortKey));
        orders.add(cb.asc(row.get("id")));
        pageQuery.select(row).where(filters(query, cb, pageQuery, row)).orderBy(orders);

        CriteriaQuery<Long> countQuery = cb.createQuery(Long.class);
        Root<PriceRecord> countRow = countQuery.from(PriceRecord.class);
        countQuery.select(cb.count(countRow)).where(filters(query, cb, countQuery, countRow));
        long count = entityManager.createQuery(countQuery).getSingleResult();
        long offset = (long) query.page() * query.size();
        int totalPages = (int) Math.min(Integer.MAX_VALUE, count / query.size() + (count % query.size() == 0 ? 0 : 1));
        List<AnswerItem> content = offset >= count
                ? List.of()
                : entityManager.createQuery(pageQuery)
                    .setFirstResult(Math.toIntExact(offset))
                    .setMaxResults(query.size())
                    .getResultList().stream().map(AnswerItem::from).toList();
        return new AnswerPage(content, query.page(), query.size(), count, totalPages);
    }

    private static Predicate[] filters(AnswerQuery query, CriteriaBuilder cb,
                                       CriteriaQuery<?> statement, Root<PriceRecord> row) {
        List<Predicate> predicates = new ArrayList<>();
        if (query.latestOnly()) {
            // Сначала последний результат по URL (максимальный id), затем остальные фильтры.
            Subquery<Long> latest = statement.subquery(Long.class);
            Root<PriceRecord> candidate = latest.from(PriceRecord.class);
            latest.select(cb.max(candidate.<Long>get("id")))
                    .where(cb.equal(candidate.get("url"), row.get("url")));
            predicates.add(cb.equal(row.get("id"), latest));
        }
        if (query.q() != null && !query.q().isBlank()) {
            String search = query.q().strip().toLowerCase(Locale.ROOT);
            // locate, а не LIKE: символы % и _ сохраняют буквальный смысл.
            predicates.add(cb.or(cb.gt(cb.locate(cb.lower(row.get("title")), search), 0),
                    cb.gt(cb.locate(cb.lower(row.get("description")), search), 0)));
        }
        if (query.url() != null) predicates.add(cb.equal(row.get("url"), query.url()));
        if (query.currency() != null) {
            predicates.add(cb.equal(cb.upper(row.get("currency")), query.currency().toUpperCase(Locale.ROOT)));
        }
        if (query.minPrice() != null) predicates.add(cb.ge(row.get("price"), query.minPrice()));
        if (query.maxPrice() != null) predicates.add(cb.le(row.get("price"), query.maxPrice()));
        return predicates.toArray(Predicate[]::new);
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
