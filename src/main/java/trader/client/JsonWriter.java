package trader.client;

import com.fasterxml.jackson.databind.ObjectMapper;

public final class JsonWriter {
  private JsonWriter() {}

  public static String write(ObjectMapper mapper, Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalArgumentException("Ошибка JSON", e);
    }
  }
}
