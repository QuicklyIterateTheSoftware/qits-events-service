package eu.wohlben.qits.events.api;

import eu.wohlben.qits.events.dto.EventDto;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.Provider;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import org.jboss.logging.Logger;

/**
 * Writes a page of the log <b>whole or not at all</b> (qits-3649).
 *
 * <p>The stock Jackson writer streams into the response through an 8 KiB buffer, so the status line
 * and the first chunks of a page are on the wire before the rest of it has been serialized. When
 * qits-events ran out of heap on 2026-12-09, serialization failed part-way through pages that had
 * already answered {@code 200}, the stream was ended cleanly, and qits-projects and qits-ci read a
 * 200 whose JSON stopped at {@code events[5]} and {@code events[103]} — a parse failure on their
 * side rather than a status they would retry.
 *
 * <p>So this serializes the page into one array first. The page is bounded — at most {@link
 * eu.wohlben.qits.events.control.EventQuery#MAX_LIMIT} rows and {@link
 * eu.wohlben.qits.events.control.EventQuery#MAX_PAGE_BYTES} of payload, or a single larger row — so
 * holding it once costs no more than the stream's own copies did. A failure while serializing
 * happens before anything is written and becomes a {@code 500}. The answer carries its {@code
 * Content-Length}, so a client can tell a short body from a whole one. A failure while writing,
 * after the status is out, resets the HTTP/2 stream (or closes the HTTP/1.1 connection) instead of
 * ending it, so the client sees an error rather than a short 200.
 */
@Provider
@Produces(MediaType.APPLICATION_JSON)
@Priority(Priorities.USER - 100)
@RegisterForReflection(targets = {EventController.ListEventsRequest.Response.class, EventDto.class})
public class EventPageWriter implements MessageBodyWriter<EventController.ListEventsRequest.Response> {

  private static final Logger LOG = Logger.getLogger(EventPageWriter.class);

  @Inject EventPageSerializer serializer;

  @Inject CurrentVertxRequest currentRequest;

  @Override
  public boolean isWriteable(
      Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
    return EventController.ListEventsRequest.Response.class.isAssignableFrom(type);
  }

  @Override
  public void writeTo(
      EventController.ListEventsRequest.Response page,
      Class<?> type,
      Type genericType,
      Annotation[] annotations,
      MediaType mediaType,
      MultivaluedMap<String, Object> httpHeaders,
      OutputStream entityStream)
      throws IOException {
    byte[] body;
    try {
      body = serializer.serialize(page);
    } catch (IOException | RuntimeException unserializable) {
      // Nothing is written yet, so the client gets a status it can act on: retry the same cursor.
      throw new InternalServerErrorException("the event page could not be serialized", unserializable);
    }
    httpHeaders.putSingle(HttpHeaders.CONTENT_LENGTH, body.length);
    try {
      entityStream.write(body);
    } catch (IOException | RuntimeException | Error failed) {
      abort(failed);
      throw failed;
    }
  }

  /**
   * Resets the exchange so a response that may already have sent its status never ends as if it were
   * complete. A reset on a response nothing was written to is harmless: the client sees the request
   * fail, which is the truth.
   */
  private void abort(Throwable cause) {
    try {
      RoutingContext context = currentRequest.getCurrent();
      if (context != null && !context.response().ended()) {
        context.response().reset();
      }
    } catch (RuntimeException couldNotReset) {
      LOG.debugf("Could not reset a failed event page response: %s", couldNotReset.getMessage());
    }
    LOG.warnf("An event page failed while it was being written; the stream was reset: %s", cause);
  }
}
