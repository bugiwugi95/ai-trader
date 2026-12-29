package trader.research.service;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;
import trader.config.TradingProperties;
import trader.research.repository.ResearchRepository;
import trader.research.service.Backtester.*;
import trader.research.strategy.StrategyRegistry.Spec;

/** Bounded, local contracts for Pro. No access to orders or promotion of hypotheses. */
@Service
public final class ResearchTools {
  private final ResearchRepository repository;
  private final Backtester engine;

  public ResearchTools(ResearchRepository repository, TradingProperties settings) {
    this.repository = repository;
    this.engine = new Backtester(settings);
  }

  public String storeDataset(Dataset data) {
    return repository.storeDataset(data);
  }

  public record Experiment(String hypothesis, Dataset data, int capital, UUID snapshot, int step) {
    public Experiment(String hypothesis, Dataset data, int capital) {
      this(hypothesis, data, capital, null, 0);
    }

    public Experiment {
      if (hypothesis.isBlank() || hypothesis.length() > 500)
        throw new IllegalArgumentException("Гипотеза");
    }
  }

  public record Report(UUID hypothesis, List<Result> results) {}

  public record Stability(Report report, BigDecimal worstPct, BigDecimal bestPct, int profitable) {}

  public record Window(int trades, BigDecimal profit, BigDecimal average) {}

  public Report runBacktest(Experiment experiment, Spec spec) {
    return compareStrategies(experiment, List.of(spec));
  }

  private static List<Spec> checked(List<Spec> candidates) {
    if (candidates.isEmpty()
        || candidates.size() > 8
        || new HashSet<>(candidates).size() != candidates.size())
      throw new IllegalArgumentException("Нужно от 1 до 8 разных вариантов");
    return List.copyOf(candidates);
  }

  private Report save(Experiment experiment, List<Result> results) {
    return new Report(repository.save(experiment, results), List.copyOf(results));
  }

  private List<Result> run(Experiment experiment, List<Spec> candidates, Range range) {
    return candidates.stream()
        .map(spec -> engine.run(experiment.data, spec, range, experiment.capital))
        .toList();
  }

  public synchronized Report compareStrategies(Experiment experiment, List<Spec> candidates) {
    var specs = checked(candidates);
    repository.checkResearch(specs);
    return save(
        experiment,
        run(experiment, specs, new Range(0, experiment.data.bars().size(), Phase.FULL)));
  }

  public Stability evaluateParameters(Experiment experiment, List<Spec> candidates) {
    var specs = checked(candidates);
    if (specs.size() < 2
        || specs.stream()
            .anyMatch(
                s -> s.id() != specs.getFirst().id() || s.version() != specs.getFirst().version()))
      throw new IllegalArgumentException("Нужны разные параметры одной версии");
    var report = compareStrategies(experiment, specs);
    var returns = report.results.stream().map(r -> r.metrics().returnPct()).sorted().toList();
    return new Stability(
        report,
        returns.getFirst(),
        returns.getLast(),
        (int) returns.stream().filter(r -> r.signum() > 0).count());
  }

  public static Map<Integer, Window> analyzeTradingWindows(Result result) {
    Map<Integer, Window> windows = new TreeMap<>();
    for (var trade : result.trades()) {
      int hour = trade.entered().atZone(Backtester.MSK).getHour();
      var old = windows.getOrDefault(hour, new Window(0, BigDecimal.ZERO, BigDecimal.ZERO));
      var profit = old.profit.add(trade.net());
      windows.put(
          hour, new Window(old.trades + 1, profit, Backtester.average(profit, old.trades + 1)));
    }
    return Collections.unmodifiableMap(windows);
  }

  public static Metrics analyzeTradePerformance(Result result) {
    return result.metrics();
  }

  // Expanding train windows. Each forward segment starts flat with prior history for warm-up.
  public synchronized Report walkForward(Experiment experiment, List<Spec> candidates) {
    var specs = checked(candidates);
    int size = experiment.data.bars().size();
    if (size < 160) throw new IllegalArgumentException("Недостаточно данных");
    repository.checkResearch(specs);
    var results = new ArrayList<Result>();
    int split = size * 3 / 5;
    for (var phase : List.of(Phase.VALIDATION, Phase.OUT_OF_SAMPLE)) {
      var training = run(experiment, specs, new Range(0, split, Phase.IN_SAMPLE));
      results.addAll(training);
      var best = Collections.max(training, Comparator.comparing(r -> r.metrics().profit()));
      int end = phase == Phase.VALIDATION ? size * 4 / 5 : size;
      results.addAll(run(experiment, List.of(best.spec()), new Range(split, end, phase)));
      split = end;
    }
    return save(experiment, results);
  }
}
