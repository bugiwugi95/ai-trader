package trader.market;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.time.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import trader.client.TInvestClient;
import trader.research.Backtester.Candle;

class SberHistoryTest {
  @Test
  void importsCompleteOfficialResponseWithNoNetwork() throws Exception {
    var api = mock(TInvestClient.class);
    var response = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    var candles = response.putArray("candles");
    for (int i=0;i<180;i++) {
      var bar = candles.addObject().put("isComplete",true)
          .put("time",Instant.ofEpochSecond(i*60L).toString()).put("volume","10");
      for (String column : List.of("open","high","low","close")) bar.putObject(column).put("units","300");
    }
    when(api.stock(eq("MarketDataService/GetCandles"),any())).thenReturn(response);
    var history = new SberHistory(api,"");
    var end = Instant.ofEpochSecond(180*60L);
    var data = history.load(end);
    assertEquals(180,data.bars().size());
    assertEquals("TINVEST:SBER",data.source());
    candles.remove(0);
    assertThrows(java.io.IOException.class,() -> history.load(end));
  }

  @Test
  void rejectsMissingDuplicateAndFuture() {
    var bars = new ArrayList<Candle>();
    for (int i=0;i<180;i++) bars.add(new Candle(Instant.ofEpochSecond(i*60L),1,2,1,1,0));
    assertThrows(IllegalArgumentException.class,() -> SberHistory.checked("test",bars,Instant.EPOCH));
    var last = bars.remove(56);
    assertThrows(IllegalArgumentException.class,() -> SberHistory.checked("test",bars,Instant.now()));
    bars.add(56,last);
    bars.add(56,last);
    assertThrows(IllegalArgumentException.class,() -> SberHistory.checked("test",bars,Instant.now()));
  }

  @Test
  void fallbackNeverClaimsOfficialProvenance(@TempDir Path dir) throws Exception {
    var text = new StringBuilder("SBER_M1_UTC,open,high,low,close,volume\n");
    for (int i=0;i<160;i++) text.append(Instant.ofEpochSecond(i*60L)).append(",1,2,1,2,10\n");
    var file = Files.writeString(dir.resolve("history.csv"),text);
    var history = new SberHistory(mock(TInvestClient.class),file.toString());
    assertEquals("LOCAL:UNVERIFIED",history.load(Instant.now()).source());
    Files.writeString(file,text.toString().replace("Z,",","));
    assertThrows(java.io.IOException.class,() -> history.load(Instant.now()));
  }
}
