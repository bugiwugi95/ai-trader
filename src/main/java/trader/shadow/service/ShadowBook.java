package trader.shadow.service;

import static trader.shadow.model.TradingPlan.State.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;
import trader.broker.service.PaperTradingService;
import trader.config.TradingProperties;
import trader.config.TradingProperties.*;
import trader.market.client.SberMarket;
import trader.portfolio.model.Portfolio;
import trader.portfolio.repository.PortfolioRepository;
import trader.research.repository.ResearchRepository;
import trader.research.strategy.StrategyRegistry;
import trader.research.strategy.StrategyRegistry.*;
import trader.risk.service.RiskService;
import trader.shadow.dto.AgentResponse.*;
import trader.shadow.model.TradingPlan;
import trader.shadow.model.TradingPlan.*;
import trader.shadow.repository.AgentMemory;
import trader.shadow.repository.AgentMemory.*;
import trader.shadow.repository.ShadowPlanRepository;
import trader.shadow.repository.ShadowPlanRepository.Live;

@Component
public record ShadowBook(
    AgentMemory memory,
    ShadowPlanRepository plans,
    TradingProperties settings,
    PortfolioRepository portfolios,
    ResearchRepository registry,
    SberMarket market,
    RiskService risk,
    PaperTradingService paper,
    @org.springframework.beans.factory.annotation.Value("${agent.multi-paper:false}")
        boolean paperMode) {
  private static final ZoneId MSK = ZoneId.of("Europe/Moscow");

  public String portfolio() {
    return settings.id(Market.STOCK, Mode.MULTI_AGENT);
  }

  public Snapshot snapshot(String event) {
    long generation = memory.generation();
    var now = Instant.now();
    var view = market.view(now);
    var p = portfolios.load(portfolio());
    p.update(view.quote().price(), now.atZone(MSK).toLocalDate());
    return new Snapshot(UUID.randomUUID(), now, generation, event, view, p);
  }

  public Snapshot researchSnapshot() {
    return new Snapshot(UUID.randomUUID(), Instant.now(), memory.generation(), "HOURLY", null, null);
  }

  private record Baseline(Spec spec, SberMarket.Frame frame, String entry, String exit) {}

  private List<Baseline> baselines(Snapshot s) {
    var regime = memory.observation().map(Observation::regime).orElse(Regime.UNKNOWN);
    var result = new ArrayList<Baseline>();
    for (var d : StrategyRegistry.VERSIONS) {
      if (d.id() == Id.NO_TRADE || d.status() == Status.BLOCKED || !d.regimes().contains(regime))
        continue;
      var spec = new Spec(d.id(), d.version(), d.defaultValue());
      if (!registry.available(spec)) continue;
      for (var frame : s.market().frames().keySet())
        if (spec.paperBaseline(frame) && market.signal(frame, spec, s.captured()) == spec.opening())
          result.add(new Baseline(spec, frame, d.entry(), d.exit()));
    }
    return result;
  }

  Limits limits() {
    return new Limits(
        settings.position(),
        settings.dailyLoss(),
        settings.drawdown(),
        settings.stopLoss(),
        settings.takeProfit(),
        settings.fee(),
        settings.slippage());
  }

  private List<Evidence> candidates(Snapshot s, TradingPlan plan) {
    var regime = memory.observation().map(Observation::regime).orElse(Regime.UNKNOWN);
    var evidence =
        plan == null
            ? memory.evidence()
            : memory.evidence(plan.evidenceId(), plan.confirmationId());
    return evidence.stream()
        .filter(
            e -> {
              var d = StrategyRegistry.definition(e.spec().id(), e.spec().version());
              return d.regimes().contains(regime)
                  && (!paperMode || !e.hours().isEmpty())
                  && d.frames().contains(e.frame())
                  && s.market().frames().containsKey(e.frame())
                  && e.profit().signum() > 0
                  && e.trades() > 0
                  && e.drawdown().doubleValue() < settings.drawdown() * 100;
            })
        .toList();
  }

  private boolean matches(Evidence test, Proposal p) {
    return test.spec().equals(p.spec())
        && test.frame() == p.frame()
        && (!paperMode || test.hours().contains(p.hourMsk()));
  }

  private boolean admitted(Snapshot s, TradingPlan plan) {
    if (paperMode && plan.evidenceId() == 0 && plan.confirmationId() == 0) {
      var p = plan.proposal();
      var d = StrategyRegistry.definition(p.spec().id(), p.spec().version());
      return p.spec().paperBaseline(p.frame())
          && memory.observation().map(o -> d.regimes().contains(o.regime())).orElse(false);
    }
    var tests = candidates(s, plan).stream().filter(e -> matches(e, plan.proposal())).toList();
    return tests.stream()
        .anyMatch(
            a ->
                a.result() == plan.evidenceId()
                    && (!paperMode
                        || tests.stream()
                            .anyMatch(
                                b -> b.result() == plan.confirmationId() && a.confirms(b))));
  }

  private boolean allowed(Snapshot s, TradingPlan plan) {
    var p = plan.proposal();
    if (plan.paper() != paperMode) return false;
    if (p.action() != TradeAction.CLOSE) registry.checkResearch(List.of(p.spec()));
    if (!plan.limits().equals(limits())
        || plan.maxExecutions() != 1
        || !"SBER".equals(plan.symbol())
        || market.invalidatedAfter(s.captured())
        || s.generation() != memory.generation()
        || !s.market().frames().containsKey(p.frame())
        || portfolios.pending(portfolio()).isPresent()) return false;
    var current = portfolios.load(portfolio());
    if (current.cash().compareTo(s.portfolio().cash()) != 0
        || current.qty().compareTo(s.portfolio().qty()) != 0) return false;
    if (p.action() == TradeAction.HOLD) return false;
    if (p.action() == TradeAction.CLOSE) {
      if (current.positionPlan() == null
          || !current.positionPlan().equals(s.portfolio().positionPlan())) return false;
      var open = plans.opening(current.positionPlan()).proposal();
      return open.spec().equals(p.spec()) && open.frame() == p.frame();
    }
    return current.qty().signum() == 0 && risk.limit(s.portfolio()).isEmpty()
        && (!paperMode || p.hourMsk() == s.captured().atZone(MSK).getHour()) && admitted(s, plan);
  }

  public void propose(Snapshot s, Agents agents) throws Exception {
    boolean flat = s.portfolio().qty().signum() == 0;
    int hour = s.captured().atZone(MSK).getHour();
    var base = flat && paperMode ? baselines(s) : List.<Baseline>of();
    List<Evidence> eligible = List.of();
    if (flat) {
      try {
        eligible = candidates(s, null).stream()
            .filter(e -> !paperMode || e.hours().contains(hour)).toList();
      } catch (RuntimeException unavailable) {
        if (base.isEmpty()) throw unavailable;
        org.slf4j.LoggerFactory.getLogger(ShadowBook.class).warn("event=evidence_unavailable");
      }
    }
    var tests = new ArrayList<Evidence>();
    for (var a : eligible) {
      if (tests.size() >= 6) break;
      if (!paperMode) {
        tests.add(a);
        continue;
      }
      if (tests.contains(a)) continue;
      eligible.stream().filter(a::confirms)
          .findFirst()
          .ifPresent(
              b -> {
                tests.add(a);
                tests.add(b);
              });
    }
    // No admissible entry and no position to close. Protection runs independently.
    if (tests.isEmpty() && base.isEmpty() && flat) return;
    var proposal =
        agents.plan(
            s,
            Map.of(
                "baseline",
                base,
                "candidates",
                tests,
                "fallback",
                "NO_TRADE",
                "paper",
                paperMode,
                "hourMsk",
                hour,
                "open",
                s.portfolio().positionPlan() == null
                    ? List.of()
                    : List.of(plans.opening(s.portfolio().positionPlan()).proposal()),
                "limits",
                limits(),
                "lite",
                memory.observation().stream().toList()));
    // HOLD is already recorded in agent_memory. It has no executable plan to review.
    if (proposal.action() == TradeAction.HOLD) return;
    var spec = proposal.spec();
    boolean basic = base.stream().anyMatch(b -> b.spec().equals(spec) && b.frame() == proposal.frame());
    if (flat && !basic && tests.stream().noneMatch(e -> matches(e, proposal))) return;
    var d = StrategyRegistry.definition(spec.id(), spec.version());
    long version = plans.nextVersion();
    var matches = basic ? List.<Evidence>of() : tests.stream().filter(e -> matches(e, proposal)).toList();
    long evidence = matches.isEmpty() ? 0 : matches.getFirst().result();
    long confirmation = 0;
    for (var a : matches) {
      var other = matches.stream().filter(a::confirms).findFirst();
      if (other.isPresent()) {
        evidence = a.result();
        confirmation = other.get().result();
        break;
      }
    }
    var plan =
        new TradingPlan(
            UUID.randomUUID(),
            version,
            s.id(),
            "SBER",
            proposal,
            evidence,
            confirmation,
            d.entry(),
            d.exit(),
            d.cancel(),
            s.captured().plusSeconds(proposal.seconds()),
            limits(),
            1,
            paperMode);
    if (!plans.draft(plan, s)) return;
    try {
      if (!validReview(s, plan)) {
        plans.end(plan, REJECTED, "JAVA");
        return;
      }
      if (!plans.advance(plan, DRAFT, REVIEW, null)) return;
      var fresh = snapshot("REVIEW");
      if (!Objects.equals(
              fresh.market().starts().get(proposal.frame()),
              s.market().starts().get(proposal.frame()))
          || !allowed(s, plan)) {
        plans.end(plan, INVALIDATED, "SNAPSHOT_CHANGED");
        return;
      }
      if (fresh.generation() != s.generation()) {
        plans.end(plan, INVALIDATED, "GENERATION");
        return;
      }
      var review = agents.review(fresh, plan, tests);
      if (review.verdict() != Verdict.APPROVE) {
        plans.advance(plan, REVIEW, REJECTED, review);
        return;
      }
      if (!plans.advance(plan, REVIEW, APPROVED, review)) return;
      if (!allowed(s, plan) || !validReview(fresh, plan)) plans.end(plan, INVALIDATED, "STALE");
      else plans.advance(plan, APPROVED, ACTIVE, null);
    } catch (Exception e) {
      plans.end(plan, REJECTED, "REVIEW_FAILED");
      throw e;
    }
  }

  private boolean validReview(Snapshot s, TradingPlan plan) {
    Instant now = Instant.now();
    var frame = plan.proposal().frame();
    return now.isBefore(plan.expires())
        && now.isBefore(s.market().quote().at().plusSeconds(60))
        && Objects.equals(market.view(now).starts().get(frame), s.market().starts().get(frame))
        && allowed(s, plan);
  }

  public record Extremes(SberMarket.Event low, SberMarket.Event high) {
    public Extremes add(SberMarket.Event e) {
      return new Extremes(e.price() < low.price() ? e : low, e.price() > high.price() ? e : high);
    }
  }

  private String protection(Portfolio account, Extremes range, Instant opened, Instant now) {
    var reason = risk.limit(account);
    if (!reason.isEmpty() || range == null) return reason;
    var mark = account.mark();
    var day = now.atZone(MSK).toLocalDate();
    for (var event :
        account.shorted()
            ? List.of(range.high(), range.low())
            : List.of(range.low(), range.high())) {
      if (!event.at().isAfter(opened)) continue;
      if (event.at().isAfter(now)) throw new IllegalStateException("Ожидание цены");
      account.update(event.price(), day);
      reason = risk.limit(account);
      account.update(mark.doubleValue(), day);
      if (!reason.isEmpty()) return reason;
      reason = risk.limit(account);
      if (!reason.isEmpty()) return reason;
    }
    return "";
  }

  // This path needs only a fresh quote, including during indicator warm-up and AI outages.
  public boolean protect(Instant now, Extremes range) {
    if (!portfolios.managedPosition(portfolio())) return false;
    var account = portfolios.load(portfolio());
    if (account.positionPlan() == null) return false;
    var quote = market.current(now);
    if (quote.at().toEpochMilli() <= account.openedMillis() || quote.at().isAfter(now))
      throw new IllegalStateException("Нет новой цены для защиты");
    var plan = plans.opening(account.positionPlan());
    var previous = account.mark();
    var opening = account.opening();
    var peak = account.peak();
    account.update(quote.price(), now.atZone(MSK).toLocalDate());
    String reason = protection(account, range, Instant.ofEpochMilli(account.openedMillis()), now);
    var spec = plan.proposal().spec();
    if (reason.isEmpty()) {
      try {
        if (market.signal(plan.proposal().frame(), spec, now) == spec.closing()) reason = "SIGNAL";
      } catch (IllegalStateException warmingUp) {
        // Price limits remain in force without a complete indicator window.
      }
    }
    if (reason.isEmpty()) {
      if (opening.compareTo(account.opening()) != 0
          || previous.compareTo(account.mark()) != 0
          || peak.compareTo(account.peak()) != 0) portfolios.markPaper(portfolio(), account);
      return false;
    }
    var fill = paper.execute(spec.closing(), account.qty().doubleValue(), account.mark());
    if (!portfolios.executePlan(portfolio(), account, plan, quote, fill, reason, null))
      throw new IllegalStateException("Повторить защиту с актуальным портфелем");
    return true;
  }

  public void tick(Live live, Instant now) {
    tick(live, now, null);
  }

  public void tick(Live live, Instant now, Extremes range) {
    var plan = live.plan();
    var p = plan.proposal();
    if (live.state() != ACTIVE && live.state() != TRIGGERED) {
      if (!now.isBefore(plan.expires())) plans.end(plan, INVALIDATED, "REVIEW_TIMEOUT");
      return;
    }
    var q = live.state() == TRIGGERED ? market.current(now) : market.view(now).quote();
    if (q.at().isAfter(now)) throw new IllegalStateException("Будущая цена");
    if (live.state() == ACTIVE && market.invalidatedAfter(live.original().captured())) {
      plans.end(plan, INVALIDATED, "DATA_GAP");
      return;
    }
    boolean expired = !now.isBefore(plan.expires());
    var price = BigDecimal.valueOf(q.price());
    if (live.state() == ACTIVE) {
      if (expired) {
        plans.end(plan, EXPIRED, "TTL");
        return;
      }
      if (!allowed(live.original(), plan)) {
        plans.end(plan, INVALIDATED, "ADMISSION");
        return;
      }
      if (!q.at().isAfter(live.activated()) || !p.includes(price) || p.action() == TradeAction.HOLD)
        return;
      var account = portfolios.load(portfolio());
      account.update(q.price(), now.atZone(MSK).toLocalDate());
      boolean closing = p.action() == TradeAction.CLOSE;
      if (!closing && p.hourMsk() != now.atZone(MSK).getHour()) return;
      var side = closing ? p.spec().closing() : p.spec().opening();
      double qty =
          closing ? account.qty().doubleValue() : risk.size(account, Market.STOCK, Side.BUY);
      if (qty <= 0 || !closing && market.signal(p.frame(), p.spec(), now) != side) return;
      if (paperMode) {
        portfolios.executePlan(
            portfolio(),
            account,
            plan,
            q,
            paper.execute(side, qty, price),
            null,
            () -> {
              if (!allowed(live.original(), plan)) return false;
              var check = Instant.now();
              var view = market.view(check);
              return q.equals(view.quote())
                  && !market.invalidatedAfter(live.original().captured())
                  && (closing
                      || (p.hourMsk() == check.atZone(MSK).getHour()
                          && market.signal(p.frame(), p.spec(), check) == side));
            });
        return;
      }
      plans.trigger(plan, q.at(), price, qty);
      return;
    }
    if (p.action() != TradeAction.CLOSE && !q.at().isAfter(live.entered())) return;
    var account = memory.read(memory.json(live.original().portfolio()), Portfolio.class);
    boolean close = p.action() == TradeAction.CLOSE;
    if (!close) {
      account.update(live.entry().doubleValue(), live.entered().atZone(MSK).toLocalDate());
      account.apply(p.action(), paper.execute(p.spec().opening(), live.quantity(), live.entry()));
    }
    account.update(q.price(), now.atZone(MSK).toLocalDate());
    String reason = protection(account, range, live.entered(), now);
    if (close) reason = "CLOSE";
    else if (reason.isEmpty() && expired) reason = "TTL";
    else if (reason.isEmpty() && market.signal(p.frame(), p.spec(), now) == p.spec().closing())
      reason = "SIGNAL";
    if (reason.isEmpty()) return;
    var exit = close ? live.entry() : price;
    var sell = paper.execute(p.spec().closing(), live.quantity(), exit);
    var before = account.realized();
    account.apply(TradeAction.CLOSE, sell);
    var net = account.realized().subtract(before);
    plans.execute(plan, q.at(), exit, net, reason);
  }
}
