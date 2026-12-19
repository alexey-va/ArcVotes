import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { test, expect, waitForAssertion, waitForStable } from '@drownek/plugwright';

const CALLBACK_SECRET = process.env.ARC_VOTES_MONITORING_MINECRAFT_SECRET;
const run = promisify(execFile);

async function postVote(playerOrName, timestamp) {
  assert.ok(CALLBACK_SECRET, 'callback secret must be supplied by the E2E environment');
  const nickname = typeof playerOrName === 'string' ? playerOrName : playerOrName.username;
  const response = await fetch('http://127.0.0.1:9187/callbacks/monitoring-minecraft', {
    method: 'POST',
    headers: {
      authorization: `Bearer ${CALLBACK_SECRET}`,
      'content-type': 'application/json',
    },
    body: JSON.stringify({ nickname, server_id: 43, timestamp }),
  });
  assert.equal(response.status, 200, await response.text());
}

async function balance(player, currency = 'vault', signal) {
  const uuid = player.bot._client.uuid;
  assert.ok(uuid && process.env.E2E_REDIS_CONTAINER, 'Expected a player UUID and the disposable Redis container');
  const { stdout } = await run('docker', [
    'exec', process.env.E2E_REDIS_CONTAINER, 'redis-cli', '--raw', '-e',
    'ZSCORE', `arcvotes-e2e-rediseco:balances_${currency}`, uuid,
  ], { signal, timeout: 5000 });
  const amount = Number(stdout.trim()); // A missing account has the fixture's starting balance of zero.
  assert.ok(Number.isFinite(amount), `Invalid persisted ${currency} balance: ${stdout}`);
  return amount;
}

function rewardBalances(player, signal) {
  return Promise.all([balance(player, 'vault', signal), balance(player, 'tokens', signal)]);
}

async function assertReward(player, signal) {
  await waitForAssertion(async () => {
    assert.deepEqual(await rewardBalances(player, signal), [1000, 3], 'Expected 1000 Vault coins and 3 tokens');
  }, { signal });
}

async function assertStableReward(player, signal) {
  await waitForStable(async () => {
    const [coins, tokens] = await rewardBalances(player, signal);
    return coins === 1000 && tokens === 3;
  }, { signal, duration: 3000, interval: 250, message: 'A callback retry changed the persisted reward' });
}

test('/vote chat renders the configured voting sites', async ({ player }) => {
  player.chat('/vote chat');
  await expect(player).toHaveReceivedMessage('MinecraftRating');
  await expect(player).toHaveReceivedMessage('HotMC');
});

test('/vote gui opens the real menu and /vote status reports provider readiness', async ({ player }) => {
  player.chat('/vote gui');
  const gui = await player.gui({ title: /Voting sites|Голосования/ });
  const minecraft = gui.locator((item) => {
    const text = [item.getDisplayName(), ...item.getLore()].join(' ');
    return /MinecraftRating|Minecraft/i.test(text);
  });
  await expect(minecraft).toHaveLore('Click');
  const minecraftText = `${minecraft.displayName()} ${minecraft.loreText()}`;
  assert.match(minecraftText, /MinecraftRating|Minecraft/i);
  assert.notEqual(minecraft.loreText().trim(), '', 'vote item must expose status/action lore');
  await minecraft.click();
  await expect(player).toHaveReceivedMessage(/Voting link|Ссылка для голосования/i);
  await player.makeOp();
  player.chat('/vote status');
  await expect(player).toHaveReceivedMessage(/MySQL:.*(working|работает)/i);
  await expect(player).toHaveReceivedMessage(/Rewards:.*(working|работает)/i);
});

test('signed callback delivers real vault and token rewards exactly once', async ({ player, signal }) => {
  const timestamp = new Date().toISOString();
  assert.equal(await balance(player, 'vault', signal), 0);
  assert.equal(await balance(player, 'tokens', signal), 0);

  await postVote(player, timestamp);
  await expect(player).toHaveReceivedMessage(/MonitoringMinecraft vote was recorded/i, { timeout: 15000 });
  await expect(player).toHaveReceivedMessage(/\+1000/);
  await expect(player).toHaveReceivedMessage(/\+3/);
  await assertReward(player, signal);
  await postVote(player, timestamp);
  await assertStableReward(player, signal);
});

test('offline signed callback is delivered on first login and survives reconnect', async ({ createPlayer, signal }) => {
  const username = 'OfflineVoteE2E';
  const timestamp = new Date().toISOString();
  await postVote(username, timestamp);

  const player = await createPlayer({ username });
  await expect(player).toHaveReceivedMessage(/MonitoringMinecraft vote was recorded/i, { timeout: 15000 });
  await expect(player).toHaveReceivedMessage(/\+1000/);
  await expect(player).toHaveReceivedMessage(/\+3/);
  await assertReward(player, signal);

  await player.rejoin();
  await assertReward(player, signal);
  await postVote(player, timestamp);
  await assertStableReward(player, signal);
});
