package trader.telegram;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class BotTest {
  @Test
  void privateOwnerOnly() throws Exception {
    var mapper = new ObjectMapper();
    var owner = mapper.readTree("{\"from\":{\"id\":42},\"chat\":{\"id\":42,\"type\":\"private\"}}");
    var guest = mapper.readTree("{\"from\":{\"id\":7}}");
    assertTrue(Bot.allowed(42, owner, owner));
    assertFalse(Bot.allowed(42, guest, owner));
    assertFalse(Bot.allowed(42, owner, guest));
    assertFalse(Bot.allowed(0, guest, guest));
  }
}
