package eu.wohlben.qits.events.error;

/** Events error mapped to HTTP 403 by the web layer. */
public class ForbiddenException extends EventsException {

  public ForbiddenException(String message) {
    super(403, message);
  }
}
