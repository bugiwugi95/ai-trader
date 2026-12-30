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
import trader.risk.service.RiskService;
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
    TradingNotifier notifier,
    SberMarket market,
    RiskService risk,
    PaperTradingService paper,
    @org.springframework.beans.factory.annotation.Value("${agent.multi-paper:false}")
        boolean paperMode) {
  private void notifyTrader(java.util.function.Consumer<TradingNotifier> event) {
    if (notifier == null) return;
    try {
      event.accept(notifier);
    } catch (RuntimeException unavailable) {
      org.slf4j.LoggerFactory.getLogger(ShadowBook.class).warn("event=trade_notification_failed");
    }
  }

  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ShadowBook.class);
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

  private boolean allowed(Snapshot s, TradingPlan plan) {
    var p = plan.proposal();
    if (plan.paper() != paperMode || plan.decision() == null) return false;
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
      return current.positionPlan() != null
          && current.positionPlan().equals(s.portfolio().positionPlan());
    }
    return current.qty().signum() == 0;
  }

  private Map<String, Object> positionContext(Snapshot s) {
    var p = s.portfolio();
    if (p.qty().signum() == 0) return Map.of();
    var opening = plans.opening(p.positionPlan());
    var d = opening.decision();
    var facts = new LinkedHashMap<String, Object>();
    facts.put("heldSeconds", Duration.between(Instant.ofEpochMilli(p.openedMillis()), s.captured()).toSeconds());
    facts.put("netIfClosed", paper.netIfClosed(p, p.mark()));
    facts.put("breakEvenQuote", paper.breakEvenQuote(p));
    facts.put("originalReason", opening.entry());
    facts.put("frame", opening.proposal().frame());
    if (d != null) {
      facts.put("levelNow", d.levelAt(p.mark()));
      facts.put("stop", d.stop());
      facts.put("netAtStop", paper.netIfClosed(p, d.stop()));
      facts.put("target", d.target());
      facts.put("netAtTarget", paper.netIfClosed(p, d.target()));
    }
    return facts;
  }

  public void propose(Snapshot s, Agents agents) throws Exception {
    boolean flat = s.portfolio().qty().signum() == 0;
    int hour = s.captured().atZone(MSK).getHour();
    if (portfolios.pending(portfolio()).isPresent()) {
      LOG.info("event=max_skipped snapshot={} reason=PENDING", s.id());
      return;
    }
    var quote = BigDecimal.valueOf(s.market().quote().price());
    var d = agents.decide(s, Map.of("limits", Map.of("position", settings.position(),
        "fee", settings.fee(), "slippage", settings.slippage(), "lot", Market.STOCK.step()),
        "entry", flat ? Map.of("LONG", paper.estimateEntry(false, quote, quote),
            "SHORT", paper.estimateEntry(true, quote, quote)) : Map.of(),
        "rejections", memory.costRejections(s.captured(), paperMode),
        "lite", advice(AgentRole.OBSERVER, trader.shadow.dto.AgentResponse.Observation.class),
        "ultra", advice(AgentRole.ANALYST, trader.shadow.dto.AgentResponse.Analysis.class),
        "experience", experience(s), "research", research(s), "open", positionContext(s)));
    LOG.info("event=max_decision snapshot={} action={} frame={} range={}..{} stop={} target={} cancel={} ttl={} reason={}",
        s.id(), d.action(), d.frame(), d.low(), d.high(), d.stop(), d.target(), d.cancelAt(), d.seconds(),
        d.reason().replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", " "));
    if (d.action() == TradeAction.HOLD) return;
    if (d.cancelled(BigDecimal.valueOf(s.market().quote().price()))) {
      LOG.info("event=max_rejected snapshot={} reason=LEVEL", s.id());
      return;
    }
    var plan = new TradingPlan(UUID.randomUUID(), plans.nextVersion(), s.id(), "SBER", d.proposal(hour),
        0, 0, d.reason(), flat ? "Стоп или цель" : "Закрытие позиции",
        flat ? "Касание уровня отмены или цели до входа, истечение срока" : "Истечение срока",
        s.captured().plusSeconds(d.seconds()), limits(), 1, paperMode, d);
    activate(s, plan);
  }

  private <T> List<T> advice(AgentRole role, Class<T> type) {
    try {
      return memory.latest(role, type).stream().toList();
    } catch (RuntimeException unavailable) {
      LOG.warn("event=advice_unavailable role={}", role);
      return List.of();
    }
  }

  private List<AgentMemory.Experience> experience(Snapshot s) {
    if (!paperMode) return List.of();
    try {
      return memory.experience(s.captured());
    } catch (RuntimeException unavailable) {
      LOG.warn("event=experience_unavailable");
      return List.of();
    }
  }

  private List<Map<String, Object>> research(Snapshot s) {
    try {
      return memory.previousTests(s.captured());
    } catch (RuntimeException unavailable) {
      org.slf4j.LoggerFactory.getLogger(ShadowBook.class).warn("event=evidence_unavailable");
      return List.of();
    }
  }

  private void activate(Snapshot s, TradingPlan plan) {
    if (!plans.draft(plan, s)) {
      LOG.info("event=max_skipped snapshot={} reason=BUSY_OR_STOPPED", s.id());
      return;
    }
    try {
      // The persisted REVIEW transition records Java admission for a Max plan.
      if (!plans.advance(plan, DRAFT, REVIEW, null)) return;
      if (!validPlan(s, plan)) {
        plans.end(plan, REJECTED, "STALE_OR_INADMISSIBLE");
        return;
      }
      var d = plan.decision();
      if (rejectEntry(plan, d.action() == TradeAction.OPEN_SHORT ? d.low() : d.high(), REJECTED))
        return;
      if (!plans.advance(plan, REVIEW, APPROVED, new Review(Verdict.APPROVE, Reason.OK))) return;
      if (plans.advance(plan, APPROVED, ACTIVE, null)) {
        LOG.info("event=max_active snapshot={} plan={} paper={} waiting=NEW_QUOTE_IN_RANGE",
            s.id(), plan.id(), paperMode);
        if (paperMode) notifyTrader(n -> n.planActivated(plan));
      }
    } catch (RuntimeException e) {
      plans.end(plan, REJECTED, "JAVA_FAILED");
      throw e;
    }
  }

  private boolean rejectEntry(TradingPlan plan, BigDecimal price, State state) {
    var d = plan.decision();
    if (d.action() == TradeAction.CLOSE || d.action() == TradeAction.HOLD) return false;
    var estimate = paper.estimateEntry(d.action() == TradeAction.OPEN_SHORT, price, d.target());
    if (estimate.net().signum() > 0) return false;
    plans.end(plan, state, "NON_POSITIVE_NET " + d.action() + " entry=" + price
        + " target=" + d.target() + " breakEvenQuote=" + estimate.breakEvenQuote()
        + " fees=" + estimate.fees() + " slippage=" + estimate.slippage() + " net=" + estimate.net());
    return true;
  }

  private boolean validPlan(Snapshot s, TradingPlan plan) {
    Instant now = Instant.now();
    var frame = plan.proposal().frame();
    var view = market.view(now);
    return !plan.decision().cancelled(BigDecimal.valueOf(view.quote().price()))
        && now.isBefore(plan.expires())
        && now.isBefore(s.market().quote().at().plusSeconds(60))
        && Objects.equals(view.starts().get(frame), s.market().starts().get(frame))
        && allowed(s, plan);
  }

  public record Extremes(SberMarket.Event low, SberMarket.Event high) {
    public Extremes add(SberMarket.Event e) {
      return new Extremes(e.price() < low.price() ? e : low, e.price() > high.price() ? e : high);
    }
  }

  private String protection(Portfolio account, Extremes range, Instant opened, Instant now, Decision decision) {
    var reason = decision == null ? risk.limit(account) : decision.hit(account.mark());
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
      reason = decision == null ? risk.limit(account) : decision.hit(account.mark());
      account.update(mark.doubleValue(), day);
      if (!reason.isEmpty()) return reason;
      if (decision == null) {
        reason = risk.limit(account);
        if (!reason.isEmpty()) return reason;
      }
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
      if (plan.decision().cancelled(price)
          || range != null && java.util.stream.Stream.of(range.low(), range.high())
              .anyMatch(e -> e.at().isAfter(live.activated())
                  && plan.decision().cancelled(BigDecimal.valueOf(e.price())))) {
        plans.end(plan, INVALIDATED, "LEVEL");
        return;
      }
      if (!q.at().isAfter(live.activated()) || !p.includes(price))
        return;
      var account = portfolios.load(portfolio());
      account.update(q.price(), now.atZone(MSK).toLocalDate());
      boolean closing = p.action() == TradeAction.CLOSE;
      boolean sell = closing ? !account.shorted() : p.action() == TradeAction.OPEN_SHORT;
      var side = sell ? Side.SELL : Side.BUY;
      double qty =
          closing ? account.qty().doubleValue() : risk.maxPaperEntrySize(account);
      if (qty <= 0) {
        plans.end(plan, INVALIDATED, "ZERO_SIZE");
        return;
      }
      if (rejectEntry(plan, price, INVALIDATED)) return;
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
                  && view.frames().containsKey(p.frame());
            });
        LOG.info("event=max_execution plan={} action={} executed={} reason={}", plan.id(), p.action(),
            executed, executed ? "FILLED" : "STATE_OR_QUOTE_CHANGED");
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
      account.apply(p.action(), paper.execute(p.action() == TradeAction.OPEN_SHORT ? Side.SELL : Side.BUY,
          live.quantity(), live.entry()));
    }
    account.update(q.price(), now.atZone(MSK).toLocalDate());
    String reason = protection(account, range, live.entered(), now, plan.decision());
    if (close) reason = "CLOSE";
    else if (reason.isEmpty() && expired) reason = "TTL";
    else if (plan.decision() == null && reason.isEmpty() && market.signal(p.frame(), p.spec(), now) == p.spec().closing())
      reason = "SIGNAL";
    if (reason.isEmpty()) return;
    var exit = close ? live.entry() : price;
    var sell = paper.execute(account.shorted() ? Side.BUY : Side.SELL, live.quantity(), exit);
    var before = account.realized();
    account.apply(TradeAction.CLOSE, sell);
    var net = account.realized().subtract(before);
    plans.execute(plan, q.at(), exit, net, reason);
  }
}
