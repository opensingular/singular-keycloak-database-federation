# Keycloak federated-storage contention investigation

## Scope and conclusion

The H2 lock conflict and 300-second transaction timeout are confirmed by the incident evidence supplied for this investigation. The original source of the 300-second delay is **not established**. This patch reduces proven write amplification and failure amplification; it is not proof that the production incident is completely resolved.

The approved scope preserves persisted attribute synchronization. No Keycloak/Hibernate upgrade, database migration, production configuration change, authentication-flow change, manual transaction completion, asynchronous session access, shared user cache, or cross-realm lock is introduced.

All Java sources, configuration/model utilities, existing tests, Maven dependencies, SPI registration, README, and release workflow were inspected. Production SQL configurations, thread dumps, request timings, database files, and the deployed EAR were not available.

## Execution paths and evidence

Source references below describe the patched working tree. The implementation diff also records the original code.

| Method | Finding |
| --- | --- |
| [UserAdapter constructor](src/main/java/org/opensingular/dbuserprovider/model/UserAdapter.java#L27) | Reads Keycloak federated attributes, sorts every external SQL column, and synchronizes them during construction. Previously caught every exception, logged it, and returned a potentially incomplete user. |
| [synchronizeAttribute](src/main/java/org/opensingular/dbuserprovider/model/UserAdapter.java#L37) | Already compared normalized values, but the comparison used a lossy profile-attribute view. The patch checks complete stored values before a proposed write. |
| [mergeValues](src/main/java/org/opensingular/dbuserprovider/model/UserAdapter.java#L49) | Overwrite disabled: retain visible existing values first, then append the trimmed external value without duplicates. Overwrite enabled: use only the nonblank external value. This algorithm is unchanged. |
| [toUserModel](src/main/java/org/opensingular/dbuserprovider/DBUserStorageProvider.java#L50) | Eagerly constructs every adapter in the returned list. Now checks rollback-only state before each adapter. |
| [getUserById](src/main/java/org/opensingular/dbuserprovider/DBUserStorageProvider.java#L154) | Extracts the external ID, runs configured SQL, and constructs an adapter. Identifier generation remains `f:<component-id>:<external-id>`. |
| [getUserByUsername](src/main/java/org/opensingular/dbuserprovider/DBUserStorageProvider.java#L164) | Runs configured username SQL and constructs an adapter. No new lookup cache is introduced. |
| [getUserByEmail](src/main/java/org/opensingular/dbuserprovider/DBUserStorageProvider.java#L172) | Delegates to username lookup. Correctness depends on configured SQL supporting this existing convention; unchanged. |
| [count overloads](src/main/java/org/opensingular/dbuserprovider/DBUserStorageProvider.java#L188) | Existing `(realm, search)` and `(realm, params)` overloads did not override the SPI's reversed argument order. Default SPI counts enumerated users. New correctly ordered string/map overrides issue aggregate SQL without constructing adapters; old public overloads remain. |
| [searchForUser / internalSearchForUser](src/main/java/org/opensingular/dbuserprovider/DBUserStorageProvider.java#L232) | Positive bounded pages reach external SQL pagination. Unpaginated calls intentionally remain unbounded. Map searches still use the first parameter value, not all predicates. |
| [UserRepository.findUsers](src/main/java/org/opensingular/dbuserprovider/persistence/UserRepository.java#L144) | Previously sent zero/negative limits to Hibernate's limit handler, generating an unbound pagination placeholder for PostgreSQL. Zero now returns no rows without acquiring a connection. Negative maximum means unlimited; offset-only unlimited reads skip JDBC rows. |
| [UserRepository.doQuery](src/main/java/org/opensingular/dbuserprovider/persistence/UserRepository.java#L37) | Uses try-with-resources for connection, statement and result set. Previously converted SQL failure into null, allowing callers to report missing users, empty lists, zero counts, or rejected credentials. Now propagates a storage exception with its cause. |
| [factory / pool ownership](src/main/java/org/opensingular/dbuserprovider/DBUserStorageProviderFactory.java#L50) | Configurations are keyed by provider component ID; shared pools are reference-counted and retired after active instances close. No demonstrated per-query connection leak was found. Production pool logic is unchanged. |
| [credential validation](src/main/java/org/opensingular/dbuserprovider/DBUserStorageProvider.java#L82) | Existing password validation and optional cached-user refresh remain unchanged. The external password-hash query remains necessary. |

### Confirmed write-amplification defect

Keycloak 12.0.2's superclass exposes only the first stored value for email, first name, and last name in `getAttributes()`. `getAttribute(name)` returns the complete stored list.

For example, with overwrite disabled:

1. Persisted email values are `[old, new]`; external email is still `new`.
2. The constructor's public attribute snapshot contains `[old]`.
3. Merging produces `[old, new]`, which compares unequal to `[old]`.
4. Before this patch, every lookup wrote the same complete list again.
5. The patch compares the proposed list with the complete stored list and skips that redundant write.

The existing merge algorithm, profile aliases, null/blank handling, username behavior, external identifiers, and Keycloak-only attributes remain unchanged. The extra complete-value read happens only when the original comparison proposes a write; it adds an H2 attribute read on that path, not another PostgreSQL lookup.

### Why this reaches H2 flush and can race

Keycloak 12.0.2's `JpaUserFederatedStorageProvider.setAttribute()` calls `createIndex()`, deletes the named attribute, explicitly calls `EntityManager.flush()`, and persists replacement values. `createIndex()` finds `FEDERATED_USER` and persists it if absent.

Two concurrent requests can both see absent/outdated state and both attempt these operations. The comparison is not an atomic database operation. Equal values are logically idempotent, but the delete/flush/insert implementation still performs writes. Sorting attribute names does not serialize transactions.

The repeated/concurrent unchanged-lookup tests reproduce the redundant setter calls before the patch and verify their absence afterward. They do **not** reproduce actual H2 row locks or validate concurrent first-time index creation.

### Why synchronization was not removed

The superclass obtains profile properties and custom attributes from federated storage. The existing provider also persists old external values with precedence when overwrite is disabled. Simply deleting synchronization would remove functionality; replacing it with a transient read-through view would change history/precedence across requests.

Necessary first-load and changed-value synchronization therefore remains. These writes can still conflict. A completely write-free lookup design needs a separately approved synchronization lifecycle and migration/semantic analysis.

### Transaction and serialization behavior

The provider does not begin, commit, roll back, or close Keycloak-managed transactions. External JDBC connections are obtained from its Hikari pool; no explicit JTA/XA enlistment is implemented here.

External rows and adapter lists are materialized synchronously. Keycloak's outer provider/representation streams can defer invocation until response serialization. Inherited attribute, role, group, enabled, and required-action accessors can also perform Keycloak database reads during representation building. There is no provider-owned live JDBC stream or background KeycloakSession use.

Previously a failed adapter could be returned and enumeration could continue for thousands of users in an unusable transaction. Exceptions now escape immediately. Lookup/search entry and per-adapter conversion also check `getRollbackOnly()`. This is a cooperative check, not an interrupt or guaranteed detection of every asynchronous timeout state; failure propagation remains essential.

No evidence establishes which operation consumed the original 300 seconds. Cumulative attribute flushes, lock waits, external query execution/connection acquisition, serialization work, and rollback work require separate timed evidence. Rollback stack frames alone do not identify the original delay.

## Multi-realm behavior

- One provider component per realm remains the supported configuration.
- Pools remain keyed by component ID, not realm name, username, or external user ID. Component IDs must be unique as managed by Keycloak.
- Each adapter receives its original realm and component; no static user/attribute/transaction cache is added.
- Tests use identical external ID `1` and username `alice` in two real JDBC databases with different emails/passwords and different provider components. They verify distinct federated IDs, realm-correct attribute writes, database-specific counts/searches, credential separation, and continued realm-B operation when realm A's mocked transaction becomes rollback-only.
- A factory test verifies that reconfiguring/retiring one realm's component does not retire the other component's active pool.
- These are SPI/JDBC tests, not a running Keycloak multi-realm deployment. They assume Keycloak routes calls to the correct realm/component. Existing SQL must enforce tenant boundaries if realms share an external database; no realm predicate is injected.

## Implemented changes

| Priority | Change | Remaining limitation |
| --- | --- | --- |
| P0/P1 | Avoid unchanged mapped-profile rewrites using the complete-value comparison. | New/changed attributes still persist; first-insert and competing-update races remain possible. |
| P2 | Respect zero, negative offset, negative maximum, positive limits and offsets. | Unbounded SPI operations are not silently capped. Unlimited positive-offset calls traverse skipped JDBC rows. |
| P3 | Propagate constructor/SQL errors; stop lookup/enumeration when rollback-only is reported. | No manual transaction management or retry within a failed transaction; actual JTA timeout recovery requires DEV validation. |
| P4 | Implement correctly ordered string/map SPI count methods using aggregate SQL. | No speculative request cache or removal of necessary credential/cache-refresh queries. Group-filtered defaults and legacy overloads are not redesigned. |

Production changes are limited to the provider, adapter, repository, pagination value object, and the dependency-copy scope in [pom.xml](pom.xml). Test-only Mockito and H2 dependencies were added. Runtime-only dependency copying prevents these new test dependencies from being copied into the distribution; it does not delete stale pre-existing distribution files.

The modified-file inventory also includes [README.md](README.md), this report, the four test suites listed below, and [TestDataSourceProvider](src/test/java/org/opensingular/dbuserprovider/persistence/TestDataSourceProvider.java). The package build updates the tracked [provider JAR](dist/singular-user-storage-provider.jar); this is generated build output, not a separately validated production EAR.

No production dependency versions changed. Maven still targets Keycloak 12.0.3, Hibernate 5.4.18.Final (provided), and Java 8 bytecode. The production environment described uses Keycloak 12.0.2, Hibernate 5.3, and Java 11; this pre-existing mismatch is not silently resolved by this patch.

## Tests and build evidence

### Testing strategy

This is a storage SPI library, not a standalone HTTP application. Preserve the existing JUnit/Maven suite, add Mockito-backed Keycloak/federated-storage tests, and exercise repository SQL with isolated H2 1.4.197 databases in PostgreSQL compatibility mode. Each JDBC test creates its own UUID-named database and closes its keeper connection and provider. No production data is used.

Critical journeys are repeated lookup with persisted history; concurrent unchanged lookup with separate mocked request sessions; paginated search/count; failure followed by a fresh request; credential validation; and cross-realm identity separation.

No prior E2E/integration test assets were found; the two existing factory unit tests are retained. The canonical command remains `mvn clean package`. Real PostgreSQL/WildFly/JTA validation is a separate required DEV tier. Browser testing does not apply to this library.

| Command | Result |
| --- | --- |
| Baseline `mvn -B test` | PASS, exit 0: 2 existing tests. |
| Initial new regressions before production edits | FAIL, exit 1: 17 tests, 10 failures and 1 error, exposing redundant writes, swallowed failures, incorrect count dispatch and pagination. |
| `mvn -B clean test -Dkeycloak.version=12.0.2 -Dmaven.compiler.release=11` | PASS, exit 0: 24 tests, no failures/errors/skips; compiled with Java 11 APIs using JDK 17. |
| `mvn -B clean package` | PASS, exit 0: 24 tests, no failures/errors/skips, provider JAR built with the existing default configuration. |

| Suite | Tests | Coverage |
| --- | --- | --- |
| [UserAdapterTest](src/test/java/org/opensingular/dbuserprovider/model/UserAdapterTest.java) | 6 | Repeated and two-thread unchanged lookups; mapped email/name history; overwrite and blank-value semantics; Keycloak-only attributes; constructor exception propagation. |
| [UserRepositoryTest](src/test/java/org/opensingular/dbuserprovider/persistence/UserRepositoryTest.java) | 8 | Real H2 JDBC filtering/pagination/counts; zero page without connection acquisition; unlimited/offset cases; SQL failures; absent data source; resource closure; digest and bcrypt validation. |
| [DBUserStorageProviderTest](src/test/java/org/opensingular/dbuserprovider/DBUserStorageProviderTest.java) | 7 | Multi-user searches; aggregate count dispatch; stopping after first failed adapter; rollback-only checks; fresh request after failure; lookup/credential behavior; multi-realm separation. |
| [DBUserStorageProviderFactoryTest](src/test/java/org/opensingular/dbuserprovider/DBUserStorageProviderFactoryTest.java) | 3 | Concurrent creation, pool retirement, and separate realm-component lifetimes. |

Mock tests verify absence of federated-storage setter calls for unchanged users, **not** absence of every SQL statement in a running Keycloak request. The JDBC tests represent the external user store, not Keycloak's internal federated-user schema. No actual `FEDERATED_USER` SQL trace, Hibernate/JTA rollback, PostgreSQL execution, first-insert race, or end-to-end authentication flow was validated.

An intermediate compatibility run found a test-only try-with-resources assumption incompatible with the Keycloak Provider interface; that test was corrected to call `close()` explicitly. Both final validation commands pass.

### Runtime validation verdict

```text
environment:
  docker: UNAVAILABLE - docker info: Cannot connect to the Docker daemon at unix:///Users/marc-andre.rochette/.docker/run/docker.sock
  node: UNAVAILABLE - node --version: Bad CPU type in executable
  playwright: NOT_APPLICABLE - no standalone browser application
  infra-tier: FALLBACK(embedded H2 JDBC + mocked Keycloak SPI) - Docker daemon unavailable
  browser-tier: SKIPPED - library only
startup: UNVERIFIED - no standalone entry point or local Keycloak/WildFly runtime
integration: PASS - exit_code: 0; repository/provider JDBC tests included in 24 passing tests; PostgreSQL and server JTA unverified
e2e: UNVERIFIED - exit_code: n/a (not run); no running Keycloak authentication or multi-realm deployment
overall: NEEDS_SIGNOFF - source/build checks pass; production-fidelity runtime testing still required
```

Only JDK 17.0.18 was installed. `--release 11` checks source/API compatibility; it is not execution on Java 11. PostgreSQL-specific SQL, collation, query plans, schemas/types and lock behavior are not established by H2 compatibility mode. Hibernate 5.3 runtime interoperability remains unverified. Maven also reports an existing unpinned dependency-plugin warning and an optional repository certificate warning.

## Remaining issues deliberately not redesigned

- Full read-only lookups and atomic cross-request attribute synchronization.
- Unlimited enumeration and caller-selected very large pages; silently capping these can break export and SPI consumers.
- Map filters use an arbitrary first value and ignore other predicates. Group-related count overloads also have pre-existing semantic limitations.
- The default search SQL advertises multiple placeholders, while repository search binds one supplied search value. Actual configured SQL must be inspected.
- Email lookup delegates to username SQL. Cached credential refresh can perform an extra external lookup; deleted users in that path need separate analysis.
- Profile/role/group/attribute serialization can still make Keycloak reads.
- External SQL query timeout, pool saturation, logging volume, and data-source lifecycle edge cases were not proven causes of this incident and were not broadly changed.
- The existing EAR workflow explicitly bundles Hibernate libraries and dependencies, despite the Maven `provided` scope. The deployed EAR and WildFly module resolution must be inspected before deployment. `mvn package` builds a JAR, not that EAR.

## Production risks and rollback

1. Database outages now surface as request/authentication infrastructure errors, rather than misleading user-not-found or wrong-password results. This is intentional fail-fast behavior; validate monitoring and client responses.
2. Complete-value comparison adds a federated attribute read on proposed-write paths. Measure the tradeoff against the avoided flushes using realistic attribute counts.
3. Aggregate counts rely on the configured count/search SQL matching the listing population. Validate each realm's configuration.
4. Necessary concurrent writes remain and can still fail. No retry is attempted inside a rollback-only transaction.
5. Test dependencies are not production runtime upgrades. Do not copy test JARs or change the EAR library layout as part of this patch.

Before deploying, retain the exact currently deployed EAR and its checksum, record each realm's component IDs/configuration, and obtain an approved recoverable internal-database backup. Deploy only the DEV-validated replacement EAR through the existing WildFly procedure.

To roll back: restore that exact previous EAR through the same procedure and verify deployment health, then repeat representative login and user-query checks in every realm. No schema or configuration migration was introduced, so no database rollback is normally required. Do not delete/replace the live H2 database or change provider component IDs to roll back this code.

## Required DEV validation before PROD

1. Use the actual Keycloak 12.0.2/WildFly 21/Java 11 runtime, internal H2 1.4.197 and external PostgreSQL, with representative configuration and data volumes. Confirm the effective Hibernate version and EAR class origins.
2. Configure at least two realms with separate components/data sources and colliding external IDs/usernames. Repeat with correctly tenant-filtered queries if production shares one external database. Check login, realm roles/groups, disabled users, required actions, email verification, custom token mappers and cached-user refresh in each realm.
3. Trace internal SQL in DEV: first lookup, repeated unchanged lookup, changed-value lookup, and parallel unchanged/first-time lookups. For already synchronized unchanged users, verify this adapter causes no attribute/index INSERT/UPDATE/DELETE calls; distinguish unrelated Keycloak writes.
4. Exercise zero, positive and unspecified bounds, multiple pages and large explicit enumerations. Ensure configured queries have stable ordering, and compare string/map counts to matching results in each realm.
5. Inject external SQL failure and internal federated-storage failure in DEV. Verify prompt request failure, no continued adapter enumeration/error avalanche, Keycloak-owned rollback, and success of later requests in fresh sessions. Confirm another realm remains functional where the failure is isolated.
6. Exercise real H2 conflicting transactions and timeout/reaper behavior separately. Passing mocked rollback tests is not evidence that H2 undo or WildFly reaper behavior has been fixed.
7. Collect request/transaction durations, connection acquisition and external SQL time, adapter count, attribute setter/flush counts and serialization time, correlated by realm/component/request. Avoid recording passwords, SQL parameter values or user attributes. Capture thread dumps and database wait evidence before the timeout, not only during rollback.
8. Compare pre/post latency, write counts and error volume under representative concurrent load. Keep the 300-second timeout unchanged. Approve rollout only after the remaining behavior and classloading risks are understood.

## Upstream references checked

- [Keycloak 12.0.2 adapter implementation](https://github.com/keycloak/keycloak/blob/12.0.2/server-spi/src/main/java/org/keycloak/storage/adapter/AbstractUserAdapterFederatedStorage.java)
- [Keycloak 12.0.2 federated JPA storage](https://github.com/keycloak/keycloak/blob/12.0.2/model/jpa/src/main/java/org/keycloak/storage/jpa/JpaUserFederatedStorageProvider.java)
- [Keycloak 12.0.2 query SPI](https://github.com/keycloak/keycloak/blob/12.0.2/server-spi/src/main/java/org/keycloak/storage/user/UserQueryProvider.java)
- [Keycloak 12.0.2 admin user serialization](https://github.com/keycloak/keycloak/blob/12.0.2/services/src/main/java/org/keycloak/services/resources/admin/UsersResource.java)
- [Keycloak 12.0.2 transaction manager](https://github.com/keycloak/keycloak/blob/12.0.2/services/src/main/java/org/keycloak/services/DefaultKeycloakTransactionManager.java)
