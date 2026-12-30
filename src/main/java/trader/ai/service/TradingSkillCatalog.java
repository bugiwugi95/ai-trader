package trader.ai.service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import trader.config.TradingProperties.AgentRole;

@Component
public final class TradingSkillCatalog {
  public record Skill(
      String id, int version, Set<AgentRole> roles, String sha256, String markdown) {}

  private final Map<String, String> hashes = new HashMap<>();

  public TradingSkillCatalog() throws IOException {
    for (String line : new String(read("catalog.txt"), StandardCharsets.UTF_8).lines().toList()) {
      if (!line.matches("[a-z]+(-[a-z]+)* [1-9][0-9]* [a-f0-9]{64}"))
        throw new IOException("Некорректный каталог");
      String[] parts = line.split(" ");
      if (hashes.put(parts[0] + " " + parts[1], parts[2]) != null)
        throw new IOException("Дублирование навыка");
    }
    if (hashes.isEmpty()) throw new IOException("Пустой каталог");
  }

  private static byte[] read(String file) throws IOException {
    try (var in = new ClassPathResource("trading-skills/" + file).getInputStream()) {
      var bytes = in.readNBytes(16385);
      if (bytes.length > 16384) throw new IOException("Превышен размер навыка");
      return bytes;
    }
  }

  public int version(String id) {
    return switch (id) {
      case "market-analysis" -> 2;
      case "risk-management" -> 3;
      case "strategy-selection" -> 4;
      default -> 1;
    };
  }

  public Skill load(String id, int version, AgentRole role) throws IOException {
    var hash = hashes.get(id + " " + version);
    if (hash == null) throw new IllegalArgumentException("Навык или версия не разрешены");
    var skill = verify(id, version, hash, read(id + (version == 1 ? "" : "-v" + version) + ".md"));
    if (!skill.roles.contains(role)) throw new IllegalArgumentException("Роль не разрешена");
    return skill;
  }

  static Skill verify(String id, int version, String expected, byte[] bytes) throws IOException {
    String digest;
    try {
      digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
    if (!digest.equals(expected)) throw new IOException("Нарушена целостность навыка");
    String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n", 6);
    if (lines.length != 6
        || !lines[0].equals("---")
        || !lines[1].equals("id: " + id)
        || !lines[2].equals("version: " + version)
        || !lines[3].startsWith("roles: ")
        || !lines[4].equals("---")
        || lines[5].isBlank()) throw new IOException("Ошибка метаданных");
    var roles = EnumSet.noneOf(AgentRole.class);
    for (var role : lines[3].substring(7).split(",")) roles.add(AgentRole.valueOf(role));
    return new Skill(id, version, Set.copyOf(roles), digest, lines[5]);
  }
}
