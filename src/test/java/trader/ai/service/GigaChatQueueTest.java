package trader.ai.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import trader.TestSettings;
import trader.ai.client.AiProvider;
import trader.ai.repository.DecisionRepository;
import trader.ai.service.GigaChatQueue.Key;
import trader.config.TradingProperties.*;

class GigaChatQueueTest {
  final DecisionRepository db = mock(DecisionRepository.class);
  final CountDownLatch started = new CountDownLatch(1);
  final CountDownLatch release = new CountDownLatch(1);
  final List<String> calls = new CopyOnWriteArrayList<>();
  final GigaChatQueue queue =
      new GigaChatQueue(
          (m, prompt) -> {
            calls.add(prompt);
            started.countDown();
            try {
              if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException(e);
            }
            return new AiProvider.Reply(50, true, "{}");
          },
          TestSettings.stock(),
          db);

  @BeforeEach
  void setup() {
    when(db.reserve(anyString(), anyString(), any(), any(), eq(5000L), eq(1536), any()))
        .thenReturn(OptionalLong.of(42));
  }

  @AfterEach
  void close() {
    release.countDown();
    queue.shutdown();
  }

  Key key(Purpose purpose) {
    return new Key("test", Mode.MULTI_AGENT, Model.PRO, purpose, UUID.randomUUID());
  }

  @Test
  void completionCanSubmitSameKeyAfterWorkerReleasesIt() throws Exception {
    var key = key(Purpose.TRADING);
    var end = Instant.now().plusSeconds(10);
    var next = queue.submit(key, "first", end)
        .thenCompose(answer -> queue.submit(key, "second", end));
    release.countDown();
    next.get(3, TimeUnit.SECONDS);
    assertEquals(List.of("first", "second"), calls);
  }

  @Test
  void expiredBeforeCountDoesNotReachProvider() {
    var provider = mock(AiProvider.class);
    var executor = new GigaChatRequestExecutor(provider, TestSettings.stock(), db);
    var job = new GigaChatQueue.Job(key(Purpose.TRADING), "expired", Instant.EPOCH,
        new CompletableFuture<>());
    assertThrows(TimeoutException.class, () -> executor.request(job));
    verifyNoInteractions(provider);
  }

  @Test
  void failedCountDoesNotReserveOrGenerate() {
    var provider = mock(AiProvider.class);
    when(provider.promptTokens(Model.PRO, "test")).thenThrow(new IllegalStateException());
    var other = new GigaChatQueue(provider, TestSettings.stock(), db);
    try {
      assertThrows(
          CompletionException.class,
          () -> other.submit(key(Purpose.RESEARCH), "test", Instant.now().plusSeconds(5)).join());
      verify(provider, never()).ask(any(), anyString());
      verify(db, never())
          .reserve(any(), any(), any(), any(), anyLong(), anyInt(), any());
    } finally {
      other.shutdown();
    }
  }

  @Test
  void waitingResearchGetsATurnAfterFourTradingCalls() throws Exception {
    var end = Instant.now().plusSeconds(10);
    var all = new ArrayList<CompletableFuture<?>>();
    all.add(queue.submit(key(Purpose.TRADING), "first", end));
    assertTrue(started.await(2, TimeUnit.SECONDS));
    all.add(queue.submit(key(Purpose.RESEARCH), "pro", end));
    for (int i = 0; i < 6; i++) all.add(queue.submit(key(Purpose.TRADING), "trade", end));
    release.countDown();
    CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
    assertEquals(4, calls.indexOf("pro"));
  }

  @Test
  void liteGetsATurnDuringPlanningBurst() throws Exception {
    var end = Instant.now().plusSeconds(10);
    var all = new ArrayList<CompletableFuture<?>>();
    all.add(queue.submit(key(Purpose.RESEARCH), "running", end));
    assertTrue(started.await(2, TimeUnit.SECONDS));
    all.add(
        queue.submit(
            new Key("test", Mode.MULTI_AGENT, Model.LITE, Purpose.TRADING, UUID.randomUUID()),
            "lite",
            end));
    for (int i = 0; i < 9; i++)
      all.add(
          queue.submit(
              new Key("test", Mode.MULTI_AGENT, Model.MAX, Purpose.TRADING, UUID.randomUUID()),
              "max" + i,
              end));
    release.countDown();
    CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
    assertEquals("max0", calls.get(1));
    assertTrue(calls.indexOf("lite") <= 5);
  }

  @Test
  void planningPassesQueuedObservation() throws Exception {
    var end = Instant.now().plusSeconds(10);
    var first = queue.submit(key(Purpose.RESEARCH), "running", end);
    assertTrue(started.await(2, TimeUnit.SECONDS));
    var lite =
        queue.submit(
            new Key("test", Mode.MULTI_AGENT, Model.LITE, Purpose.TRADING, UUID.randomUUID()),
            "lite",
            end);
    var ultra =
        queue.submit(
            new Key("test", Mode.MULTI_AGENT, Model.ULTRA, Purpose.TRADING, UUID.randomUUID()),
            "ultra",
            end);
    release.countDown();
    CompletableFuture.allOf(first, lite, ultra).get(2, TimeUnit.SECONDS);
    assertEquals(List.of("running", "ultra", "lite"), calls);
  }

  @Test
  void serializedTradingBeforeResearchAndDeduplication() throws Exception {
    var running = key(Purpose.RESEARCH);
    Instant end = Instant.now().plusSeconds(10);
    var first = queue.submit(running, "first", end);
    assertTrue(started.await(2, TimeUnit.SECONDS));
    assertThrows(RejectedExecutionException.class, () -> queue.submit(running, "duplicate", end));
    var second = queue.submit(key(Purpose.RESEARCH), "research", end);
    var third = queue.submit(key(Purpose.TRADING), "trade", end);
    assertEquals(List.of("first"), calls);
    release.countDown();
    CompletableFuture.allOf(first, second, third).get(2, TimeUnit.SECONDS);
    assertEquals(List.of("first", "trade", "research"), calls);
    verify(db, times(2))
        .reserve(
            eq("test"),
            eq(Model.PRO.id),
            any(),
            eq(Purpose.RESEARCH),
            eq(5000L),
            eq(1536),
            any());
    verify(db, times(3)).tokens(42, 50);
  }

  @Test
  void boundedAndExpiredTasksDoNotSpend() throws Exception {
    Instant end = Instant.now().plusSeconds(10);
    queue.submit(key(Purpose.TRADING), "first", end);
    assertTrue(started.await(2, TimeUnit.SECONDS));
    var expired = queue.submit(key(Purpose.RESEARCH), "expired", Instant.now().plusMillis(100));
    assertThrows(ExecutionException.class, () -> expired.get(2, TimeUnit.SECONDS));
    var backlog = new ArrayList<CompletableFuture<?>>();
    for (int i = 0; i < GigaChatQueue.CAPACITY; i++)
      backlog.add(queue.submit(key(Purpose.RESEARCH), "research", end));
    assertThrows(
        RejectedExecutionException.class, () -> queue.submit(key(Purpose.RESEARCH), "full", end));
    var trade = queue.submit(key(Purpose.TRADING), "trade", end);
    assertTrue(backlog.getLast().isCancelled());
    backlog.forEach(f -> f.cancel(false));
    release.countDown();
    trade.get(2, TimeUnit.SECONDS);
    assertEquals(List.of("first", "trade"), calls);
    verify(db, times(2))
        .reserve(anyString(), anyString(), any(), any(), anyLong(), anyInt(), any());
  }

  @Test
  void lateAnswerIsDiscardedButCharged() throws Exception {
    var timeout = queue.submit(key(Purpose.TRADING), "slow", Instant.now().plusMillis(300));
    assertTrue(started.await(2, TimeUnit.SECONDS));
    assertInstanceOf(
        TimeoutException.class,
        assertThrows(ExecutionException.class, () -> timeout.get(2, TimeUnit.SECONDS)).getCause());
    release.countDown();
    verify(db, timeout(2000)).tokens(42, 50);
    verify(db, timeout(2000)).reject(42, "Ответ устарел");
  }

  @Test
  void evictionCallbackCannotOverfillQueue() throws Exception {
    var end = Instant.now().plusSeconds(10);
    queue.submit(key(Purpose.TRADING), "first", end);
    assertTrue(started.await(2, TimeUnit.SECONDS));
    for (int i = 0; i < GigaChatQueue.CAPACITY - 1; i++)
      queue.submit(key(Purpose.TRADING), "waiting", end);
    var evicted = queue.submit(key(Purpose.RESEARCH), "last", end);
    var callback =
        evicted.handle(
            (ignored, error) -> {
              assertThrows(
                  RejectedExecutionException.class,
                  () -> queue.submit(key(Purpose.RESEARCH), "reenter", end));
              return true;
            });
    queue.submit(key(Purpose.TRADING), "replace", end);
    assertTrue(callback.get(2, TimeUnit.SECONDS));
  }
}
