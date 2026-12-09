# qits-events-platform-service

The **event** context of [qits](https://github.com/QuicklyIterateTheSoftware): a recorded thing that
happened, kept where the rest of the platform can read it.

It is a **skeleton**, and deliberately so. Unlike its siblings this repo was not extracted from the
monorepo with a body of code already in it — it starts as the *shape* every qits service has, with
the smallest amount of behaviour that makes that shape real, so the first feature is written against
a structure that is already right rather than one invented under pressure. What is here is the whole
of what is here; nothing below describes a plan.

## What it owns

| | |
|---|---|
| `Event` | a name, an `occurredAt`, an optional `payload`, an optional description, an optional `parentId`, an optional `environment`, a `publisher` (required on write, null only on rows stored before 2026-10-31) and the optional call chain `originTraceId`/`onBehalfOf` — plus the row's own `createdAt`/`updatedAt` |

The three timestamps are not redundant. `occurredAt` is the **caller's** — when the thing happened,
supplied on write and freely in the past, because a log is mostly written after the fact — while
`createdAt`/`updatedAt` are the row's, written by Hibernate. Collapse them and a backfilled event
becomes indistinguishable from one recorded as it happened, which is the one distinction an event
log exists to keep. Listing is ordered by `occurredAt`, never by insertion — and then by `id`,
because `occurredAt` ties: the events one pipeline run publishes carry the run's finish instant.

`parentId` is the id of the event that **caused** this one, or null for a root — the platform's
causation edge, and the one relation this table has. It records what a timeline cannot: a release
train is an event firing a build, the build publishing an event, that event firing another build,
and without the edge each hop is an unrelated row distinguishable from coincidence only by reading
timestamps and guessing.

`environment` is the tier the publisher ran in — `dev`, or `platform` for a service that serves
every tier — or null for an event recorded before the platform knew tiers. Since the bus became one
instance for the whole platform, this field is the only place a tier appears at all. Like
`parentId` it is envelope rather than payload, it sits inside the replay comparison, and it names a
row of another context's store (qits-deployments' environments) by value with no FK and no
existence check: only its *shape* is validated (a dns-safe name), because an environment can be
deleted after its events truthfully happened. `?environment=` on the list route filters by it,
as an indexed equality on its own column.

`publisher` is the service that dispatched the event — conventionally its maven coordinate,
`eu.wohlben.qits:qits-ci-service`. **It is required on both write paths**: a write without one,
or with a blank one, is a `400` naming `publisher` (qits-1771). It is null only on events stored
before 2026-10-31, when publishers built before the field (qits-1770) were still running; those rows
keep their null and every read answers it as `publisher: null`. Envelope rather than payload, inside
the replay comparison (one id dispatched by two services is two claims about history), and named by
value with no existence check: beyond presence only its length is validated (at most 255 characters,
the column's width), because a service can be retired after its events truthfully happened. There is
no filter on it yet.

`originTraceId` and `onBehalfOf` are the **call chain** the event was published in (qits-2694): the
W3C trace id (32 lowercase hex) of the chain's first call, and the bearer subject the chain acts for
(a person's user UUID, an agent's `tok-…` subject; at most 255 characters, no control characters).
A consumer's handlers run inside that chain, so a call or an event made while handling one inherits
the cause's origin and user. Both are optional — absent means null, a malformed value is a `400`
naming the field — both sit inside the replay comparison like `parentId`, and **only the bus
publish takes them**: it is `qits:system` only, so only a service can state who a chain acts for.
The manual `POST` has no such fields and stores null.

**A `parentId` this log cannot resolve is data, not an error, and there is no foreign key.** Nothing
orders a parent's arrival before its child's — publishes are independent HTTP calls, and a parent
whose first attempt failed sits in the publisher's outbox for minutes while its child lands on the
first try. An existence check would refuse that child with a 400, which is unretryable, so the
publisher's outbox would mark it FAILED and a timing accident would become permanent data loss. The
same argument covers the first retention policy and a parent from a publisher this instance never
heard from. A reader treats an unresolvable parent as the start of the chain.

## What it deliberately does NOT own

Any relation to another context's rows. An event that comes to name a project, a repository or a
deployment will name it by **String id** in a column of its own — those rows live in another
physical database and no foreign key can span one. That is the platform-wide rule, not a
this-repo preference.

Any *view* of a causation chain. There is no `/chain` route, no depth parameter, no root filter and
no graph endpoint: `parentId` on a read walks upwards, `?parentId=` walks downwards, and a tree
endpoint would have to settle depth limits, cycle handling and ordering before anyone has drawn the
picture. **Nor is there a cycle guard.** One that caught only the self-edge would be worse than
none — it cannot see `A → B → A` while telling a reader that cycles have been handled — so a
chain-walking client bounds its own depth and remembers the ids it has visited.

There is no MCP server here. That was true of the websocket too until this service became the
platform's **bus**, and the sentence is worth keeping in its new form: a literal route is not free.
`/events/stream` earned its place by being the only way an event can reach anything without being
polled for.

## Layout

    events/   the entity, persistence, control, mapper and dto — a library jar, no JAX-RS
    service/  the REST boundary over it and the security mechanism — THE APPLICATION

`service/` carries `<packaging>quarkus</packaging>` and produces a process, as a JVM fast-jar or as
a native binary:

    ./mvnw verify
    java -jar service/target/quarkus-app/quarkus-run.jar          # :8080

    ./mvnw package -Dnative
    ./service/target/qits-events                                  # same routes

**Native is the shipping form.** `.sdkmanrc` names a GraalVM (`25.0.2-graalce`) so `sdk env` alone
is enough toolchain — the build wants a `native-image` on `GRAALVM_HOME`, `JAVA_HOME` or `PATH`, and
if it finds none it does not fail, it quietly falls back to pulling a 1.8 GB Mandrel image and
running the compile under docker. That fallback still works; it is just not the intended path, and
it is worth recognising by name when a compile that normally takes about a minute starts downloading
a container image.

This service has a **host of its own** — `events.<env>.<domain>` — and serves these routes on it.
It serves no web client: the platform's one UI is qits-landing-app, and the host root is a 404.

| | |
|---|---|
| `/events/api/events` | the REST surface (`quarkus.rest.path=/events/api`) |
| `/events/stream` | the event stream socket — a `@WebSocket` literal, which follows `quarkus.rest.path` for nothing and carries the segment itself |
| `/events/api/stream` | the same fan-out as **Server-Sent Events**, for a browser (`?names=A,B`) — an ordinary JAX-RS route, so it follows `quarkus.rest.path` and needed no configuration anywhere |
| `/events/q/openapi`, `/events/q/swagger-ui` | the API document and its UI (`quarkus.http.non-application-root-path`) |
| `/events/q/health/ready` | the readiness endpoint the deployer's health gate curls |

The edge path-routes verbatim by prefix on **every** vhost — `/events/*` reaches this service from a
sibling application's page too — so the segment is served here or the API is not reachable at all.
There is no unprefixed form; `/events/` itself is a 404, and an old bookmark under it is redirected
by the edge.

## The bus

**There is one of it.** This is a platform service — `deployment_target: platform`, wire alias
`qits-events` with no tier prefix — so every environment publishes onto and reads from the same
broker. Each environment used to run its own, and that instance *was* the scoping: this service has
no topics and no tenant column, and routing is the event signature plus each consumer's own
watermark. Consumers keep their watermarks in their own `eventstream` databases, so one bus changes
where they dial and nothing about what they have already handled.

Two things make this an event *bus* rather than an event *log*:

    PUT /events/api/events/{id}    idempotent publish under the publisher's own UUID
    ws:  /events/stream            live push of every newly created event
    GET /events/api/stream         the same push as SSE, for a browser

The envelope is one shape in both directions:

```json
{ "name": "BuildSuccessful",
  "occurredAt": "2026-07-31T12:46:03Z",
  "payload": "{\"branch\":\"main\",\"repoId\":\"qits-ci\"}",
  "description": null,
  "parentId": null,
  "environment": "dev",
  "publisher": "eu.wohlben.qits:qits-ci-service",
  "originTraceId": null,
  "onBehalfOf": null }
```

`payload` is the publishing event class's own fields as **canonical JSON in a string**. This service
stores and compares it verbatim and never reformats it: canonicalization is the publisher's job, and
the equality below is the only reason a retry is safe. `parentId` is envelope, never payload — the
payload is compared byte for byte, so a cause that entered it would make one event published under
two parents two events nothing could reconcile.

**`parentId` and `environment` may be absent, and absent means null.** That is the whole of this
contract's backward compatibility: a publisher that never learned about the field keeps working,
which is why this service ships before any publisher that stamps. **`publisher` is the exception:
it is required**, and a missing, null or blank one is a `400` naming it — every publisher on the
estate has stamped it since 2026-10-31, so its absence is a broken client rather than an old one. The reverse order is the unsafe one — a stamping
publisher against a service without the column has its parents silently dropped, and chains recorded
as roots cannot be backfilled.

The publish has three answers and no fourth — `201` for an id this log has not seen, `200` for the
same `name`/`occurredAt`/`payload`/`parentId`/`environment`/`publisher`/`originTraceId`/`onBehalfOf` arriving again (nothing written,
nothing pushed),
`400` for an id that exists with anything different, which is a reused UUID and not something a
retry fixes. `description` is deliberately outside that comparison and `parentId` is deliberately
inside it: the line is identity of the occurrence versus prose about it, and two PUTs of one id
claiming different causes are two different claims about history. Two more `400`s belong to the
cause — a `parentId` that is not a canonical UUID, and a `parentId` equal to the event's own id,
since an event cannot cause itself. One more belongs to the publisher — missing, blank or longer
than 255 characters. A `parentId` this log has never seen is **not** one of them.
`POST /events/api/events` stays what it was, for recording something by hand, and takes an optional
`parentId` and `environment` and a required `publisher`, validated identically so the two write
paths cannot diverge about what an event is.

A subscriber connects to `/events/stream` and sends one frame — `{"subscribe": ["BuildSuccessful"]}`,
which *replaces* that connection's set; `["*"]` means everything — and is then pushed
`{"id", "name", "occurredAt", "payload", "description", "parentId", "environment", "publisher", "originTraceId", "onBehalfOf"}` for each newly created matching
event. `name` doubles as the **signature** a subscriber matches on. The field *order* is not part of
the contract — both sides bind by name — but appending is: a subscriber built against the first five
fields reads the frame it always read. Live only, at-most-once: no replay, no offset, no catch-up.
That is a deliberate omission rather than a gap — catch-up reads the event log itself, with
`?order=asc` from the last row the consumer handled — and the envelope carries the id precisely so a
consumer can tell a caught-up row from a live one it already has.

**A browser gets the same push over SSE**, at `GET /events/api/stream?names=BuildSuccessful,BuildFailed`
— `*` for everything, absent for nothing. It is a second *transport*, never a second stream: one
subscription table, one `AFTER_SUCCESS` observer and one serialization of the envelope feed both,
so whatever this route pushes, the socket pushed. Three differences and no fourth:

- **the subscription is in the URL**, because `EventSource` is one-way and has no frame to send; a
  reader that wants different signatures reconnects;
- **each event carries the id in the SSE `id:` field** as well as inside the envelope, which is the
  field the protocol reserves for it and which a browser hands back as `Last-Event-ID`;
- **comment lines** — one at connect (which flushes the response head, so `onopen` fires on a quiet
  signature) and one every 20 seconds (so an idle connection is not reaped by an intermediary).

Its door is the socket's: `qits:admin` or `qits:system`, and a reader without one is **refused at
connect** rather than handed an empty stream — an empty stream is indistinguishable from an idle
estate, and a page that got one would look calm and be blind. The address is under `/events/api`
rather than beside the socket's literal because a JAX-RS `@Path` follows `quarkus.rest.path`, so
this route needed no edge change.

**What a slow reader may cost is bounded** (qits-3599, qits-3652). The `AFTER_SUCCESS` observer only
hands the event to one ordered fan-out thread, which serializes it once, measures its UTF-8 length
once, and pushes it to every reader. Each reader, on either transport, may owe at most
`qits.events.stream.max-pending-bytes` (1 MiB); the SSE route is also capped at 256 frames. All
readers' backlogs together may owe at most `qits.events.stream.max-total-pending-bytes` (32 MiB).
Past that the largest backlog of a reader that has stalled for a second is ended first: `1013` on the
socket, a reset response on SSE. The reader reconnects and catches up from the log. One frame owed to
an otherwise idle reader is a write in progress, not a backlog, so a single 1.8 MiB event ends nobody.
Two gauges make it measurable: `qits.events.stream.pending` (bytes owed, per `transport`) and
`qits.events.stream.subscribers`.

## Walking a chain

Two affordances, and there is no third:

    GET /events/api/events/{id}              → the event, whose parentId is its cause  (upwards)
    GET /events/api/events?parentId=<id>     → that event's children, newest first     (downwards)

Downwards is the shape a release train actually has — one release fans out to N builds — and a
client cannot do it without listing the whole log, which is why it is served. An unknown parent is
an **empty list, not a 404**: this log cannot tell a wrong id from one that has not arrived yet, and
"nothing was caused by it as far as I know" is true in both cases. A blank value is treated as
absent, so `?parentId=` is the whole log.

It is a query parameter on the route that already exists.

## Reading the log

    GET /events/api/events?limit=200&cursor=<occurredAt>,<id>&name=A,B&since=<instant>&q=<text>
                          &attr=<key>=<value>&attr=<key>=<value>&order=asc|desc|stored
    GET /events/api/events/names   → { "names": ["BuildSuccessful", "SCMRelease", …] }

The list answers a **page**, and its envelope grew one field:

```json
{ "events": [ … ], "nextCursor": "2026-08-01T08:52:23.928965Z,0bdbe98d-…" }
```

`nextCursor` is `null` on the last page, and that null is the only end-of-log signal a client needs.
A full page is not one, and there is no count — the route is asked for one row more than the page
holds, so it knows the answer without a second query. The field was appended to a shape that already
shipped, so a consumer that never reads it reads the list it always read.

A page is bounded in **bytes** as well as rows (qits-3599): it stops before the row that would take its
payloads and descriptions past **1 MiB**, so it can hold fewer than `limit` rows and still carry a
`nextCursor`. It always holds at least one row, so a row larger than the budget comes alone. The
route reads the matching rows' ids and sizes first and loads only the rows that make the cut — the log
holds commit messages of up to 1.8 MiB, and a page bounded by `limit` alone ran the heap out.

A page is answered **whole or not at all** (qits-3649). It is serialized completely before its status
line is written and carries a `Content-Length`, so a failure while serializing is a `500` a consumer
retries from the same cursor, and a failure while writing resets the stream rather than ending a
`200` early. Before, the page streamed out through an 8 KiB buffer, and when the heap ran out
half-way through, qits-projects and qits-ci parsed 200s that stopped mid-JSON. Every read behind the
list is bounded in SQL: the id read by `limit + 1`, the row load by the ids that made the page (one
statement shape for every page size), `?parentId=` and the project-name lookup by the `limit` cap.

| | |
|---|---|
| `limit` | page size in rows, at most; the 1 MiB byte budget can end a page sooner. Absent is **200**, above **500** is 500 (qits-3649), anything that is not a whole number ≥ 1 is a `400`. The clamp is silent-safe: the page says what it holds and whether more exist |
| `cursor` | `<occurredAt>,<id>` — the last row of the previous page |
| `name` | comma-separated, the **same vocabulary** a subscribe frame names, so a filter means one thing live and one thing historically |
| `since` | inclusive lower bound on `occurredAt`. There is deliberately no `until`: the cursor **is** the upper bound |
| `q` | case-insensitive substring of the payload |
| `attr` | repeatable `key=value`, ANDed. An exact, case-insensitive match of the fragment `"key":"value"` in the payload — string-valued keys of events published through `CanonicalJson` only, and, like `q`, a scan rather than an indexed lookup. `projectid` matches any name of the project (its UUID or a slug, qits-2947). A value with no `=` is a `400` naming the parameter |
| `order` | `asc` (oldest first) or `desc`. Absent is `desc`, the reading this route has always answered. Anything else is a `400` naming the parameter |

**The cursor is composite, and that is the whole design of it.** `occurredAt` is not unique and
cannot be made unique — the events one pipeline run publishes carry the run's finish instant, so a
fork's siblings tie by construction — and a scalar `before=<occurredAt>` cursor whose boundary lands
on a tie either repeats a sibling or drops one, on precisely the rows a release train is read for.
The pair supports `occurred_at < :at or (occurred_at = :at and id < :id)`, which has no such gap. The
list's sort carries the id for the same reason: without it a tied pair comes back in whatever order
the database picked this time, and the log's order is not reproducible across two identical requests.

**`order=asc` is the same page read forward, and it exists for durable consumers.** A consumer that
tracks what it has handled keeps the last row it processed as a **watermark**, and after a restart or
a cutover it has to read *forward* from that row to the head — the events it missed while it was not
listening. Descending cannot express that: it walks away from the watermark, so the consumer would
have to page all of history back to its own position and reverse it. Ascending flips the sort **and
the cursor comparison** together:

    desc:  occurred_at < :at or (occurred_at = :at and id < :id)
    asc:   occurred_at > :at or (occurred_at = :at and id > :id)

Both halves turn round, which is what keeps a fork's siblings splitting cleanly across a page
boundary in either direction — a `before`/`after` cursor over `occurredAt` alone is lossy both ways.
`nextCursor` is still the page's last row, so a consumer stores it as its watermark and sends it back
verbatim; the row it names is excluded and nothing beside it is. Every filter composes unchanged, and
a request that says nothing about order gets exactly what it always got. An `order` this service
cannot read is a `400` rather than a fallback to `desc`: answering a catch-up consumer with the head
of the log would let it record a watermark it never reached.

**`order=stored` is what a durable consumer actually catches up by** (qits-3633). `asc` runs on the
publisher's `occurredAt`, and a publisher's outbox stores a retried row with that original instant
minutes after rows that happened later — so an `asc` watermark has already read past it, and the row
is never offered. `stored` pages `(createdAt asc, id asc)`, the order rows became readable in. Its
`cursor` is a bare event id, the last row the consumer handled, or the `<createdAt>,<id>` its own
`nextCursor` hands back; an id the log does not hold is a `400`. Rows stored within the last five
seconds (`qits.events.stored-settle`) are held back, because `created_at` is stamped at persist rather
than at commit and a slow insert could otherwise appear behind a row a reader already passed.

**`q` searches the payload as a string and parses nothing.** There is no one key that means "which
repository" — a build names it under `repoId`, a release under `repository` — so `q=qits-stt` finds
all of them, over-matches slightly, and is named for what it is. The server's stance that the payload
is opaque is what makes the idempotent publish's byte-for-byte comparison true, and no read is worth
giving it up.

**`attr` is the exact question `q` cannot answer, at the price of naming the key.** `?attr=name=value`
matches the literal `"name":"value"` — closing quote included, so `attr=packageType=dae` does **not**
match a value of `daemon` — and repeating it ANDs the filters. It still parses no payload: the server
builds a literal whose shape the platform's own canonical publisher guarantees (alphabetically-sorted
keys, string values quoted), rather than reading the payload as JSON, so it is honest only for
string-valued keys of events published through `CanonicalJson`, and it is a scan like `q`, not an
index. Blank entries are dropped, the rule `?parentId=` already follows, and a value with no `=` is a
`400` naming the parameter. No migration, no index, no new route — this is a query parameter on the
route that already exists, the same as every filter above it.

**`attr=projectid=<v>` finds a project by any of its names** (epic qits-2909, qits-2947). Events are
moving from naming a project by its UUID to naming it by its slug, so the store widens a `projectid`
filter to every name of the project `v` names: its UUID and every slug it has had, learned from the
log's own `ProjectChanged` events (`projectId` and `slug`). `attr=projectid=qits` and
`attr=projectid=<qits's UUID>` answer the same events, old and new. Stored payloads are not
rewritten, and no call leaves the store to learn the names. A value no `ProjectChanged` names is
matched literally, as before, and no other key is widened (`ProjectNames`).

**`environment` is the one filter that is an indexed equality.** The tier is envelope data on its
own column, so `?environment=dev` never touches the payload; a value that could never have been
stored — not a dns-safe name — is a `400` naming the parameter, and blank is absent like everywhere
else. Events from before the field carry null and match no filter value.

**`?parentId=` takes none of these and is answered whole.** A parent's children are one per artifact
a pipeline declares — bounded by a file in a repository rather than by history — so its `nextCursor`
is always `null`.

`/names` is `select distinct name order by name`. It is a route because the alternative is fetching
all of history to learn five strings, which is the thing paging exists to stop; it is a literal
beside the `/{id}` template, and JAX-RS matches literal characters first, which the suite pins rather
than trusts.

## Where it runs

qits-events is **private** (`exposure: private` in `.config/qits/deployments.yml`, qits-2739). It
sits on `qits-private` only, and only `qits-edge-private` and `qits-edge-overlay` serve
`events.qits.<domain>`. The public edge answers it as withdrawn (421), and the name resolves to the
tunnel address, 100.96.0.1. Its database, `qits_events`, is on the private Postgres.

How each caller reaches it:

| caller | address | path |
|---|---|---|
| services with the eventstream jar, and qits-idp / qits-observability while they are on both networks | `https://events.qits.<domain>` (the jar's `qits.events.url`) | qits-private, through the VIP |
| qits-edge-private, qits-edge-overlay | `http://<env>-qits-events:8080` (qits-edge-service, `PrivateVariantConfigSource`) | qits-private, by wire alias |
| the landing app's live stream, the events pages | `https://events.qits.<domain>` | the browser, over the tunnel |
| `qits events`, `qits checkout-daemon` | `https://events.qits.<domain>` | workstation: the network-access companion; container: the VIP |
| qits-agents-daemon | `https://events.qits.<domain>` | as for agents and projects, which are private too |

Nothing on `qits-net` calls it: the public edge reads no events (qits-2773). A device without a
tunnel cannot read the bus. Revert: delete the `exposure:` line; the service and its database move
back to the public side, and the edge variants must go back to the public name.

## Direct ingress

The service takes over what the edge does for it, with `qits-ingress-core` (qits-3260), so that
later it can be reached without the edge. It is in its adoption step: the edge still owns
`events.qits.<domain>`.

| `deployments.yml` | What happens |
| --- | --- |
| no `tls` key | As before: plain HTTP on 8080, no gate. The edge does TLS, credentials and CORS. |
| `tls: wildcard` (now) | The deployer hands over the platform certificate (swarm secrets) and sets `QITS_TLS_CERT_FILE`, `QITS_TLS_KEY_FILE` and `QITS_SERVED_HOSTS`. The library then turns on, at run time: TLS on 443, the gate on 443 and 8080, CORS for https pages under the domain (with credentials) and loopback pages (without), 421 for a TLS request to a name other than `events.qits.<domain>`, and a 5 s shutdown delay. A renewal redeploys the service (`certificate_reload: restart`). The edge still proxies to 8080 with the caller's bearer, which the gate accepts. |
| `tls: wildcard` and `ingress: direct` | The cutover, a later release: qits-dns points the name at the service. Nothing changes inside the service. |

**What the gate accepts** (the same as the edge): `Bearer <JWT>` with audience `qits-platform`,
`Bearer qits_tok_…` or `Basic <any>:qits_tok_…` (introspected at idp with this service's own idp
client), `Basic oauth2:<JWT>`, and `Basic <client id>:<secret>` (spent at idp as a
`client_credentials` grant). It hands each on as `Authorization: Bearer <JWT>`, and `quarkus-oidc`
and `@RolesAllowed` decide as before. Without a credential only `/events/q/health/*` answers. A
refusal is 401 with `WWW-Authenticate: Bearer realm="<host>"`, then `Basic realm="<host>"`. If idp
cannot be reached, the answer is 503, not 401.

**What this service declares, and why** (`application.properties`):

- `qits.ingress.idp.url`: the gate dials idp by its wire alias, like the oidc tenant (exception E1,
  qits-2160). Through the edge, the gate's key fetch would bring back the boot deadlock between the
  edge's catch-up and this service. Move it to the public name once idp is direct.
- `qits.ingress.session-paths`: `/events/q/swagger-ui`, below it, and `/events/q/openapi`. A
  person who opens swagger-ui in a browser holds the `qits-session` cookie and no bearer. The edge
  lets that through only with a live session, and so does the gate. Nothing frames this page any
  more: the landing app's docs reader renders the OpenAPI document from the docs store. The
  session opens the page only; the API still needs a bearer. A browser without a session is sent
  to idp's login page.
- `quarkus.websockets-next.server.supported-subprotocols=qits.bearer`: a browser WebSocket signs
  in by offering `qits.bearer, <token>`. The gate moves the token into `Authorization` and leaves
  the marker, so the handshake must answer with it. Through the edge nothing changes: the edge
  removes the marker before it proxies.
- No anonymous paths: every other route already has `@RolesAllowed`.
- No docker realm: this is not a registry.

**Who calls, and with what** (read from the callers' code, 2026-12-07). Through the edge, each
arrives on 8080 as `Authorization: Bearer <JWT>`. After the cutover, each reaches 443 in its own
form:

| Caller | Address | Credential |
| --- | --- | --- |
| Every service's eventstream jar (Java): socket `/events/stream`, `PUT` and `GET /events/api/events` | `https://events.qits.<domain>` | `Bearer <client-credentials JWT>`, `qits:system` |
| qits-edge private variant: the same calls | `http://<env>-qits-events:8080` | the same |
| qits-eventstream-golib (qits-githost-goservice): `PUT` and `GET /events/api/events` | `QITS_EVENTS_URL`, else `https://events.qits.<domain>` | the same |
| Landing app DomainEvents: SSE `/events/api/stream`, read with `fetch()` | `https://events.qits.<domain>` | `Bearer <person JWT>`, from the landing page's origin |
| `qits events`, the checkout follower: SSE `/events/api/stream`, `GET /events/api/events` | `https://events.qits.<domain>` | agent container: `Bearer qits_tok_…`; workstation: `Bearer <person JWT>`; MCP service: the caller's JWT |
| A person's browser on swagger-ui | `https://events.qits.<domain>` | `qits-session` cookie |

`ingress/IngressCallersTest` runs each form through the gate and has the stream deliver an event:
the socket with a service bearer on 8080 and 443, the landing app's SSE on both ports, the CLI's
`qits_tok_` over TLS, the Go library's publish and read, and a browser socket with `qits.bearer`
(and its refusal from a foreign page). `ingress/ColdUpgradeTest` makes the jar's socket the first
request after a start, while this service still has to fetch idp's keys, on 8080 and on 443.

The pact with qits-idp-service holds the gate's calls (`IdpConsumerPactTest`,
`IngressIdpPactTest`). `ingress/DirectIngressTest` proves the rest with a mock idp, and
`ingress/EdgeModeIngressTest` that nothing changes without the certificate.

**Settings that turn parts off without a release** (`qits deployments settings set`, applied on the
next deploy): `QITS_INGRESS_TLS_ENABLED=false` turns off everything above even with the
certificate handed over; `QITS_INGRESS_AUTH_ENABLED=false` turns off the gate and the session
paths with it; `QITS_INGRESS_CORS_ENABLED=false` turns off CORS.

## Configuration

The `events` jar ships its defaults at ordinal 100
(`events/src/main/resources/META-INF/microprofile-config.properties`); `service`'s
`application.properties` is the app's own at 250; `.env` is 295 and real environment is 300.

Storage is **declared, not configured**. `.config/qits/deployments.yml` carries one line —

    resources: postgresql:db, idp:client

— and qits-platform-deployments creates the role and the database (`qits_events`, derived from the
application name) on the private PostgreSQL, qits-oci-postgresql-private (see "Where it runs"),
before the successor container starts, then injects

    QITS_RESOURCE_DB_URL / QITS_RESOURCE_DB_USERNAME / QITS_RESOURCE_DB_PASSWORD

which is what the jar's datasource defaults expand. Those three names are the platform's generic
resource contract; nothing about them is events-specific.

`idp:client` is this application's own qits-idp service client, injected as
`QITS_RESOURCE_IDP_URL` / `_CLIENT_ID` / `_CLIENT_SECRET`. The named oidc client
`quarkus.oidc-client.qits` mints a bearer from it, which qits-telemetry-core attaches to every OTLP
export: telemetry reaches qits-observability at its edge host, and the edge refuses an anonymous
POST (epic qits-428). Off under `%dev` and `%test`.

The triple has no fallback. An unconfigured `docker run` leaves the expressions unresolvable and the
process dies at Flyway's first connect naming the missing variable — the honest behaviour, and the
same refuse-to-boot stance the siblings take.

## Authentication

Every API route needs a bearer, and `@RolesAllowed` decides. `quarkus-oidc` validates the
token: audience `qits-platform`, roles from its `groups` claim, keys from idp's wire alias
(exception E1, `application.properties`). A request without one is anonymous, and every protected
route refuses it with 401. No `X-Qits-*` header names a caller (qits-1338). See `AGENTS.md`.

Behind the edge, the edge turns every credential form into a bearer first. With direct ingress the
service does that itself; see "Direct ingress".

`qits:admin-agent` — an admin workspace's agent (qits-628 follow-up) — is admitted wherever
`qits:admin` is. `qits:desk` — the delivery desk's token (qits-1596) — is admitted wherever
`qits:admin-agent` is: events are platform-wide with no project concept, so the desk is admitted
outright rather than bound to a project claim. `qits:desk-admin` — the desk's admin grant
(qits-1621) — is admitted wherever `qits:admin-agent` is, for the same reason.
