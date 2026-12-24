package trader.ai;

/** Only fixed validation messages may be shown in reports. */
public final class InvalidDecisionException extends IllegalArgumentException {
  InvalidDecisionException(String reason) {
    super(reason);
  }
}
