package trader.market.client;

import java.time.Instant;
import java.util.*;
import trader.TestSettings;
import trader.market.client.SberMarket.*;

public class ShadowMarket {
  public boolean shorted;
  public final SberMarket market = new SberMarket(e -> {}, TestSettings.stock());

  public void disconnect() {
    market.disconnected();
  }

  public void quote(double price, Instant at) {
    market.status(true, at);
    market.price(new MarketDataProvider.Quote(price, at), at);
    for (var frame : List.of(Frame.M1, Frame.M5)) {
      var bars = new ArrayList<Bar>();
      long end = at.getEpochSecond() / frame.seconds() * frame.seconds();
      for (int i = 40; i > 0; i--)
        bars.add(new Bar(end - i * frame.seconds(), shorted ? 299 + i : 301 - i, 100));
      market.merge(frame, bars, at);
    }
  }
}
