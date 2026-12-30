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
import trader.trading.event.TradingNotifier;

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
        boolean paperMode,
    TradingNotifier notifier) {
  @org.springframework.beans.factory.annotation.Autowired
  public ShadowBook {}

  public ShadowBook(AgentMemory memory, ShadowPlanRepository plans, TradingProperties settings,
      PortfolioRepository portfolios, ResearchRepository registry, SberMarket market,
      RiskService risk, PaperTradingService paper, boolean paperMode) {
    this(memory, plans, settings, portfolios, registry, market, risk, paper, paperMode, null);
  }

  private void notifyTrader(java.util.function.Consumer<TradingNotifier> event) {
    if (notifier == null) return;
    try {
      event.accept(notifier);
    } catch (RuntimeException unavailable) {
      org.slf4j.LoggerFactory.getLogger(ShadowBook.class).warn("event=trade_notification_failed");
    }
  }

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
    if (plan.decision() == null && p.action() != TradeAction.CLOSE) registry.checkResearch(List.of(p.spec()));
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
      if (plan.decision() != null) return paperMode;
      var open = plans.opening(current.positionPlan()).proposal();
      return open.spec().equals(p.spec()) && open.frame() == p.frame();
    }
    return current.qty().signum() == 0 && risk.limit(s.portfolio()).isEmpty()
        && (!paperMode || p.hourMsk() == s.captured().atZone(MSK).getHour()) && (plan.decision() != null ? paperMode && plan.decision().safe(limits()) : admitted(s, plan));
  }

  public void propose(Snapshot s, Agents agents) throws Exception {
    boolean flat = s.portfolio().qty().signum() == 0;
    int hour = s.captured().atZone(MSK).getHour();
    if (paperMode) {
      if (flat && (!risk.limit(s.portfolio()).isEmpty() || portfolios.pending(portfolio()).isPresent())) return;
      var tests = research(s);
      var d = agents.decide(s, Map.of("limits", limits(), "lite", memory.observation().stream().toList(),
          "research", tests, "open", flat ? List.of() : List.of(plans.opening(s.portfolio().positionPlan()))));
      if (d.action() == TradeAction.HOLD || flat == (d.action() == TradeAction.CLOSE)
          || !d.safe(limits()) || !s.market().frames().containsKey(d.frame())) return;
      var proposal = new Proposal(null, d.frame(), d.action(), d.low(), d.high(), d.seconds(), hour);
      var plan = new TradingPlan(UUID.randomUUID(), plans.nextVersion(), s.id(), "SBER", proposal,
          0, 0, d.reason(), flat ? "Стоп или цель" : "Закрытие позиции",
          flat ? "Касание стопа или цели до входа, истечение срока" : "Истечение срока",
          s.captured().plusSeconds(d.seconds()), limits(), 1, true, d);
      review(s, agents, plan, tests);
      return;
    }
    // Historical simulation retains its strategy comparison contract.
    var tests = flat ? candidates(s, null).stream().limit(6).toList() : List.<Evidence>of();
    if (tests.isEmpty() && flat) return;
    var proposal = agents.plan(s, Map.of("candidates", tests, "hourMsk", hour,
        "open", flat ? List.of() : List.of(plans.opening(s.portfolio().positionPlan()).proposal()),
        "limits", limits(), "lite", memory.observation().stream().toList()));
    if (proposal.action() == TradeAction.HOLD) return;
    var match = tests.stream().filter(e -> matches(e, proposal)).findFirst();
    if (flat && match.isEmpty()) return;
    var spec = proposal.spec();
    var d = StrategyRegistry.definition(spec.id(), spec.version());
    var plan = new TradingPlan(UUID.randomUUID(), plans.nextVersion(), s.id(), "SBER", proposal,
        match.map(Evidence::result).orElse(0L), 0, d.entry(), d.exit(), d.cancel(),
        s.captured().plusSeconds(proposal.seconds()), limits(), 1, false);
    review(s, agents, plan, tests);
  }

  private List<Map<String, Object>> research(Snapshot s) {
    try {
      return memory.previousTests(s.captured());
    } catch (RuntimeException unavailable) {
      org.slf4j.LoggerFactory.getLogger(ShadowBook.class).warn("event=evidence_unavailable");
      return List.of();
    }
  }

  private void review(Snapshot s, Agents agents, TradingPlan plan, Object tests) throws Exception {
    var proposal = plan.proposal();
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
      else if (plans.advance(plan, APPROVED, ACTIVE, null) && paperMode)
        notifyTrader(n -> n.planActivated(plan));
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

  private String protection(Portfolio account, Extremes range, Instant opened, Instant now, Decision decision) {
    var reason = risk.limit(account);
    if (reason.isEmpty() && decision != null) reason = decision.hit(account.mark());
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
      if (reason.isEmpty() && decision != null) reason = decision.hit(account.mark());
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
    String reason = protection(account, range, Instant.ofEpochMilli(account.openedMillis()), now, plan.decision());
    var spec = plan.proposal().spec();
    if (reason.isEmpty() && plan.decision() == null) {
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
    var side = account.shorted() ? Side.BUY : Side.SELL;
    var before = account.realized();
    var fill = paper.execute(side, account.qty().doubleValue(), account.mark());
    if (!portfolios.executePlan(portfolio(), account, plan, quote, fill, reason, null))
      throw new IllegalStateException("Повторить защиту с актуальным портфелем");
    var cause = reason.equals("SIGNAL") ? "Защитный сигнал" : reason;
    notifyTrader(n -> n.orderSettled(new TradingNotifier.Receipt(portfolio(), side, fill,
        account.cash(), account.realized().subtract(before), cause)));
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
      if (plan.decision() != null && (!plan.decision().hit(price).isEmpty()
          || range != null && java.util.stream.Stream.of(range.low(), range.high())
              .anyMatch(e -> e.at().isAfter(live.activated())
                  && !plan.decision().hit(BigDecimal.valueOf(e.price())).isEmpty()))) {
        plans.end(plan, INVALIDATED, "LEVEL");
        return;
      }
      if (!q.at().isAfter(live.activated()) || !p.includes(price) || p.action() == TradeAction.HOLD)
        return;
      var account = portfolios.load(portfolio());
      account.update(q.price(), now.atZone(MSK).toLocalDate());
      boolean closing = p.action() == TradeAction.CLOSE;
      if (plan.decision() == null && !closing && p.hourMsk() != now.atZone(MSK).getHour()) return;
      boolean sell = closing ? !account.shorted() : p.action() == TradeAction.OPEN_SHORT;
      var side = sell ? Side.SELL : Side.BUY;
      double qty =
          closing ? account.qty().doubleValue() : risk.size(account, Market.STOCK, Side.BUY);
      if (qty <= 0 || plan.decision() == null && !closing && market.signal(p.frame(), p.spec(), now) != side) return;
      if (paperMode) {
        var before = account.realized();
        var fill = paper.execute(side, qty, price);
        boolean executed = portfolios.executePlan(
            portfolio(),
            account,
            plan,
            q,
            fill,
            null,
            () -> {
              if (!allowed(live.original(), plan)) return false;
              var check = Instant.now();
              var view = market.view(check);
              return q.equals(view.quote())
                  && !market.invalidatedAfter(live.original().captured())
                  && (closing || plan.decision() != null
                      || (p.hourMsk() == check.atZone(MSK).getHour()
                          && market.signal(p.frame(), p.spec(), check) == side));
            });
        if (executed) notifyTrader(n -> n.orderSettled(new TradingNotifier.Receipt(portfolio(),
            side, fill, account.cash(), closing ? account.realized().subtract(before) : null,
            plan.entry())));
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
    String reason = protection(account, range, live.entered(), now, null);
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
