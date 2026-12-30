package trader.shadow.service;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;

@Component
public final class MarketNews {
  record Item(String source, Instant published, String title) {}

  private static final Pattern RELEVANT = Pattern.compile(
      "сбер|\\bSBER\\b|ключев.{0,4} ставк|инфляци|мосбирж|московск.{0,4} бирж|банковск.{0,4} сектор",
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
  private static final int LIMIT = 512 * 1024;
  private volatile List<Item> items = List.of();

  List<Item> current(Instant now) {
    return items.stream().filter(i -> !i.published().isAfter(now)
        && i.published().isAfter(now.minus(Duration.ofHours(24)))).limit(5).toList();
  }

  public void refresh() {
    var fresh = new ArrayList<Item>();
    try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
      for (String url : List.of("https://www.cbr.ru/rss/RssPress", "https://tass.ru/rss/v2.xml")) {
        var uri = URI.create(url);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(6)).build();
        try {
          var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
          try (var body = response.body()) {
            if (response.statusCode() == 200)
              fresh.addAll(parse(uri.getHost(), body.readNBytes(LIMIT + 1)));
          }
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
          return;
        } catch (Exception unavailable) {
          org.slf4j.LoggerFactory.getLogger(MarketNews.class)
              .warn("event=news_unavailable source={}", uri.getHost());
        }
      }
    }
    items = fresh.stream().filter(i -> !i.published().isAfter(Instant.now()))
        .distinct().sorted(Comparator.comparing(Item::published).reversed()).toList();
  }

  static List<Item> parse(String source, byte[] bytes) throws Exception {
    if (bytes.length > LIMIT) throw new IOException();
    var factory = DocumentBuilderFactory.newDefaultInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    var builder = factory.newDocumentBuilder();
    builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
    var nodes = builder.parse(new ByteArrayInputStream(bytes)).getElementsByTagName("item");
    var result = new ArrayList<Item>();
    for (int i = 0; i < Math.min(nodes.getLength(), 200); i++) {
      var element = (Element) nodes.item(i);
      var title = element.getElementsByTagName("title").item(0);
      var date = element.getElementsByTagName("pubDate").item(0);
      if (title == null || date == null) continue;
      String headline = title.getTextContent().strip().replaceAll("\\s+", " ");
      if (headline.length() > 200 || !RELEVANT.matcher(headline).find()) continue;
      try {
        var at = ZonedDateTime.parse(date.getTextContent().strip(),
            DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        result.add(new Item(source, at, headline));
      } catch (DateTimeParseException ignored) {
        // An undated headline cannot establish freshness.
      }
    }
    return result;
  }
}
