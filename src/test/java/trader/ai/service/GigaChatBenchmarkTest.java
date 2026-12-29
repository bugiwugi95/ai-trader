package trader.ai.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;
import trader.ai.client.AiProvider;
import trader.config.TradingProperties.Model;

class GigaChatBenchmarkTest {
  @Test
  void requiresExplicitApprovalPerModelOutsideCI() {
    var env = new HashMap<String, String>();
    var args = new String[] {"--approved"};
    for (var model : Model.values()) env.put("BENCH_" + model, "3072");
    assertThrows(IllegalArgumentException.class, () -> GigaChatBenchmark.authorize(args, 1, env));
    env.put("BENCH_FREE_QUOTA", "confirmed");
    GigaChatBenchmark.authorize(args, 1, env);
    assertThrows(IllegalArgumentException.class, () -> GigaChatBenchmark.authorize(args, 2, env));
    env.put("CI", "true");
    assertThrows(IllegalArgumentException.class, () -> GigaChatBenchmark.authorize(args, 1, env));
  }

  @Test
  void scoresOnlyConsistentPlansAndMeasuresChainWithoutNetwork() {
    var benchmark =
        new GigaChatBenchmark(
            (m, prompt) ->
                new AiProvider.Reply(
                    100,
                    true,
                    switch (m) {
                      case LITE -> "{";
                      case PRO -> "{}";
                      default ->
                          """
              {"instrument":"SBER","action":"OPEN_LONG","entry":300,"stop":296,"target":310}
              """;
                    }));
    benchmark.run(2);
    assertEquals(0, benchmark.stats.get(Model.LITE).json);
    assertEquals(2, benchmark.stats.get(Model.PRO).json);
    assertEquals(0, benchmark.stats.get(Model.PRO).valid);
    assertEquals(400, benchmark.stats.get(Model.MAX).tokens);
    assertEquals(2, benchmark.chain.valid);
    var sample = benchmark.stats.get(Model.LITE);
    sample.latency.clear();
    for (long i = 20; i > 0; i--) sample.latency.add(i);
    assertEquals(10, sample.percentile(50));
    assertEquals(19, sample.percentile(95));
  }
}
