package trader.trading.scheduler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.scheduling.TaskScheduler;
import trader.market.client.SberMarket;
import trader.trading.dto.CycleReport;
import trader.trading.event.TradingNotifier;
import trader.trading.repository.CycleRepository;
import trader.trading.service.TradingEngine;

class TradingSchedulerTest {
  final TradingEngine engine = mock(TradingEngine.class);
  final TaskScheduler tasks = mock(TaskScheduler.class);
  final CycleRepository history = mock(CycleRepository.class);
  final TradingNotifier notifier = mock(TradingNotifier.class);
  final List<Runnable> jobs = new ArrayList<>();
  TradingScheduler scheduler;

  @Test
  void resumeRunsOnlyOneCurrentCycleWhenActive() {
    scheduler.resume();
    assertTrue(jobs.isEmpty());
    when(engine.active()).thenReturn(true);
    scheduler.resume();
    assertEquals(1, jobs.size());
    var before = Instant.now();
    jobs.getFirst().run();
    verify(engine).analyze();
    assertEquals(2, jobs.size());
    assertFalse(scheduler.next().isBefore(before.plusSeconds(900)));
  }

  @BeforeEach
  void setup() {
    when(tasks.schedule(any(Runnable.class), any(Instant.class)))
        .thenAnswer(
            invocation -> {
              jobs.add(invocation.getArgument(0));
              return null;
            });
    scheduler = new TradingScheduler(engine, tasks, history, notifier, 15);
  }

  @Test
  void immediateStartRejectsStaleAndOverlappingJobs() {
    when(history.notificationsEnabled()).thenReturn(true);
    when(engine.analyze())
        .thenAnswer(
            invocation -> {
              assertTrue(scheduler.busy());
              scheduler.start();
              return List.of();
            });
    scheduler.start();
    assertFalse(scheduler.next().isAfter(Instant.now()));
    scheduler.start();
    jobs.getFirst().run();
    verifyNoInteractions(engine);
    Instant before = Instant.now();
    jobs.get(1).run();
    verify(engine).analyze();
    verify(notifier).cycleCompleted(any());
    assertEquals(3, jobs.size());
    assertFalse(scheduler.next().isBefore(before.plusSeconds(900)));
    scheduler.stop();
    jobs.getLast().run();
    verify(engine).eventDriven();
    verifyNoMoreInteractions(engine);
    assertNull(scheduler.next());
  }

  @Test
  void mutedCycleStillPersists() {
    scheduler.start();
    jobs.getFirst().run();
    verify(history).save(any());
    verifyNoInteractions(notifier);
  }

  @Test
  void failureDoesNotBreakSchedule() {
    when(engine.analyze()).thenThrow(new IllegalStateException());
    scheduler.start();
    jobs.getFirst().run();
    assertNotNull(scheduler.failure());
    assertNotNull(scheduler.next());
    assertFalse(scheduler.busy());
  }

  @Test
  void notificationFailureKeepsHistoryAndSchedule() {
    when(history.notificationsEnabled()).thenReturn(true);
    doThrow(new IllegalStateException()).when(notifier).cycleCompleted(any());
    scheduler.start();
    jobs.getFirst().run();
    verify(history).save(any());
    assertEquals("Ошибка отправки сводки", scheduler.failure());
    assertNotNull(scheduler.next());
  }

  @Test
  void duplicateMarketWaitIsSavedButNotSent() {
    var waiting =
        new CycleReport.Result(
            "Вирт SBER Алго",
            "SBER",
            "₽",
            null,
            null,
            null,
            "Нет свежих котировок",
            "Рынок закрыт",
            null,
            false);
    var last = new CycleReport(Instant.now(), null, List.of(waiting), false);
    when(engine.analyze()).thenReturn(last.results());
    when(history.notificationsEnabled()).thenReturn(true);
    when(history.latest()).thenReturn(Optional.of(last));
    scheduler.start();
    jobs.getFirst().run();
    verify(history).save(any());
    verifyNoInteractions(notifier);
  }

  @Test
  void eventDrivenModeWaitsForNewCloseAndIgnoresReplays() {
    when(engine.eventDriven()).thenReturn(true);
    scheduler.start();
    jobs.getFirst().run();
    assertEquals(1, jobs.size());
    var now = Instant.now();
    for (int seconds : new int[] {0, 0, -900})
      scheduler.marketEvent(
          new SberMarket.Event(
              SberMarket.Type.CANDLE_CLOSED, now.plusSeconds(seconds), SberMarket.Frame.M15, 300));
    assertEquals(2, jobs.size());
    jobs.getLast().run();
    verify(engine, times(2)).analyze();
    assertNull(scheduler.next());
  }
}
