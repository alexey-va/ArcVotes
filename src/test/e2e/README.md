# Real Paper voting menu tests

CI runs `bash ../arc-core/.github/actions/paper-e2e/run.sh build/plugwright --shared-client plugwrightTest` with Java 25 after the shared Paper E2E
action verifies and stages Paper 26.3 and the ARC providers
in `build/paper-e2e/`. Plugwright 2.0.4 and Node 22.14.0 drive a native 26.3 client (protocol 777). Paper uses disposable data in `build/plugwright` on 127.0.0.1:25565.

Tests check configured voting-site names in chat, the inventory menu's voting
item and lore, its click-to-link response, and the admin status with real
provider readiness. The E2E fixture also enables the real loopback MonitoringMinecraft
callback, MySQL ledger, Vault, and RedisEconomy 4.5.12 providers. It submits a
synthetic bearer callback with a CI-generated secret, verifies the configured
1000 vault and 3 tokens in the RedisEconomy account for the connected UUID, then
replays the same callback and proves both balances remain unchanged.

The callback secret is generated only in the CI process environment; it is not
stored in tracked YAML or fixtures. `E2E_REDIS_CONTAINER` identifies the
disposable zero-balance Redis 7.4 service. CI retains runner and Paper logs on
every outcome.
