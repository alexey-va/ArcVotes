# ArcVotes

Small Paper plugin for RusCrafting vote links, authenticated monitoring callbacks, durable deduplication, and configurable Vault plus RedisEconomy rewards.

`/vote` keeps the compact clickable chat list as the default. `/vote chat` opens the same list explicitly, while `/vote gui` opens a three-row chest menu. Each public monitoring card shows whether the latest vote is still active, the player's all-time vote count on that site, and up to five newest vote timestamps; clicking a card sends its safe clickable URL to chat. GameMonitoring remains accepted and queryable through the callback, history, and administrator check paths, but is intentionally hidden from both public surfaces. [MinecraftRating](https://minecraftrating.ru/faq.html) and [MonitoringMinecraft](https://monitoringminecraft.com/promote/) document rolling 24-hour windows, while [GameMonitoring](https://gamemonitoring.ru/minecraft/servers/14210383/vote) documents 12 hours. [HotMC](https://hotmc.ru/vote-242482) says one vote per day; observed availability establishes its day boundary at 00:00 UTC (03:00 Europe/Moscow).

`/vote admin` and `/arcvotes admin` show the current voting mode and permitted actions to online players with `arcvotes.admin.status` and the local console. Only that console can request `/vote debug` or `/arcvotes debug` for in-memory listener, polling and delivery counters. The vote routes also accept `/votes` and `/golos`.

Administrators can use `/vote check <player>` for the same cached provider-specific view and `/vote history <player> [page]` for a newest-first MySQL history with reward state. `/vote status` reports only observable service health without exposing callback topology. History page size and the maximum accepted page number are live settings under `status`.

Supported callback routes:

| Monitoring | Route | Contract |
| --- | --- | --- |
| MinecraftRating | `POST /callbacks/minecraft-rating` | form fields `username`, `timestamp`, `signature` |
| HotMC | `POST /callbacks/hotmc` | multipart fields `nick`, `time`, `sign` |
| MonitoringMinecraft | `POST /callbacks/monitoring-minecraft` | bearer-authenticated JSON with `nickname`, `server_id`, `timestamp`, and optional `test` |
| GameMonitoring | `POST /callbacks/gamemonitoring` | signed JSON webhook followed by an authoritative vote API lookup |

The HTTP listener binds to loopback by default and is disabled in the bundled configuration. Put it behind the managed TLS reverse proxy, configure one unguessable public callback URL per route, then enable only the adapters whose secrets and expected entity identifiers are present.

Paper reconciles pending rewards for online players every five seconds by default, so a player does not need to reconnect after voting. The interval, per-player batch bound, standard Vault amount, and RedisEconomy currency/amount are configured under `reward`; the bundled plugin remains reward-disabled until an operator enables its production profile.

## Upgrading from schema 4

Stop the old Paper reward workers on all backends before starting the first 0.4.22 worker. Older workers can still create backend-scoped claims after the one-time repair runs. ProxyARC can continue accepting votes with its v4 schema plan.

Schema 5 clears only the backend scope of retained `CLAIMED` vote rewards. On the next delivery attempt the worker quarantines an uncertain claim in `RECOVERY` for operator review without repeating the deposit. Committed payments and other plugins' claims are preserved. After activation verify that no `vote_reward` row in `arc_one_time_uses` remains `CLAIMED` with a non-null `claim_scope`.

## Hot reload

Run `/arcvotes reload` with `arcvotes.admin.reload` after editing `config.yml`, `lang/ru.yml`, `lang/en.yml`, or the plugin-local `.env`. ArcVotes reads and validates an isolated candidate first and publishes the complete generation atomically; an invalid candidate leaves the current settings, callback ingress, and reward delivery active.

Live settings include locale selection and messages, monitoring enablement/presentation/authentication/network policy, reward enablement/components/amounts/currency/limits, vote-status cache settings, GUI history depth and item visuals, GameMonitoring HTTP limits, and the callback body/header/persistence/forwarded-address policy. Callback counters and in-flight requests survive reloads. Pending rows retain their original reward bundle, including a historical premium currency id.

The bundled GUI uses resource-pack-neutral vanilla items. RusCrafting runtime profiles should set `gui.background` to `GRAY_STAINED_GLASS_PANE` with custom model data `11000`, the verified `arc:background` asset. Unknown configured materials fall back to the bundled role material with one actionable warning.

`server-id` and every `mysql` field require a plugin/server restart. While the HTTP listener remains enabled, `http.bind-address`, `http.port`, `http.worker-threads`, and `http.queue-capacity` also require a restart. Those four listener fields can instead be changed live in two reloads: disable `http.enabled`, reload, edit/re-enable, then reload again. Enabling callbacks or rewards live still requires MySQL to have been initialized at startup and the required Vault/RedisEconomy providers to be available.

## Secrets

Tracked YAML contains environment-variable names only. Set the variables named in `config.yml`, or place `KEY=value` entries in the plugin-local `.env` file. The latter is ignored by Git and must be readable only by the Minecraft service account.

## Build

```bash
./gradlew --no-daemon clean test shadowJar
```

The standalone build resolves the pinned public arc-core release. Add
`-ParcCoreDir=../arc-core` only when intentionally testing coordinated local
core changes.

The packaged plugin is `build/libs/ArcVotes-0.4.22.jar`. MySQL integration tests run in CI.
