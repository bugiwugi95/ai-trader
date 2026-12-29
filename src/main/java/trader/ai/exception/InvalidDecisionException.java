package trader.ai.exception;

/** Only fixed validation messages may be shown in reports. */
public final class InvalidDecisionException extends IllegalArgumentException {
  public InvalidDecisionException(String reason) {
    super(reason);
  }
}
