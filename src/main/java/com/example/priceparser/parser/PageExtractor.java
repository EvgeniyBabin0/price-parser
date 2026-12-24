package com.example.priceparser.parser;

import com.example.priceparser.client.FetchedPage;
import com.example.priceparser.model.PublishedAtSource;
import com.example.priceparser.parser.PriceTextParser.ParsedPrice;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Достаёт данные о товаре из HTML. Для каждого поля источники перебираются от самых надёжных к менее надёжным:
 * JSON-LD (schema.org), мета-теги Open Graph, микроразметка, затем обычные CSS-классы.
 */
@Component
public class PageExtractor {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final String PRICE_SELECTORS =
            ".product_main .price_color, .price_color, .product-price, .price, [class*=price]:not([class*=old])";
    private static final List<DateTimeFormatter> EXTRA_DATE_FORMATS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXX"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ssXXX"));
    private static final DateTimeFormatter RU_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.ROOT);

    public ExtractedProduct extract(FetchedPage page) {
        Document doc = parseHtml(page);
        StructuredData structured = readStructuredData(doc);
        JsonNode product = structured.product();

        // Не выполняем CSS-поиск, если поле уже найдено в более надёжном источнике.
        String title = normalized(text(product, "name"));
        if (title == null) title = normalized(meta(doc, "meta[property=og:title]"));
        if (title == null) title = normalized(textOf(doc.selectFirst("[itemprop=name]")));
        if (title == null) title = normalized(textOf(doc.selectFirst("h1")));
        if (title == null) title = normalized(doc.title());
        if (title == null) {
            throw new PageParseException("Не найден заголовок товара");
        }

        ParsedPrice price = extractPrice(doc, product)
                .orElseThrow(() -> new PageParseException("Не найдена цена товара"));

        String description = normalized(text(product, "description"));
        if (description == null) description = normalized(meta(doc, "meta[property=og:description]"));
        if (description == null) description = normalized(meta(doc, "meta[name=description]"));
        if (description == null) description = normalized(textOf(doc.selectFirst("[itemprop=description]")));
        if (description == null) description = normalized(textOf(doc.selectFirst("#product_description + p")));
        if (description == null) description = normalized(textOf(doc.selectFirst("article p, main p, p")));

        Instant published = structured.publishedAt();
        if (published == null) published = extractPublishedAt(doc);
        PublishedAtSource source = published != null ? PublishedAtSource.PAGE : null;
        if (published == null && page.lastModified() != null) {
            published = page.lastModified();
            source = PublishedAtSource.HTTP_LAST_MODIFIED;
        }

        return new ExtractedProduct(title, description, price.amount(), price.currency(), published, source);
    }

    private static Document parseHtml(FetchedPage page) {
        try {
            return Jsoup.parse(new ByteArrayInputStream(page.body()), page.charset(), page.url());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Optional<ParsedPrice> extractPrice(Document doc, JsonNode product) {
        Optional<ParsedPrice> fromJsonLd = priceFromJsonLd(product);
        if (fromJsonLd.isPresent()) {
            return fromJsonLd;
        }

        Optional<ParsedPrice> candidate = PriceTextParser.parse(meta(doc, "meta[property=product:price:amount]"));
        if (candidate.isEmpty()) candidate = PriceTextParser.parse(meta(doc, "meta[property=og:price:amount]"));
        if (candidate.isEmpty()) candidate = PriceTextParser.parse(meta(doc, "[itemprop=price]"));
        if (candidate.isEmpty()) candidate = PriceTextParser.parse(textOf(doc.selectFirst("[itemprop=price]")));
        if (candidate.isEmpty()) {
            for (Element element : doc.select(PRICE_SELECTORS)) {
                candidate = PriceTextParser.parse(textOf(element));
                if (candidate.isPresent()) break;
            }
        }
        if (candidate.isEmpty()) return candidate;
        String currency = normalized(meta(doc, "meta[property=product:price:currency]"));
        if (currency == null) currency = normalized(meta(doc, "meta[property=og:price:currency]"));
        if (currency == null) currency = normalized(meta(doc, "[itemprop=priceCurrency]"));
        ParsedPrice price = candidate.get();
        return Optional.of(new ParsedPrice(price.amount(), firstNonBlank(currency, price.currency())));
    }

    private Optional<ParsedPrice> priceFromJsonLd(JsonNode product) {
        if (product == null) {
            return Optional.empty();
        }
        JsonNode offers = product.path("offers");
        JsonNode offer = offers.isArray() && !offers.isEmpty() ? offers.get(0) : offers;
        String amount = firstNonBlank(text(offer, "price"), text(offer, "lowPrice"));
        return PriceTextParser.parse(amount).map(price -> new ParsedPrice(
                price.amount(), firstNonBlank(text(offer, "priceCurrency"), price.currency())));
    }

    private record StructuredData(JsonNode product, Instant publishedAt) {}

    /** Один проход по JSON-LD: ранее каждый скрипт разбирался повторно для даты публикации. */
    private StructuredData readStructuredData(Document doc) {
        JsonNode product = null;
        Instant published = null;
        for (Element script : doc.select("script[type=application/ld+json]")) {
            try {
                JsonNode root = JSON.readTree(script.data());
                if (root == null) continue;
                if (product == null) product = findProductNode(root);
                if (published == null) {
                    JsonNode date = root.findValue("datePublished");
                    if (date != null && date.isString()) published = parseDate(date.asString()).orElse(null);
                }
                if (product != null && published != null) break;
            } catch (JacksonException ignored) {
                // Битый JSON-LD: переходим к следующему скрипту.
            }
        }
        return new StructuredData(product, published);
    }

    private JsonNode findProductNode(JsonNode node) {
        if (node.isArray()) {
            for (JsonNode item : node) {
                JsonNode found = findProductNode(item);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
        if (isProductType(node.path("@type"))) {
            return node;
        }
        return node.has("@graph") ? findProductNode(node.get("@graph")) : null;
    }

    private static boolean isProductType(JsonNode type) {
        if (type.isArray()) {
            for (JsonNode item : type) {
                if (isProductType(item)) {
                    return true;
                }
            }
            return false;
        }
        return type.isString() && type.asString().endsWith("Product");
    }

    private Instant extractPublishedAt(Document doc) {
        Optional<Instant> date = parseDate(meta(doc, "meta[property=article:published_time]"));
        if (date.isEmpty()) date = parseDate(meta(doc, "meta[property=product:published_time]"));
        if (date.isEmpty()) date = parseDate(meta(doc, "meta[name=date]"));
        if (date.isEmpty()) {
            Element itemprop = doc.selectFirst("[itemprop=datePublished]");
            if (itemprop != null) {
                date = parseDate(firstNonBlank(itemprop.attr("content"), itemprop.attr("datetime"), itemprop.text()));
            }
        }
        if (date.isEmpty()) {
            Element time = doc.selectFirst("time[datetime]");
            if (time != null) date = parseDate(time.attr("datetime"));
        }
        return date.orElse(null);
    }

    static Optional<Instant> parseDate(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String date = value.strip();
        try {
            return Optional.of(OffsetDateTime.parse(date).toInstant());
        } catch (DateTimeParseException ignored) {
            // Пробуем следующий формат
        }
        for (DateTimeFormatter format : EXTRA_DATE_FORMATS) {
            try {
                return Optional.of(OffsetDateTime.parse(date, format).toInstant());
            } catch (DateTimeParseException ignored) {
                // Пробуем следующий формат
            }
        }
        try {
            return Optional.of(LocalDateTime.parse(date).toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException ignored) {
            // Пробуем следующий формат
        }
        try {
            return Optional.of(LocalDate.parse(date).atStartOfDay().toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException ignored) {
            // Пробуем следующий формат
        }
        try {
            return Optional.of(LocalDate.parse(date, RU_DATE).atStartOfDay().toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.path(field);
        return value.isString() || value.isNumber() ? value.asString() : null;
    }

    private static String meta(Document doc, String selector) {
        Element element = doc.selectFirst(selector);
        return element == null ? null : element.attr("content");
    }

    private static String textOf(Element element) {
        return element == null ? null : element.text();
    }

    private static String normalized(String value) {
        return value == null || value.isBlank() ? null : WHITESPACE.matcher(value.strip()).replaceAll(" ");
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            String result = normalized(value);
            if (result != null) return result;
        }
        return null;
    }
}
