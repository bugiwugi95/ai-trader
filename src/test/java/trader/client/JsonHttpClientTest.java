package trader.client;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class JsonHttpClientTest {
  @Test
  void scopesProviderTrustToExactHostsOnRender() throws Exception {
    var env = new MockEnvironment();
    var local = new JsonHttpClient(new ObjectMapper(), env);
    var telegram = URI.create("https://api.telegram.org");
    var giga = URI.create("https://api.giga.chat");
    assertSame(local.clientFor(telegram), local.clientFor(giga));
    env.setActiveProfiles("render");
    var render = new JsonHttpClient(new ObjectMapper(), env);
    var provider = render.clientFor(giga);
    assertSame(provider, render.clientFor(URI.create("https://ngw.devices.sberbank.ru:9443")));
    assertSame(
        provider, render.clientFor(URI.create("https://sandbox-invest-public-api.tbank.ru")));
    assertNotSame(provider.sslContext(), render.clientFor(telegram).sslContext());
    assertSame(
        render.clientFor(telegram), render.clientFor(URI.create("https://api.giga.chat.example")));
  }
}
