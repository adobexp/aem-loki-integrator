# AEM Loki Integrator

Ships application logs from **AEM as a Cloud Service** (AEMaaCS) to a
**Grafana Loki** push endpoint (`/loki/api/v1/push`).

AEMaaCS does not let you add Logback appenders or change Sling log
configuration (custom log formats, files and default levels are ignored
since release 2025.8.0). This library therefore takes a different route: your code
logs through a drop-in **facade** (`com.adobexp.log.Logger`) that writes to
SLF4J as usual *and* hands a copy of each event to an in-process forwarder,
which batches it and pushes it to Loki over HTTPS.

- No Logback, no SLF4J SPI, no third-party logging or JSON library.
  The bundle passes the AEMaaCS Code Quality rule `java:S1874`.
- `aemerror.log`, Cloud Manager log download and Adobe Log Forwarding keep
  working exactly as before.
- What reaches Loki is controlled by its own `loggers` filter, independent of
  Sling log levels: Loki can receive `DEBUG` while `aemerror.log` stays at
  `WARN`.
- Request context (user, session, request id) is added to every log line via
  SLF4J MDC.
- Every runtime setting comes from OSGi configuration, with the endpoint,
  credentials and gateway headers supplied as Cloud Manager variables and
  secrets.

## How it works

```
 your bundle                       aem-loki-integrator.core
 ───────────                       ─────────────────────────────────────────────
 com.adobexp.log.Logger ──┬──────► SLF4J / Logback ──► aemerror.log (unchanged)
                          │
                          └──────► FacadeSink ──► loggers filter ──► queue
                                   (LogbackLokiBootstrap)                │
                                                       every batchTimeoutMs
                                                       or batchMaxItems  ▼
                                   Loki ◄── HTTPS POST (JSON, gzip, headers, auth)

 LokiMdcFilter (Sling filter): sets userID / sessionID / requestID /
 resourcePath in MDC for each request, captured with every event.
```

### What is and is not captured

| Source | Captured? |
|---|---|
| Your code that logs through `com.adobexp.log.Logger` | Yes |
| Your code that still logs through `org.slf4j.Logger` | No. Switch the import (see below). |
| AEM product / third-party bundles (`com.adobe.*`, `com.day.*`, `org.apache.sling.*`, …) | No |
| Request, access, dispatcher, CDN logs | No |

For the last two rows, use Adobe's
[Log Forwarding](https://experienceleague.adobe.com/en/docs/experience-manager-cloud-service/content/implementing/developing/log-forwarding)
feature. Loki is not one of its native destinations; its HTTPS destination
needs an adapter in front of Loki.

## Modules

| Module | Artifact | Contents |
|---|---|---|
| `core` | `aem-loki-integrator.core` | OSGi bundle. Exports the facade package `com.adobexp.log`; contains the forwarder (`LogbackLokiBootstrap`) and the MDC filter (`LokiMdcFilter`) in `com.adobexp.aem.loki`. |
| `all` | `aem-loki-integrator.all` (zip) | Content package that installs the core bundle under `/apps/aem-loki-integrator-packages/application/install`. **Ships no OSGi configuration.** |
| `example-osgi-config` | – | Copy-ready configuration templates for both components. |

The `loki4j/` folder is a leftover from the 1.x design and is not part of the
build.

Coordinates: groupId `com.adobexp.loki`, released to Maven Central.

## Using it in an AEMaaCS project

### 1. Add the dependencies

Compile against the facade in every module that logs (the bundle is supplied
at runtime, hence `provided`):

```xml
<dependency>
    <groupId>com.adobexp.loki</groupId>
    <artifactId>aem-loki-integrator.core</artifactId>
    <version>${aem-loki-integrator.version}</version>
    <scope>provided</scope>
</dependency>
```

Deploy the bundle by embedding the `all` package in your project's `all`
package:

```xml
<!-- dependency -->
<dependency>
    <groupId>com.adobexp.loki</groupId>
    <artifactId>aem-loki-integrator.all</artifactId>
    <version>${aem-loki-integrator.version}</version>
    <type>zip</type>
</dependency>

<!-- filevault-package-maven-plugin <embeddeds> -->
<embedded>
    <groupId>com.adobexp.loki</groupId>
    <artifactId>aem-loki-integrator.all</artifactId>
    <type>zip</type>
    <target>/apps/my-project-vendor-packages/application/install</target>
</embedded>
```

If the bundle is deployed by another package (for example a shared
platform package), list that package under the `aemanalyser-maven-plugin`
`<additionalContentPackageArtifacts>` instead, so the analyser can see that
`com.adobexp.log` is exported.

### 2. Switch your logger imports

```java
// before
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// after
import com.adobexp.log.Logger;
import com.adobexp.log.LoggerFactory;
```

Nothing else in the class changes. The facade mirrors the SLF4J methods
(`trace` … `error` with message, one/two/varargs parameters, or a
`Throwable`, plus `isXxxEnabled()`). Marker overloads are not supported.

### 3. Deploy the configuration

Copy
[`example-osgi-config/com.adobexp.aem.loki.LogbackLokiBootstrap.cfg.json`](example-osgi-config/com.adobexp.aem.loki.LogbackLokiBootstrap.cfg.json)
into your `ui.config` (or equivalent) under the run modes where forwarding
should run, for example `config.author/`, `config.publish/`, or one file in
`config/`. Adjust `labels` (`app`, `tier`) and `loggers` for your project.

The forwarder uses `ConfigurationPolicy.REQUIRE`: **without this file it does
not start** and the facade simply passes through to SLF4J.

`LokiMdcFilter` runs with built-in defaults even without a config file; copy
[`com.adobexp.aem.loki.LokiMdcFilter.cfg.json`](example-osgi-config/com.adobexp.aem.loki.LokiMdcFilter.cfg.json)
only if you want to change them.

### 4. Set the Cloud Manager variables

The example configuration takes its endpoint and credentials from Cloud
Manager environment configuration (**Environments → ⋯ → View & Update**). AEM
resolves the `$[env:…]` and `$[secret:…]` placeholders when it loads the
configuration.

| Name | Type | Example / purpose |
|---|---|---|
| `AEM_LOKI_URL` | Variable | `https://loki.example.com/loki/api/v1/push` |
| `AEM_LOKI_USERNAME` | Variable | Basic auth user |
| `AEM_LOKI_PASSWORD` | **Secret** | Basic auth password |
| `AEM_LOKI_GATEWAY_KEY` | **Secret** | Value of the `X-Loki-Gateway-Key` header (see [Securing the endpoint](#securing-the-endpoint)) |
| `AEM_LOKI_ENV` | Variable (optional) | `environment` label, e.g. `DEV`, `STAGE`, `PROD`. Defaults to `LOCAL`. |

Variables can be scoped to Author, Publish or both, so one configuration
file can serve every environment.

Never commit real URLs, user names, passwords or header values to the
configuration files.

When `AEM_LOKI_URL` is not defined (for example on a local SDK without the
variable), the forwarder logs a warning or error and stays dormant; it never
pushes anywhere unintended. To run locally, export the variables before
starting the SDK.

## Configuration reference

### `com.adobexp.aem.loki.LogbackLokiBootstrap`

| Property | Type | Default | Description |
|---|---|---|---|
| `url` | String | `http://localhost:3100/loki/api/v1/push` | Loki push endpoint. Empty → forwarder stays dormant. |
| `username` | String | (empty) | Basic auth user. Leave `username` and `password` empty for no auth. |
| `password` | Password | (empty) | Basic auth password. |
| `headers` | String[] | (none) | Extra HTTP headers sent with every push. See [Extra request headers](#extra-request-headers). |
| `labels` | String[] | `app=aem`, `environment=LOCAL`, `tier=Author`, `host=${HOSTNAME}`, `level=%level` | Loki stream labels, one `key=value` per entry. See [Labels](#labels). |
| `messagePattern` | String | `*%level* [%thread] %logger \| %msg` | Layout of each log line. See [Message pattern](#message-pattern). |
| `loggers` | String[] | `com.adobexp.aem:DEBUG` | Which events are forwarded. See [Loggers](#loggers). |
| `batchMaxItems` | Integer | `700` | Maximum events per push; reaching it triggers an immediate push. |
| `batchTimeoutMs` | Integer | `9000` | Push interval in ms (minimum 250). |
| `verbose` | Boolean | `false` | Log every successful push and a heartbeat with counters (seen, matched, queued, dropped, pushed, failed). |
| `facadeEnabled` | Boolean | `true` | Off switch. `false` → nothing is forwarded and no thread or HTTP client is started; facade calls still reach SLF4J. |
| `sendQueueMaxBytes` | Long | `0` | Reserved; ignored. |

#### Loggers

One `<logger>:<LEVEL>` (or `<logger>=<LEVEL>`) per entry. An entry matches
the logger itself and everything below it (`com.acme` matches
`com.acme.core.Foo`, not `com.acmeother`). `ROOT` matches everything.

Levels: `ERROR`, `WARN`, `INFO`, `DEBUG`, `TRACE` (aliases: `FATAL`/`SEVERE`
→ `ERROR`, `WARNING` → `WARN`, `FINE` → `DEBUG`, `FINER`/`FINEST`/`ALL` →
`TRACE`).

```json
"loggers": [
  "com.acme:DEBUG",
  "com.adobexp:INFO"
]
```

The forwarder's own diagnostics (`com.adobexp.aem.loki.*`) are never
forwarded, to avoid feedback loops. Look for them in `aemerror.log`.

#### Labels

One `key=value` per entry. Values may contain:

| Token | Value |
|---|---|
| `%level` | Event level |
| `%logger`, `%logger{N}` | Logger name, optionally shortened |
| `%thread` | Thread name |
| `%X{key}` / `%mdc{key}` | MDC value |
| `${HOSTNAME}` | Environment variable (resolved by the bundle at runtime) |
| `${env:NAME;default=X}` | Environment variable `NAME`, or `X` |

`$[env:…]` / `$[secret:…]` are a different mechanism: AEM fills them in
once, when it loads the configuration. Both can be used together.

Keep label cardinality low. Do not put user ids, request ids or paths in
labels; put them in the message pattern instead.

#### Message pattern

| Token | Output |
|---|---|
| `%level` / `%p` | Level |
| `%logger` / `%c`, `%logger{N}` | Logger name, optionally shortened |
| `%thread` / `%t` | Thread name |
| `%msg` / `%m` / `%message` | Formatted message |
| `%ex` / `%exception` / `%throwable` | Stack trace, including causes (empty if none) |
| `%X{key}` / `%mdc{key}` | MDC value (e.g. from `LokiMdcFilter`) |
| `%date` / `%d` | ISO-8601 timestamp |
| `%n` | Newline |

Unknown tokens are written as-is, so typos are visible in Loki. Loki stores
the event time separately, so `%date` is rarely needed.

Recommended pattern:

```
*%level* [%thread] [%X{userID}|%X{sessionID}|%X{requestID}] %logger{100} | %msg%n%ex
```

#### Extra request headers

One `Name: Value` (or `Name=Value`) per entry; values may contain `:` and
`=`. Use them for a shared-secret header checked in front of Loki, or for
`X-Scope-OrgID` on a multi-tenant Loki.

```json
"headers": [
  "X-Loki-Gateway-Key: $[secret:AEM_LOKI_GATEWAY_KEY]",
  "X-Scope-OrgID: my-tenant"
]
```

Entries are checked when the configuration is activated. These are skipped
with a warning in `aemerror.log`:

- invalid header names, and values containing line breaks;
- headers Java does not allow to be set (`Host`, `Content-Length`,
  `Connection`, …);
- `Content-Type` and `Content-Encoding`, which the forwarder sets itself;
- `Authorization` while `username`/`password` are set (allowed when they are
  empty, e.g. for a Bearer token);
- empty values.

A value that still contains `$[` after loading triggers a warning, which
usually means the Cloud Manager variable or secret is not defined.

Header values are never logged; the startup log line lists header names
only.

### `com.adobexp.aem.loki.LokiMdcFilter`

A Sling filter that runs on every request and sets MDC keys, so each log line
can be traced to the user, session and request that produced it. Previous
values are restored when the request ends.

| Property | Type | Default | Description |
|---|---|---|---|
| `enabled` | Boolean | `true` | Off switch for the filter. |
| `userIdKey` | String | `userID` | MDC key for the user id. Empty → not set. |
| `hashUserId` | Boolean | `false` | Store the first 12 hex characters of the SHA-256 of the user id instead of the id. Recommended for production. |
| `skipAnonymous` | Boolean | `false` | Do not set the user id for anonymous requests. |
| `sessionIdKey` | String | `sessionID` | MDC key for the session id. Empty → not set. |
| `sessionIdSource` | String | `http` | `http` (HTTP session id), `resolver` (hash of the request's ResourceResolver), or `both` (`http@resolver`). |
| `requestIdKey` | String | `requestID` | MDC key for a random 16-hex-character id per request. Empty → not set. |
| `resourcePathKey` | String | `resourcePath` | MDC key for the request URI. Empty → not set. |
| `resourcePathMaxLength` | Integer | `256` | Longer URIs are truncated. |

The keys appear in Loki only if `messagePattern` (or a label) references
them with `%X{…}`.

## Securing the endpoint

A typical self-hosted setup, which the `headers` property is designed for:

```
AEMaaCS ──HTTPS──► AWS ALB ──► Apache reverse proxy ──► Loki
                   listener     Basic Auth
                   rule: header (username / password)
                   X-Loki-Gateway-Key
                   must match,
                   else 403
```

- Expose the load balancer on **HTTPS port 443**: the header and Basic auth
  credentials must not travel in clear text, and AEMaaCS reaches port 443
  without Advanced Networking. Non-standard ports or allow-listing a fixed
  AEM egress IP require Advanced Networking (flexible or dedicated egress).
- Store the header value and the password as Cloud Manager **secrets**.

## Delivery behaviour and limits

- Events are queued in memory (capacity `max(batchMaxItems × 4, 1024)`) and
  pushed every `batchTimeoutMs`, or as soon as `batchMaxItems` events are
  waiting.
- The push body is gzip-compressed when that makes it smaller (bodies of at
  least 1 KiB).
- If the queue is full, the **oldest** events are dropped.
- A push that fails (non-2xx response or network error) is logged as
  `Loki push failed` / `Loki push error` and **not retried**; that batch is
  lost.
- Logging never blocks or fails the calling thread; all network I/O happens
  on one background thread (`aem-loki-forwarder`).
- On deactivation or reconfiguration the queue is flushed (up to 5 seconds).

## Turning it off

| Goal | How |
|---|---|
| Stop forwarding, keep the config | `"facadeEnabled:Boolean": false` |
| Stop forwarding in one environment | Leave `AEM_LOKI_URL` undefined there (the forwarder stays dormant) |
| Remove completely | Remove the `LogbackLokiBootstrap` configuration |
| Stop MDC enrichment | `LokiMdcFilter` config with `"enabled:Boolean": false` |

In every case, facade calls keep writing to `aemerror.log`.

## Troubleshooting

Look in `aemerror.log` (Cloud Manager download or
`aio cloudmanager:tail-log`) for `com.adobexp.aem.loki` messages:

| Message | Meaning |
|---|---|
| `Loki forwarder started (url=…, extraHeaders=[…], …)` | Running with these settings. |
| `Loki forwarder: facade disabled - Loki forwarding is off.` | `facadeEnabled` is `false`. |
| `Loki push URL is empty` / `Invalid Loki push URL` | `url` missing or unresolved (check `AEM_LOKI_URL`). |
| `No loggers configured` | `loggers` is empty; nothing will be forwarded. |
| `Loki push failed: status=401` | Basic auth rejected (check username/password). |
| `Loki push failed: status=403` | Usually the gateway header is missing or wrong. |
| `Ignoring Loki request header '…'` | A `headers` entry was rejected; the message says why. |

Set `verbose` to `true` temporarily to see each push and periodic counters.
If nothing arrives, check that your classes import `com.adobexp.log.Logger`
and that their logger names match a `loggers` entry.

## Building

```bash
mvn clean install                    # builds core and all
mvn clean install -Dgpg.skip=true    # local build: skip artifact signing
```

Releases are built and signed by Jenkins with the Maven release plugin and
published to Maven Central.

To try it on a local AEM SDK, upload and install
`all/target/aem-loki-integrator.all-<version>.zip` with Package Manager
(`/crx/packmgr`), then confirm in `/system/console/components?filter=com.adobexp.aem.loki`
that `LogbackLokiBootstrap` is active (it stays *unsatisfied* until its
configuration is present).

## Upgrade notes

- **3.2.x → current**:
  - The on-disk log tailer has been removed. It could not read the pod log files on AEMaaCS. The properties `tailerEnabled`, `logFiles` and `tailIntervalMs` are obsolete; leftover values are ignored, so existing configurations keep working, but you can delete them.
  - New `headers` property.
  - `facadeEnabled: false` now starts nothing at all.
- **3.2.0**: Loki filtering became independent of Sling log levels;
  `loggers` alone decides what is forwarded.
- **3.0.0**: the facade replaced the earlier designs (1.x: a Logback /
  loki4j appender; 2.x: the OSGi Log Reader Service), neither of which works
  on AEMaaCS. Application code must import
  `com.adobexp.log.Logger` to be forwarded.

## License

See [LICENSE](LICENSE).
