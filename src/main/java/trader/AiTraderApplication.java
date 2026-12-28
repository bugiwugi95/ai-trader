package trader;

import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class AiTraderApplication {
  // A new JVM takes ownership at startup. Older schedulers cannot submit fresh work.
  public static final java.util.UUID INSTANCE = java.util.UUID.randomUUID();

  public static void main(String[] args) {
    SpringApplication.run(AiTraderApplication.class, args);
  }
}
