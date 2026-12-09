package eu.wohlben.qits.events.contracts;

import eu.wohlben.qits.events.control.EventService;
import eu.wohlben.qits.events.entity.Event;
import eu.wohlben.qits.events.error.NotFoundException;
import eu.wohlben.qits.events.persistence.EventRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * <b>qits-events' provider states</b> (epic qits-112): each seeds the events one consumer
 * situation needs and hands back their ids as parameters.
 *
 * <p>Two callers. {@link GoldenMasterRecordingTest} runs a state before recording each operation
 * that names it, and {@link ConsumerPactVerificationTest}'s {@code @State} methods delegate here.
 * Both call {@link #cleanUp()} afterwards: the events table is shared by every test in the run, and
 * a list answer must not carry another state's leftovers.
 *
 * <p><b>The events lie in the year 2100</b>, so they are the newest rows whatever else the test
 * database holds, and a list of the newest 20 always contains them. The recorder freezes every
 * instant anyway, so the year never reaches a golden master.
 *
 * <p><b>Every seeded event names its publisher</b> — the service that really dispatches that name
 * on the estate ({@link #publisherOf}) — so the recorded answers carry a non-null {@code publisher}
 * a consumer pact can bind by type. A null would only let it bind the key.
 */
@ApplicationScoped
public class ProviderStates {

  public static final String A_FEW_RECENT_EVENTS = "a few recent events";
  public static final String NO_EVENTS = "no events";
  public static final String THE_NEWEST_EVENT = "the newest event";
  public static final String ONE_SOFTWARE_RELEASE_EVENT = "one SoftwareRelease event";
  public static final String ONE_DEPLOYMENT_ACTIVE_EVENT = "one DeploymentActive event";
  public static final String ONE_SCM_RELEASE_EVENT = "one SCMRelease event";
  public static final String EVENTS_TO_CATCH_UP_ON = "events to catch up on";
  public static final String EVENTS_TO_CATCH_UP_ON_FIFTY_AT_A_TIME =
      "events to catch up on, fifty at a time";
  public static final String EVENTS_IN_A_WINDOW = "events in a window to page back through";
  public static final String SOFTWARE_RELEASES_TO_CATCH_UP_ON =
      "SoftwareRelease events to catch up on";
  public static final String DEPLOYMENTS_TO_CATCH_UP_ON = "DeploymentActive events to catch up on";
  public static final String SCM_RELEASES_TO_CATCH_UP_ON = "SCMRelease events to catch up on";
  public static final String PROJECT_LIFECYCLE_EVENTS = "project lifecycle events";
  public static final String MORE_THAN_A_PAGE_OF_DEPLOYMENTS =
      "more than a page of DeploymentActive events";

  /** The library's catch-up page size: the state seeds one event more. */
  public static final int PAGE = 200;
  public static final String A_REPOSITORY_WITH_A_RELEASE = "a repository with a release";
  public static final String A_REPOSITORY_WITH_A_FINALIZED_RELEASE_REQUEST =
      "a repository with a finalized release request";
  public static final String NO_EVENT_WITH_THE_GIVEN_ID = "no event with the given id";
  public static final String AN_EVENT_WITH_THE_GIVEN_ID = "an event with the given id";
  public static final String THE_SAME_EVENT_PUBLISHED_BEFORE = "the same event published before";
  public static final String EVENTS_OF_TWO_NAMES = "events of two names";
  public static final String NO_EVENT_RECORDED_BY_HAND = "no event recorded by hand";
  public static final String A_PROJECT_WITH_RECENT_EVENTS = "a project with recent events";
  public static final String A_PROJECT_WITH_RECENT_EVENTS_FILTERED_BY_NAME =
      "a project with recent events, filtered by name";
  public static final String A_PROJECT_WITH_NO_EVENTS = "a project with no events";
  public static final String A_PROJECT_WITH_RECENT_EVENTS_READ_BY_ITS_SLUG =
      "a project with recent events, read by its slug";
  public static final String AN_EVENT_OF_A_PROJECT_WITH_A_CAUSE_AND_EFFECTS =
      "an event of a project with a cause and effects";
  public static final String THE_CAUSE_OF_A_PROJECT_EVENT = "the cause of a project event";
  public static final String AN_EVENT_OF_A_PROJECT_WITH_NO_EFFECTS =
      "an event of a project with no effects";

  /**
   * The project the event detail page's states seed into: qits-projects' {@code a project exists}
   * id, which the landing shell routes under. It is literally {@code …0001} in the payloads and,
   * pinned in the committed index, freezes to itself ({@link Freezer#seed(Map, Map)}).
   */
  static final String THE_PROJECT_ID = "00000000-0000-4000-8000-000000000001";

  /** The name an event recorded by hand carries: no other state seeds one. */
  static final String MANUAL_NAME = "ManualNote";

  /**
   * The event a person records by hand ({@code POST}), every field present. The provider mints its
   * id, so {@link #cleanUp()} removes it by {@link #MANUAL_NAME}.
   */
  public static final String RECORDED_BY_HAND =
      "{\"name\":\"" + MANUAL_NAME + "\",\"occurredAt\":\"2100-01-01T00:00:00Z\","
          + "\"payload\":\"{\\\"note\\\":\\\"recorded by hand\\\"}\","
          + "\"description\":\"recorded by hand\",\"parentId\":null,\"environment\":null,"
          + "\"publisher\":\"eu.wohlben.qits:qits-events-frontend\"}";

  /**
   * The cursor a catch-up page resumes after: the instant just before every event a state seeds,
   * and the lowest id. Paging forward from it reads exactly the state's own events, whatever older
   * rows the shared test database holds.
   */
  public static final String CURSOR_BEFORE_THE_STATE =
      "2100-01-01T00:00:00Z,00000000-0000-0000-0000-000000000000";

  /**
   * The envelope every publish state sends; {@code {eventId}} is the state's param. It names its
   * {@code publisher}, as a stamping publisher's outbox does; a consumer pact built before the field
   * sends none, which the provider accepts as null.
   */
  public static final String PUBLISHED_ENVELOPE =
      "{\"name\":\"DeploymentActive\",\"occurredAt\":\"2026-01-01T00:00:00Z\","
          + "\"payload\":\"{\\\"application\\\":\\\"qits-eventstream-pact\\\"}\","
          + "\"description\":null,\"parentId\":null,\"environment\":null,"
          + "\"publisher\":\"eu.wohlben.qits:qits-deployments-service\"}";

  /** The publisher {@link #PUBLISHED_ENVELOPE} names. */
  private static final String PUBLISHED_PUBLISHER = "eu.wohlben.qits:qits-deployments-service";

  /**
   * The {@code sender} every seeded event is stamped with (qits-3552): the {@code @TestSecurity}
   * caller of {@code GoldenMasterRecordingTest} and {@code ConsumerPactVerificationTest}. It has to
   * be that caller, not a client id per publisher: the replay and reused-id states are PUT again by
   * that caller, and a stored sender that differed would answer 403 before the fields were compared.
   */
  private static final String SEEDED_SENDER = "qits-ci";

  /** The payload {@link #PUBLISHED_ENVELOPE} carries. */
  private static final String PUBLISHED_PAYLOAD = "{\"application\":\"qits-eventstream-pact\"}";

  /**
   * What a state hands back: its parameters, keys sorted, and its unique tokens (none here).
   *
   * @param params the state's parameters, keys sorted — what a pact {@code @State} method returns.
   *     A UUID's frozen number in a param — the whole value or embedded in it — is sticky to the
   *     committed {@code golden-masters/index.json} ({@link Freezer#seed(Map, Map)}): adding or
   *     removing a param never renumbers the others
   * @param uniqueTokens random tokens the state had to put into names to keep them unique
   */
  public record Setup(Map<String, String> params, List<String> uniqueTokens) {}

  private static final Instant FUTURE = Instant.parse("2100-01-01T00:00:00Z");

  @Inject EventService events;

  @Inject EventRepository repository;

  private final Map<String, Supplier<Setup>> states = new LinkedHashMap<>();
  private final List<String> created = Collections.synchronizedList(new ArrayList<>());

  public ProviderStates() {
    states.put(A_FEW_RECENT_EVENTS, this::aFewRecentEvents);
    states.put(NO_EVENTS, this::noEvents);
    states.put(THE_NEWEST_EVENT, this::theNewestEvent);
    states.put(ONE_SOFTWARE_RELEASE_EVENT, () -> oneOf("SoftwareRelease", SOFTWARE_RELEASE));
    states.put(ONE_DEPLOYMENT_ACTIVE_EVENT, () -> oneOf("DeploymentActive", DEPLOYMENT_ACTIVE));
    states.put(ONE_SCM_RELEASE_EVENT, () -> oneOf("SCMRelease", SCM_RELEASE));
    states.put(EVENTS_TO_CATCH_UP_ON, this::eventsToCatchUpOn);
    states.put(EVENTS_TO_CATCH_UP_ON_FIFTY_AT_A_TIME, this::eventsToCatchUpOnFiftyAtATime);
    states.put(EVENTS_IN_A_WINDOW, this::eventsInAWindow);
    states.put(SOFTWARE_RELEASES_TO_CATCH_UP_ON, () -> twoOf("SoftwareRelease", SOFTWARE_RELEASE));
    states.put(DEPLOYMENTS_TO_CATCH_UP_ON, () -> twoOf("DeploymentActive", DEPLOYMENT_ACTIVE));
    states.put(SCM_RELEASES_TO_CATCH_UP_ON, () -> twoOf("SCMRelease", SCM_RELEASE));
    states.put(PROJECT_LIFECYCLE_EVENTS, this::projectLifecycleEvents);
    states.put(MORE_THAN_A_PAGE_OF_DEPLOYMENTS, this::moreThanAPageOfDeployments);
    states.put(A_REPOSITORY_WITH_A_RELEASE, this::aRepositoryWithARelease);
    states.put(
        A_REPOSITORY_WITH_A_FINALIZED_RELEASE_REQUEST, this::aRepositoryWithAFinalizedReleaseRequest);
    states.put(NO_EVENT_WITH_THE_GIVEN_ID, this::noEventWithTheGivenId);
    states.put(AN_EVENT_WITH_THE_GIVEN_ID, this::anEventWithTheGivenId);
    states.put(THE_SAME_EVENT_PUBLISHED_BEFORE, this::theSameEventPublishedBefore);
    states.put(EVENTS_OF_TWO_NAMES, this::eventsOfTwoNames);
    states.put(NO_EVENT_RECORDED_BY_HAND, this::noEventRecordedByHand);
    states.put(A_PROJECT_WITH_RECENT_EVENTS, this::aProjectWithRecentEvents);
    states.put(A_PROJECT_WITH_RECENT_EVENTS_FILTERED_BY_NAME, this::aProjectWithRecentEvents);
    states.put(A_PROJECT_WITH_NO_EVENTS, this::aProjectWithNoEvents);
    states.put(
        A_PROJECT_WITH_RECENT_EVENTS_READ_BY_ITS_SLUG, this::aProjectWithRecentEventsReadByItsSlug);
    states.put(
        AN_EVENT_OF_A_PROJECT_WITH_A_CAUSE_AND_EFFECTS, this::anEventOfAProjectWithACauseAndEffects);
    states.put(THE_CAUSE_OF_A_PROJECT_EVENT, this::theCauseOfAProjectEvent);
    states.put(AN_EVENT_OF_A_PROJECT_WITH_NO_EFFECTS, this::anEventOfAProjectWithNoEffects);
  }

  /** Every state name this provider answers for. */
  public Set<String> names() {
    return Collections.unmodifiableSet(states.keySet());
  }

  /** Runs the named state; an unknown name is a programming error, not an empty state. */
  public Setup setUp(String state) {
    Supplier<Setup> setup = states.get(state);
    if (setup == null) {
      throw new IllegalArgumentException(
          "No provider state '" + state + "' — this provider answers for " + states.keySet());
    }
    return setup.get();
  }

  /** {@link #setUp} for a pact {@code @State} method, which returns only the params. */
  public Map<String, String> params(String state) {
    return setUp(state).params();
  }

  /**
   * Deletes every event a state created since the last clean-up, and every event a publish state
   * expected the request to create. An id that is not there (a publish that was refused) is skipped.
   * Events recorded by hand ({@link #MANUAL_NAME}) go by name, since the provider minted their ids.
   */
  public void cleanUp() {
    deleteRecordedByHand();
    List<String> ids;
    synchronized (created) {
      ids = List.copyOf(created);
      created.clear();
    }
    for (String id : ids) {
      try {
        events.delete(id);
      } catch (NotFoundException absent) {
        // nothing to remove
      }
    }
  }

  /**
   * Deletes <b>every</b> event in the log, whoever wrote it — the precondition a consumer pact
   * assumes and {@link #cleanUp()} alone cannot give.
   *
   * <p>The test database is shared by every {@code @QuarkusTest} class of one profile, and Flyway
   * cleans it only when Quarkus restarts, so {@code EventApiTest}, {@code EventPublishApiTest} and
   * the rest leave their rows behind for whichever class runs next. A golden master tolerates that
   * (it asks for the newest page, and the states' events lie in 2100), but a consumer's catch-up
   * does not: {@code no events} is answered with an exact {@code "events": []}, and a catch-up from
   * the start ({@code order=asc}, no cursor) reads the <em>oldest</em> rows — somebody else's,
   * with a null payload or description — rather than the state's. Ticket qits-1163 found the six
   * rows qits-1149's gate failed on to be exactly that; {@code ConsumerPactVerificationTest} runs
   * this before every interaction, so each state is the whole log.
   */
  @Transactional
  public void emptyTheLog() {
    synchronized (created) {
      created.clear();
    }
    repository.deleteAll();
  }

  /** Deletes every event of {@link #MANUAL_NAME}: their ids are the provider's, not a state's. */
  private void deleteRecordedByHand() {
    QuarkusTransaction.joiningExisting().run(() -> repository.delete("name", MANUAL_NAME));
  }

  /** The state's slug: lower-cased, every run of non-alphanumerics replaced by {@code -}. */
  public static String slug(String state) {
    return state.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
  }

  // --- the states ------------------------------------------------------------------------------

  /**
   * Three events of three names, newest first: a ticket reported, a release request it caused
   * (the parent/child pair), and a deployment.
   */
  private Setup aFewRecentEvents() {
    Event ticket =
        create(
            "TicketReported",
            FUTURE.plusSeconds(1),
            "{\"ticket\":\"qits-1\"}",
            "Ticket qits-1 was reported",
            null);
    Event request =
        create(
            "ReleaseRequestChanged",
            FUTURE.plusSeconds(2),
            "{\"state\":\"PENDING\"}",
            "A release request is waiting for its checks",
            ticket.id);
    Event deployment =
        create(
            "DeploymentActive",
            FUTURE.plusSeconds(3),
            "{\"application\":\"qits-projects\"}",
            "qits-projects is deployed",
            null);
    Map<String, String> params = new TreeMap<>();
    params.put("deploymentEventId", deployment.id);
    params.put("requestEventId", request.id);
    params.put("ticketEventId", ticket.id);
    return new Setup(params, List.of());
  }

  /** Nothing of this state's own: the list it answers holds no event at all. */
  private Setup noEvents() {
    return new Setup(Map.of(), List.of());
  }

  /** Events in time order: {@code first} is the older one, {@code second} the newest. */
  private Setup twoOf(String name, List<String> payloads) {
    Event first = create(name, FUTURE.plusSeconds(1), payloads.get(0), null, null, "dev");
    Event second = create(name, FUTURE.plusSeconds(2), payloads.get(1), null, null, "dev");
    return new Setup(new TreeMap<>(Map.of("firstEventId", first.id, "secondEventId", second.id)),
        List.of());
  }

  /** Two events of different names; the newest is a {@code DeploymentActive}. */
  private Setup theNewestEvent() {
    Event first =
        create("SoftwareRelease", FUTURE.plusSeconds(1), SOFTWARE_RELEASE.get(0), null, null, "dev");
    Event second =
        create(
            "DeploymentActive", FUTURE.plusSeconds(2), DEPLOYMENT_ACTIVE.get(0), null, null, "dev");
    return new Setup(new TreeMap<>(Map.of("firstEventId", first.id, "secondEventId", second.id)),
        List.of());
  }

  /**
   * Three events of three names, oldest first, the second caused by the first: what a listener of
   * every name pages through.
   */
  private Setup eventsToCatchUpOn() {
    Event release =
        create(
            "SCMRelease",
            FUTURE.plusSeconds(1),
            SCM_RELEASE.get(0),
            "qits-ci-service 2026.101.100000 is released",
            null,
            "dev");
    Event software =
        create(
            "SoftwareRelease",
            FUTURE.plusSeconds(2),
            SOFTWARE_RELEASE.get(0),
            "qits/qits-ci 2026.101.100000 is published",
            release.id,
            "dev");
    Event deployment =
        create(
            "DeploymentActive",
            FUTURE.plusSeconds(3),
            DEPLOYMENT_ACTIVE.get(0),
            "qits-ci is deployed",
            software.id,
            "dev");
    Map<String, String> params = new TreeMap<>();
    params.put("firstEventId", release.id);
    params.put("secondEventId", software.id);
    params.put("thirdEventId", deployment.id);
    return new Setup(params, List.of());
  }

  /**
   * {@link #eventsToCatchUpOn}'s three events, read as the bootstrap's event feed pages them: fifty
   * at a time, forward from the watermark it holds. The watermark is the state's {@code cursor}
   * param, {@link #CURSOR_BEFORE_THE_STATE}, so the page is exactly the state's events.
   */
  private Setup eventsToCatchUpOnFiftyAtATime() {
    Setup events = eventsToCatchUpOn();
    Map<String, String> params = new TreeMap<>(events.params());
    params.put("cursor", CURSOR_BEFORE_THE_STATE);
    return new Setup(params, events.uniqueTokens());
  }

  /**
   * {@link #eventsToCatchUpOn}'s three events, read back newest first as {@code qits events query}
   * pages a window: {@code since} its lower bound, {@code until} its upper, a {@code limit} of two
   * so the window holds more than one page (the answer names a {@code nextCursor}), and the first
   * page's {@code cursor} the command derives from {@code until} — one microsecond after it, id
   * {@code 0}, exclusive.
   */
  private Setup eventsInAWindow() {
    Setup events = eventsToCatchUpOn();
    Instant until = FUTURE.plusSeconds(10);
    Map<String, String> params = new TreeMap<>(events.params());
    params.put("since", FUTURE.toString());
    params.put("until", until.toString());
    params.put("limit", "2");
    params.put("cursor", until.plus(1, java.time.temporal.ChronoUnit.MICROS) + ",0");
    return new Setup(params, events.uniqueTokens());
  }

  /** One project created and then changed, and another one deleted, oldest first. */
  private Setup projectLifecycleEvents() {
    String projectId = UUID.randomUUID().toString();
    String deletedProjectId = UUID.randomUUID().toString();
    Event createdEvent =
        create(
            "ProjectCreated",
            FUTURE.plusSeconds(1),
            "{\"createdAt\":\"2026-01-01T00:00:00Z\",\"projectId\":\""
                + projectId
                + "\",\"projectName\":\"Demo\",\"slug\":\"demo\",\"supportsEnvironments\":false}",
            null,
            null,
            "dev");
    Event changedEvent =
        create(
            "ProjectChanged",
            FUTURE.plusSeconds(2),
            "{\"changedAt\":\"2026-01-01T00:00:00Z\",\"projectId\":\""
                + projectId
                + "\",\"projectName\":\"Demo\",\"slug\":\"demo\",\"supportsEnvironments\":true}",
            null,
            null,
            "dev");
    Event deletedEvent =
        create(
            "ProjectDeleted",
            FUTURE.plusSeconds(3),
            "{\"deletedAt\":\"2026-01-01T00:00:00Z\",\"projectId\":\""
                + deletedProjectId
                + "\",\"slug\":\"old\"}",
            null,
            null,
            "dev");
    Map<String, String> params = new TreeMap<>();
    params.put("changedEventId", changedEvent.id);
    params.put("createdEventId", createdEvent.id);
    params.put("deletedEventId", deletedEvent.id);
    params.put("deletedProjectId", deletedProjectId);
    params.put("projectId", projectId);
    return new Setup(params, List.of());
  }

  /** One event of the name: the newest of it, and the only one. */
  private Setup oneOf(String name, List<String> payloads) {
    Event event = create(name, FUTURE.plusSeconds(1), payloads.get(0), null, null, "dev");
    return new Setup(Map.of("eventId", event.id), List.of());
  }

  /**
   * {@value #PAGE} + 1 deployments, one second apart: a page of {@value #PAGE} holds all but the
   * last and names the 200th as {@code nextCursor}. No params — the answer is recorded whole, since
   * the state's events are the only {@code DeploymentActive} events the test database holds.
   */
  private Setup moreThanAPageOfDeployments() {
    for (int i = 1; i <= PAGE + 1; i++) {
      create(
          "DeploymentActive",
          FUTURE.plusSeconds(i),
          deploymentActive("2026.101." + (100000 + i)),
          null,
          null,
          "dev");
    }
    return new Setup(Map.of(), List.of());
  }

  /**
   * Two releases of {@code qits-ci-service} in one project and, newer than both, a release of
   * another repository. The newest release of the repository is the second one.
   */
  private Setup aRepositoryWithARelease() {
    String projectId = UUID.randomUUID().toString();
    Event older =
        create(
            "SCMRelease",
            FUTURE.plusSeconds(1),
            scmRelease(projectId, "qits-ci-service", "2026.101.100000", SHA_1),
            null,
            null,
            "dev");
    Event newest =
        create(
            "SCMRelease",
            FUTURE.plusSeconds(2),
            scmRelease(projectId, "qits-ci-service", "2026.102.100000", SHA_2),
            null,
            null,
            "dev");
    create(
        "SCMRelease",
        FUTURE.plusSeconds(3),
        scmRelease(projectId, "qits-ci-frontend", "2026.103.100000", SHA_1),
        null,
        null,
        "dev");
    Map<String, String> params = new TreeMap<>();
    params.put("olderEventId", older.id);
    params.put("projectId", projectId);
    params.put("releaseEventId", newest.id);
    params.put("repositoryName", "qits-ci-service");
    return new Setup(params, List.of());
  }

  /**
   * The checkout-daemon's question since qits-1470 (ticket qits-1477): the newest release request
   * of a repository that reached FINALIZED, which is when the wrapper's tag exists. Two finalized
   * requests of {@code qits-ci-service} in one project, the second the answer; newer than both, a
   * request of the same repository that is only RELEASED (so {@code attr=state} must filter) and,
   * newest of all, a finalized request of another repository (so {@code attr=reponame} must).
   */
  private Setup aRepositoryWithAFinalizedReleaseRequest() {
    String projectId = UUID.randomUUID().toString();
    Event older =
        create(
            "ReleaseRequestStateChanged",
            FUTURE.plusSeconds(1),
            releaseRequestStateChanged(
                projectId,
                "00000000-0000-4000-8000-0000000000a1",
                "qits-ci-service-rr-1",
                "00000000-0000-4000-8000-0000000000b1",
                "qits-ci-service",
                "RELEASED",
                "FINALIZED",
                "2026.101.100000",
                SHA_1),
            null,
            null,
            "dev");
    Event finalized =
        create(
            "ReleaseRequestStateChanged",
            FUTURE.plusSeconds(2),
            releaseRequestStateChanged(
                projectId,
                "00000000-0000-4000-8000-0000000000a2",
                "qits-ci-service-rr-2",
                "00000000-0000-4000-8000-0000000000b1",
                "qits-ci-service",
                "RELEASED",
                "FINALIZED",
                "2026.102.100000",
                SHA_2),
            null,
            null,
            "dev");
    create(
        "ReleaseRequestStateChanged",
        FUTURE.plusSeconds(3),
        releaseRequestStateChanged(
            projectId,
            "00000000-0000-4000-8000-0000000000a3",
            "qits-ci-service-rr-3",
            "00000000-0000-4000-8000-0000000000b1",
            "qits-ci-service",
            "READY",
            "RELEASED",
            "2026.103.100000",
            SHA_1),
        null,
        null,
        "dev");
    create(
        "ReleaseRequestStateChanged",
        FUTURE.plusSeconds(4),
        releaseRequestStateChanged(
            projectId,
            "00000000-0000-4000-8000-0000000000a4",
            "qits-ci-frontend-rr-1",
            "00000000-0000-4000-8000-0000000000b2",
            "qits-ci-frontend",
            "RELEASED",
            "FINALIZED",
            "2026.104.100000",
            SHA_2),
        null,
        null,
        "dev");
    Map<String, String> params = new TreeMap<>();
    params.put("olderEventId", older.id);
    params.put("projectId", projectId);
    params.put("releaseEventId", finalized.id);
    params.put("repositoryName", "qits-ci-service");
    return new Setup(params, List.of());
  }

  /** A fresh id the log does not hold; the publish creates it, so it is cleaned up after. */
  private Setup noEventWithTheGivenId() {
    String eventId = UUID.randomUUID().toString();
    created.add(eventId);
    return new Setup(Map.of("eventId", eventId), List.of());
  }

  /** The id is taken by an event of other content: the publish is a reused id. */
  private Setup anEventWithTheGivenId() {
    String eventId = UUID.randomUUID().toString();
    events.publish(
        eventId,
        "DeploymentActive",
        Instant.parse("2026-01-01T00:00:00Z"),
        "{\"application\":\"another-application\"}",
        null,
        null,
        null,
        PUBLISHED_PUBLISHER,
        SEEDED_SENDER);
    created.add(eventId);
    return new Setup(Map.of("eventId", eventId), List.of());
  }

  /** The id holds the very event {@link #PUBLISHED_ENVELOPE} sends: the publish is a replay. */
  private Setup theSameEventPublishedBefore() {
    String eventId = UUID.randomUUID().toString();
    events.publish(
        eventId,
        "DeploymentActive",
        Instant.parse("2026-01-01T00:00:00Z"),
        PUBLISHED_PAYLOAD,
        null,
        null,
        null,
        PUBLISHED_PUBLISHER,
        SEEDED_SENDER);
    created.add(eventId);
    return new Setup(Map.of("eventId", eventId), List.of());
  }

  /**
   * Two events under names only this state uses, so the names list, filtered to the state's
   * {@code firstName} and {@code secondName}, is exactly those two, alphabetical.
   */
  private Setup eventsOfTwoNames() {
    String first = "GoldenMasterAlpha";
    String second = "GoldenMasterBeta";
    create(first, FUTURE.plusSeconds(1), "{\"note\":\"alpha\"}", null, null, "dev");
    create(second, FUTURE.plusSeconds(2), "{\"note\":\"beta\"}", null, null, "dev");
    return new Setup(new TreeMap<>(Map.of("firstName", first, "secondName", second)), List.of());
  }

  /** No event of {@link #MANUAL_NAME} exists, whatever an earlier run left: the POST creates one. */
  private Setup noEventRecordedByHand() {
    deleteRecordedByHand();
    return new Setup(Map.of(), List.of());
  }

  /**
   * A project's events page (qits-2312): four events of four names in one project, oldest first —
   * a release request moved, a build finished, a ticket refined (its {@code projectId} nested in
   * {@code entities[]} only) and a commit pushed — and, newest of all, a release request of
   * another project, which a read filtered by {@code attr=projectid} must leave out. The other
   * project's id is a param so a recording that let its event through would keep it, not hide it.
   * The populated read and the read filtered by name share this seed.
   */
  private Setup aProjectWithRecentEvents() {
    String projectId = UUID.randomUUID().toString();
    String otherProjectId = UUID.randomUUID().toString();
    Event releaseRequest =
        create(
            "ReleaseRequestStateChanged",
            FUTURE.plusSeconds(1),
            releaseRequestStateChanged(
                projectId,
                "00000000-0000-4000-8000-0000000000a1",
                "qits-ci-service-rr-12",
                "00000000-0000-4000-8000-0000000000b1",
                "qits-ci-service",
                "PENDING",
                "READY",
                "2026.101.100000",
                SHA_1),
            null,
            null,
            "dev");
    Event build =
        create(
            "BuildStatusChanged",
            FUTURE.plusSeconds(2),
            "{\"branch\":\"main\",\"commitSha\":\""
                + SHA_1
                + "\",\"phase\":\"VERIFY\",\"previousStatus\":\"RUNNING\",\"projectId\":\""
                + projectId
                + "\",\"repoId\":\"00000000-0000-4000-8000-0000000000b1\","
                + "\"repoName\":\"qits-ci-service\","
                + "\"runId\":\"00000000-0000-4000-8000-0000000000c1\",\"status\":\"SUCCEEDED\"}",
            null,
            null,
            "dev");
    Event ticket =
        create(
            "EntityTransitioned",
            FUTURE.plusSeconds(3),
            "{\"entities\":[{\"archetype\":\"TICKET\","
                + "\"entityId\":\"00000000-0000-4000-8000-0000000000d1\",\"number\":42,"
                + "\"projectId\":\""
                + projectId
                + "\",\"slug\":\"qits-42\",\"status\":\"REFINED\",\"statusBefore\":\"REPORTED\","
                + "\"title\":\"Show a project's events\"}],"
                + "\"transitionedAt\":\"2026-01-01T00:00:00Z\"}",
            null,
            null,
            "dev");
    Event commit =
        create(
            "SCMPublishCommit",
            FUTURE.plusSeconds(4),
            "{\"branch\":\"main\",\"message\":\"feat(qits-42): show a project's events\","
                + "\"parents\":[\""
                + SHA_1
                + "\"],\"projectId\":\""
                + projectId
                + "\",\"repoId\":\"00000000-0000-4000-8000-0000000000b1\","
                + "\"repoName\":\"qits-ci-service\",\"sha\":\""
                + SHA_2
                + "\"}",
            null,
            null,
            "dev");
    Event other =
        create(
            "ReleaseRequestStateChanged",
            FUTURE.plusSeconds(5),
            releaseRequestStateChanged(
                otherProjectId,
                "00000000-0000-4000-8000-0000000000a2",
                "qits-other-service-rr-1",
                "00000000-0000-4000-8000-0000000000b2",
                "qits-other-service",
                "PENDING",
                "READY",
                "2026.105.100000",
                SHA_2),
            null,
            null,
            "dev");
    Map<String, String> params = new TreeMap<>();
    params.put("buildEventId", build.id);
    params.put("commitEventId", commit.id);
    params.put("otherProjectEventId", other.id);
    params.put("otherProjectId", otherProjectId);
    params.put("projectId", projectId);
    params.put("releaseRequestEventId", releaseRequest.id);
    params.put("ticketEventId", ticket.id);
    return new Setup(params, List.of());
  }

  /**
   * A project with nothing in the log: the one event seeded belongs to another project, so a read
   * filtered by {@code attr=projectid} answers no event at all, by its id or by its slug.
   */
  private Setup aProjectWithNoEvents() {
    String projectId = UUID.randomUUID().toString();
    create(
        "ReleaseRequestStateChanged",
        FUTURE.plusSeconds(1),
        releaseRequestStateChanged(
            UUID.randomUUID().toString(),
            "00000000-0000-4000-8000-0000000000a2",
            "qits-other-service-rr-1",
            "00000000-0000-4000-8000-0000000000b2",
            "qits-other-service",
            "PENDING",
            "READY",
            "2026.105.100000",
            SHA_2),
        null,
        null,
        "dev");
    // Its slug too (qits-2947), for a read by slug: no ProjectChanged names it, so the store
    // matches it literally and finds nothing, the same answer.
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    return new Setup(
        new TreeMap<>(Map.of("projectId", projectId, "projectSlug", "project-" + token)),
        List.of(token));
  }

  /**
   * A project read by its slug (epic qits-2909, qits-2947), in the middle of the move to slugs: the
   * project's {@code ProjectChanged} (its UUID and its slug, which is how the store learns both),
   * then a build that still names the project by its UUID, a deploy that names it by its slug, and
   * a ticket that names it by its slug nested in {@code entities[]} — and, newest of all, a release
   * request of another project, which the read must leave out. Read with {@code
   * attr=projectid=<slug>}, the answer holds all four of the project's events, the {@code
   * ProjectChanged} included, whichever name each carries. The slug is unique per run, a token.
   */
  private Setup aProjectWithRecentEventsReadByItsSlug() {
    String projectId = UUID.randomUUID().toString();
    String otherProjectId = UUID.randomUUID().toString();
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    String slug = "project-" + token;
    Event project =
        create(
            "ProjectChanged",
            FUTURE.plusSeconds(1),
            "{\"changedAt\":\"2026-01-01T00:00:00Z\",\"projectId\":\""
                + projectId
                + "\",\"projectName\":\""
                + slug
                + "\",\"slug\":\""
                + slug
                + "\",\"supportsEnvironments\":false}",
            null,
            null,
            "dev");
    Event build =
        create(
            "BuildStatusChanged",
            FUTURE.plusSeconds(2),
            "{\"branch\":\"main\",\"commitSha\":\""
                + SHA_1
                + "\",\"phase\":\"VERIFY\",\"previousStatus\":\"RUNNING\",\"projectId\":\""
                + projectId
                + "\",\"repoId\":\"00000000-0000-4000-8000-0000000000b1\","
                + "\"repoName\":\"qits-ci-service\","
                + "\"runId\":\"00000000-0000-4000-8000-0000000000c1\",\"status\":\"SUCCEEDED\"}",
            null,
            null,
            "dev");
    Event deploy =
        create(
            "DeploymentActive",
            FUTURE.plusSeconds(3),
            "{\"applicationName\":\"qits-ci\",\"commitSha\":\""
                + SHA_1
                + "\",\"deploymentId\":\"00000000-0000-4000-8000-0000000000e1\","
                + "\"environmentName\":\"dev\",\"projectId\":\""
                + slug
                + "\",\"version\":\"2026.101.100000\"}",
            null,
            null,
            "dev");
    Event ticket =
        create(
            "EntityTransitioned",
            FUTURE.plusSeconds(4),
            "{\"entities\":[{\"archetype\":\"TICKET\","
                + "\"entityId\":\"00000000-0000-4000-8000-0000000000d1\",\"number\":42,"
                + "\"projectId\":\""
                + slug
                + "\",\"slug\":\"qits-42\",\"status\":\"REFINED\",\"statusBefore\":\"REPORTED\","
                + "\"title\":\"Show a project's events\"}],"
                + "\"transitionedAt\":\"2026-01-01T00:00:00Z\"}",
            null,
            null,
            "dev");
    Event other =
        create(
            "ReleaseRequestStateChanged",
            FUTURE.plusSeconds(5),
            releaseRequestStateChanged(
                otherProjectId,
                "00000000-0000-4000-8000-0000000000a2",
                "qits-other-service-rr-1",
                "00000000-0000-4000-8000-0000000000b2",
                "qits-other-service",
                "PENDING",
                "READY",
                "2026.105.100000",
                SHA_2),
            null,
            null,
            "dev");
    Map<String, String> params = new TreeMap<>();
    params.put("buildEventId", build.id);
    params.put("deployEventId", deploy.id);
    params.put("otherProjectEventId", other.id);
    params.put("otherProjectId", otherProjectId);
    params.put("projectChangedEventId", project.id);
    params.put("projectId", projectId);
    params.put("projectSlug", slug);
    params.put("ticketEventId", ticket.id);
    return new Setup(params, List.of(token));
  }

  /** The events {@link #seedAProjectEvent()} created: the cause and the event it caused. */
  private record ProjectEvent(Event cause, Event event) {}

  /**
   * A project's event detail page (qits-2338), in {@link #THE_PROJECT_ID}: a release request moved
   * (the cause, no parent), the build it started finishing (the event, with a description), and
   * the build's two effects — the next phase's status change and the success — whose parent is the
   * event. Every payload names the project and the repository.
   */
  private ProjectEvent seedAProjectEvent() {
    Event cause =
        create(
            "ReleaseRequestStateChanged",
            FUTURE.plusSeconds(1),
            releaseRequestStateChanged(
                THE_PROJECT_ID,
                "00000000-0000-4000-8000-0000000000a1",
                "qits-ci-service-rr-12",
                "00000000-0000-4000-8000-0000000000b1",
                "qits-ci-service",
                "PENDING",
                "READY",
                "2026.101.100000",
                SHA_1),
            "Release request qits-ci-service-rr-12 is ready",
            null,
            "dev");
    Event event =
        create(
            "BuildStatusChanged",
            FUTURE.plusSeconds(2),
            buildStatusChanged("VERIFY", "RUNNING", "SUCCEEDED"),
            "qits-ci-service main: VERIFY succeeded",
            cause.id,
            "dev");
    create(
        "BuildStatusChanged",
        FUTURE.plusSeconds(3),
        buildStatusChanged("PUBLISH", "PENDING", "RUNNING"),
        "qits-ci-service main: PUBLISH started",
        event.id,
        "dev");
    create(
        "BuildSuccessful",
        FUTURE.plusSeconds(4),
        "{\"branch\":\"main\",\"commitSha\":\""
            + SHA_1
            + "\",\"projectId\":\""
            + THE_PROJECT_ID
            + "\",\"repoId\":\"00000000-0000-4000-8000-0000000000b1\","
            + "\"repoName\":\"qits-ci-service\","
            + "\"runId\":\"00000000-0000-4000-8000-0000000000c1\",\"version\":\"2026.101.100000\"}",
        "qits-ci-service main built 2026.101.100000",
        event.id,
        "dev");
    return new ProjectEvent(cause, event);
  }

  /**
   * The event detail page's event, read by id and its effects listed by {@code ?parentId=}: the
   * event ({@code eventId}), its cause ({@code causeId}) and the project ({@code projectId}).
   */
  private Setup anEventOfAProjectWithACauseAndEffects() {
    ProjectEvent seeded = seedAProjectEvent();
    Map<String, String> params = new TreeMap<>();
    params.put("causeId", seeded.cause().id);
    params.put("eventId", seeded.event().id);
    params.put("projectId", THE_PROJECT_ID);
    return new Setup(params, List.of());
  }

  /**
   * The same seed, read the way the detail page's chain walk reaches the root: {@code eventId} is
   * the cause, read by id (the walk up ends at it, no parent) and its children listed by {@code
   * ?parentId=} (the walk down starts there, answering the event). A state of its own because a
   * state records one answer per operation.
   */
  private Setup theCauseOfAProjectEvent() {
    ProjectEvent seeded = seedAProjectEvent();
    Map<String, String> params = new TreeMap<>();
    params.put("eventId", seeded.cause().id);
    params.put("projectId", THE_PROJECT_ID);
    return new Setup(params, List.of());
  }

  /**
   * A project event nothing followed: one build status change in {@link #THE_PROJECT_ID}, no parent
   * and no children, so {@code ?parentId=} of it answers an empty list.
   */
  private Setup anEventOfAProjectWithNoEffects() {
    Event event =
        create(
            "BuildStatusChanged",
            FUTURE.plusSeconds(1),
            buildStatusChanged("VERIFY", "RUNNING", "FAILED"),
            "qits-ci-service main: VERIFY failed",
            null,
            "dev");
    Map<String, String> params = new TreeMap<>();
    params.put("eventId", event.id);
    params.put("projectId", THE_PROJECT_ID);
    return new Setup(params, List.of());
  }

  // --- payloads: canonical JSON (keys sorted, no nulls), as qits-eventstream publishes them -----

  private static final String SHA_1 = "0123456789abcdef0123456789abcdef01234567";
  private static final String SHA_2 = "89abcdef0123456789abcdef0123456789abcdef";

  private static String softwareRelease(String version) {
    return "{\"packageName\":\"qits/qits-ci\",\"packageType\":\"docker\","
        + "\"repository\":\"qits-ci-service\",\"version\":\""
        + version
        + "\"}";
  }

  private static final List<String> SOFTWARE_RELEASE =
      List.of(
          softwareRelease("2026.101.100000"),
          softwareRelease("2026.102.100000"),
          softwareRelease("2026.103.100000"));

  private static String deploymentActive(String version) {
    return "{\"applicationName\":\"qits-ci\",\"browserHost\":\"ci.qits.example\","
        + "\"endpoints\":[{\"path\":\"/ci\",\"upstreamHost\":\"dev-qits-ci\",\"upstreamPort\":8080}],"
        + "\"environmentName\":\"dev\","
        + "\"navigation\":[{\"label\":\"CI\",\"position\":10,\"slot\":\"main\",\"subpath\":\"/\"}],"
        + "\"version\":\""
        + version
        + "\"}";
  }

  private static final List<String> DEPLOYMENT_ACTIVE =
      List.of(deploymentActive("2026.101.100000"), deploymentActive("2026.102.100000"));

  private static String scmRelease(
      String projectId, String repository, String version, String commitSha) {
    return "{\"branch\":\"main\",\"commitSha\":\""
        + commitSha
        + "\",\"projectId\":\""
        + projectId
        + "\",\"repository\":\""
        + repository
        + "\",\"repositoryName\":\""
        + repository
        + "\",\"version\":\""
        + version
        + "\"}";
  }

  /** A ReleaseRequestStateChanged payload, shaped like qits-projects' live one. */
  private static String releaseRequestStateChanged(
      String projectId,
      String releaseRequestId,
      String qualifiedId,
      String repoId,
      String repoName,
      String previousState,
      String state,
      String version,
      String mergedSha) {
    return "{\"backingBranch\":\"release/"
        + qualifiedId
        + "\",\"branches\":[\"main\"],\"changedAt\":\"2026-01-01T00:00:00Z\",\"mergedSha\":\""
        + mergedSha
        + "\",\"previousState\":\""
        + previousState
        + "\",\"projectId\":\""
        + projectId
        + "\",\"releaseRequestId\":\""
        + releaseRequestId
        + "\",\"releaseRequestQualifiedId\":\""
        + qualifiedId
        + "\",\"repoId\":\""
        + repoId
        + "\",\"repoName\":\""
        + repoName
        + "\",\"state\":\""
        + state
        + "\",\"version\":\""
        + version
        + "\"}";
  }

  /** A BuildStatusChanged payload of qits-ci-service's main in {@link #THE_PROJECT_ID}. */
  private static String buildStatusChanged(String phase, String previousStatus, String status) {
    return "{\"branch\":\"main\",\"commitSha\":\""
        + SHA_1
        + "\",\"phase\":\""
        + phase
        + "\",\"previousStatus\":\""
        + previousStatus
        + "\",\"projectId\":\""
        + THE_PROJECT_ID
        + "\",\"repoId\":\"00000000-0000-4000-8000-0000000000b1\","
        + "\"repoName\":\"qits-ci-service\","
        + "\"runId\":\"00000000-0000-4000-8000-0000000000c1\",\"status\":\""
        + status
        + "\"}";
  }

  /** SCMRelease payloads with no project id: the project's id is a param only where one is asked. */
  private static final List<String> SCM_RELEASE =
      List.of(
          "{\"branch\":\"main\",\"commitSha\":\"" + SHA_1
              + "\",\"repository\":\"qits-ci-service\",\"repositoryName\":\"qits-ci-service\","
              + "\"version\":\"2026.101.100000\"}",
          "{\"branch\":\"main\",\"commitSha\":\"" + SHA_2
              + "\",\"repository\":\"qits-ci-service\",\"repositoryName\":\"qits-ci-service\","
              + "\"version\":\"2026.102.100000\"}");

  private Event create(
      String name, Instant occurredAt, String payload, String description, String parentId) {
    return create(name, occurredAt, payload, description, parentId, null);
  }

  private Event create(
      String name,
      Instant occurredAt,
      String payload,
      String description,
      String parentId,
      String environment) {
    Event event =
        events.create(
            name,
            occurredAt,
            payload,
            description,
            parentId,
            environment,
            publisherOf(name),
            SEEDED_SENDER);
    created.add(event.id);
    return event;
  }

  /**
   * The service that dispatches an event of this name on the estate: a {@code SoftwareRelease},
   * {@code BuildStatusChanged} or {@code BuildSuccessful} is qits-ci's, a {@code DeploymentActive} qits-deployments', an
   * {@code SCMPublishCommit} qits-githost's, and the release-request, project, other SCM and ticket
   * events qits-projects'.
   */
  private static String publisherOf(String name) {
    return switch (name) {
      case "SoftwareRelease", "BuildStatusChanged", "BuildSuccessful" ->
          "eu.wohlben.qits:qits-ci-service";
      case "SCMPublishCommit" -> "eu.wohlben.qits:qits-githost-service";
      case "DeploymentActive" -> "eu.wohlben.qits:qits-deployments-service";
      default -> "eu.wohlben.qits:qits-projects-service";
    };
  }
}
