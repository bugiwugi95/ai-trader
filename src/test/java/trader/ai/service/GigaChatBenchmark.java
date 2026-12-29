package trader.ai.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.util.*;
import org.springframework.core.env.StandardEnvironment;
import trader.ai.client.AiProvider;
import trader.ai.client.GigaChatClient;
import trader.client.JsonHttpClient;
import trader.config.TradingProperties.Model;

/** Standalone manual diagnostic. Neither a Spring application nor a Surefire test. */
public final class GigaChatBenchmark {
  private static final String CASE =
      """
      Синтетический SBER, цена 300, поддержка 296, сопротивление 310, позиции нет.
      Построй условный план OPEN_LONG по 300 со стопом не дальше 2%, целью до
      сопротивления включительно и отношением прибыль/риск не ниже 2.
      Только JSON из пяти полей: instrument, action, entry, stop, target. Цены числа.
      """;
  private static final ObjectReader JSON =
      new ObjectMapper()
          .reader()
          .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

  static boolean valid(JsonNode plan) {
    if (plan == null
        || !plan.isObject()
        || plan.size() != 5
        || !"SBER".equals(plan.path("instrument").textValue())
        || !"OPEN_LONG".equals(plan.path("action").textValue())) return false;
    for (String key : List.of("entry", "stop", "target"))
      if (!plan.path(key).isNumber()) return false;
    double entry = plan.get("entry").asDouble();
    double stop = plan.get("stop").asDouble();
    double target = plan.get("target").asDouble();
    return entry == 300
        && stop >= 294
        && stop < entry
        && target <= 310
        && target - entry >= 2 * (entry - stop);
  }

  static final class Stats {
    final List<Long> latency = new ArrayList<>();
    final Map<JsonNode, Integer> plans = new HashMap<>();
    long tokens;
    int json, valid, unknown;

    long percentile(int p) {
      if (latency.isEmpty()) return 0;
      var sorted = latency.stream().sorted().toList();
      return sorted.get((int) Math.ceil(p * sorted.size() / 100.0) - 1);
    }

    void print(String name) {
      System.out.printf(
          "%s latency_ms=%s p50=%d p95=%d tokens=%d unknown=%d json=%d valid=%d identical=%d%n",
          name,
          latency,
          percentile(50),
          percentile(95),
          tokens,
          unknown,
          json,
          valid,
          plans.values().stream().mapToInt(Integer::intValue).max().orElse(0));
    }
  }

  private final AiProvider provider;
  final Map<Model, Stats> stats = new EnumMap<>(Model.class);
  final Stats chain = new Stats();

  GigaChatBenchmark(AiProvider provider) {
    this.provider = provider;
    for (Model m : Model.values()) stats.put(m, new Stats());
  }

  private JsonNode sample(Model model, String prompt) {
    Stats s = stats.get(model);
    long start = System.nanoTime();
    AiProvider.Reply reply;
    try {
      reply = provider.ask(model, prompt);
    } catch (RuntimeException e) {
      s.unknown++;
      throw new IllegalStateException("Запрос прерван, расход неизвестен");
    } finally {
      s.latency.add((System.nanoTime() - start) / 1_000_000);
    }
    if (reply.tokens() < 1) {
      s.unknown++;
      throw new IllegalStateException("Неизвестный расход");
    }
    s.tokens += reply.tokens();
    if (reply.tokens() > AiDecisionService.RESERVE)
      throw new IllegalStateException("Расход превысил резерв");
    if (!reply.complete() || reply.text() == null) return null;
    try {
      JsonNode plan = JSON.readTree(reply.text());
      if (plan.isMissingNode()) return null;
      s.json++;
      if (!valid(plan)) return null;
      s.valid++;
      s.plans.merge(plan, 1, Integer::sum);
      return plan;
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      return null;
    }
  }

  void run(int rounds) {
    for (int i = 0; i < rounds; i++) {
      for (var model : Model.values()) sample(model, CASE);
      long start = System.nanoTime();
      JsonNode plan = sample(Model.ULTRA, CASE);
      if (plan == null) continue;
      JsonNode reviewed =
          sample(Model.MAX, CASE + "Проверь и при необходимости исправь план " + plan);
      chain.latency.add((System.nanoTime() - start) / 1_000_000);
      if (reviewed != null) chain.valid++;
    }
  }

  static void authorize(String[] args, int rounds, Map<String, String> env) {
    if (env.containsKey("CI")
        || !Arrays.equals(args, new String[] {"--approved"})
        || !"confirmed".equals(env.get("BENCH_FREE_QUOTA"))
        || rounds < 1
        || rounds > 100) throw new IllegalArgumentException("Benchmark отключён");
    for (var m : Model.values()) {
      long calls = (m == Model.ULTRA || m == Model.MAX ? 2L : 1L) * rounds;
      if (Long.parseLong(env.getOrDefault("BENCH_" + m, "0")) < calls * AiDecisionService.RESERVE)
        throw new IllegalArgumentException("Не согласован бюджет " + m);
    }
  }

  public static void main(String[] args) throws Exception {
    int rounds = Integer.parseInt(System.getenv().getOrDefault("BENCH_ROUNDS", "0"));
    authorize(args, rounds, System.getenv());
    // Atomically consume the approved envelope before the first network call.
    Path ledger = Path.of("gigachat-benchmark.log");
    Files.writeString(
        ledger,
        "rounds=" + rounds + " reserved=" + 6L * rounds * AiDecisionService.RESERVE + "\n",
        StandardOpenOption.CREATE_NEW);
    var http = new JsonHttpClient(new ObjectMapper(), new StandardEnvironment());
    var benchmark = new GigaChatBenchmark(new GigaChatClient(http));
    try {
      benchmark.run(rounds);
    } finally {
      benchmark.stats.forEach((m, stats) -> stats.print(m.name()));
      System.out.printf(
          "Ultra->Max latency_ms=%s p50=%d p95=%d valid=%d/%d%n",
          benchmark.chain.latency,
          benchmark.chain.percentile(50),
          benchmark.chain.percentile(95),
          benchmark.chain.valid,
          rounds);
    }
  }
}
