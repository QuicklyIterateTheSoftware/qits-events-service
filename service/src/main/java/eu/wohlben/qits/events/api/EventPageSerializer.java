package eu.wohlben.qits.events.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;

/**
 * Turns a page of the log into the bytes {@link EventPageWriter} sends — the whole page, before
 * anything is written (qits-3649). A bean of its own so a test can make serialization fail and
 * watch what the client is told.
 */
@ApplicationScoped
public class EventPageSerializer {

  @Inject ObjectMapper objectMapper;

  public byte[] serialize(EventController.ListEventsRequest.Response page) throws IOException {
    return objectMapper.writeValueAsBytes(page);
  }
}
