import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { expect, test, waitUntil } from '@drownek/plugwright';

async function commands(server, player, commands) {
  const marker = `fixture-${randomUUID()}`;
  for (const command of commands) server.execute(command);
  server.execute(`minecraft:tellraw ${player.username} {"text":"${marker}"}`);
  await expect(player).toHaveReceivedMessage(marker);
}

async function assertWorld(server, player, material, secondMaterial = material) {
  const marker = `world-${randomUUID()}`;
  server.execute(`minecraft:execute if block 0 64 0 ${material} if block 1 64 0 ${secondMaterial} run tellraw ${player.username} {"text":"${marker}"}`);
  await expect(player).toHaveReceivedMessage(marker);
}

async function clientBlocks(player, material, signal, secondMaterial = material) {
  await waitUntil(() => [material, secondMaterial].every((expected, x) => player.bot.blockAt(player.bot.entity.position.clone().set(x, 64, 0))?.name === expected), {
    signal, timeout: 10000, message: `${player.username} did not receive ${material}, ${secondMaterial} blocks`,
  });
}

async function grantReplacement(player) {
  await player.makeOp();
  player.chat(`/lp user ${player.username} permission set arcbuild.replace true`);
  await expect(player).toHaveReceivedMessage('Set arcbuild.replace to true');
  await player.deOp();
}

async function selectReplacement(player, server, signal, materials = 2) {
  await commands(server, player, [
    'minecraft:fill -3 64 -3 4 64 4 stone',
    'minecraft:fill -3 65 -3 4 69 4 air',
    'minecraft:fill 0 64 0 1 64 0 oak_planks',
  ]);
  await player.teleport(0.5, 65, 1.5);
  await clientBlocks(player, 'oak_planks', signal);
  await grantReplacement(player);
  await player.giveItem('echo_shard', 1);
  await player.giveItem('diamond_block', materials);
  await player.bot.equip(player.bot.inventory.items().find(item => item.name === 'echo_shard'), 'hand');
  player.chat('/builder wand');
  await expect(player).toHaveReceivedMessage('Your echo shard is now the builder selector.');

  const first = player.bot.blockAt(player.bot.entity.position.clone().set(0, 64, 0));
  const second = player.bot.blockAt(player.bot.entity.position.clone().set(1, 64, 0));
  // Non-forced lookAt waits for the look packet before the raw start-dig packet.
  await player.bot.lookAt(first.position.offset(0.5, 0.5, 0.5), false);
  // Send the real left-click/start-dig packet; the selector cancels mining.
  player.bot._client.write('block_dig', { status: 0, location: first.position, face: 1, sequence: 0 });
  await expect(player).toHaveReceivedMessage('Position 1 selected.');
  await player.bot.activateBlock(second);
  await expect(player).toHaveReceivedMessage('Position 2 selected.');
}

let completionId = 0;
async function completions(player, text) {
  const transactionId = ++completionId;
  const response = once(player.bot._client, 'tab_complete', { signal: AbortSignal.timeout(10000) });
  // Mineflayer's helper omits the transactionId required by the client protocol.
  player.bot._client.write('tab_complete', { transactionId, text });
  const [packet] = await response.catch(cause => { throw new Error(`No completion response for ${text}`, { cause }); });
  assert.equal(packet.transactionId, transactionId);
  return packet.matches;
}

function itemCount(player, material) {
  return player.bot.inventory.items().filter(item => item.name === material).reduce((n, item) => n + item.count, 0);
}

test('a player without an active site can inspect and click the personal returns chest', async ({ player, signal }) => {
  await grantReplacement(player);
  const empty = 'No returns here. Check the server you built on.';
  const before = itemCount(player, 'chest');
  player.chat('/builder returns');
  await expect(player).toHaveReceivedMessage(empty);
  player.chat('/builder projects');
  await waitUntil(() => player.bot.currentWindow?.slots[47]?.name === 'chest', {
    signal, timeout: 10000, message: 'Personal returns chest did not arrive in the projects menu',
  });
  const window = player.bot.currentWindow;
  assert.equal(window.inventoryStart, 54);
  assert.equal(window.slots[10]?.name, 'barrier');
  const since = player.messageBuffer.length;
  await player.bot.clickWindow(47, 0, 0);
  await expect(player).toHaveReceivedMessage(empty, { since });
  await waitUntil(() => window.slots[47]?.name === 'chest' && !window.selectedItem, {
    signal, timeout: 10000, message: 'The menu icon moved into the player inventory',
  });
  player.bot.closeWindow(window);
  assert.equal(itemCount(player, 'chest'), before);
});

test('a second builder cannot confirm the owner’s preview and undo reclaims the refund exactly once', async ({ player, server, createPlayer, signal }) => {
  await selectReplacement(player, server, signal);
  const observer = await createPlayer({ username: 'BuildObserver' });
  await observer.teleport(2.5, 65, 1.5);
  await clientBlocks(observer, 'oak_planks', signal);
  await grantReplacement(observer);
  await observer.giveItem('diamond_block', 2);
  for (const query of ['/builder replace ', '/builder replace oak_planks ']) {
    const names = (await completions(player, query)).map(match => match.match);
    const firstEnglish = names.findIndex(name => /^[a-z]/i.test(name));
    assert.ok(firstEnglish > 0, `${query}: Russian names must precede English: ${names}`);
    assert.ok(names.slice(0, firstEnglish).every(name => /^[а-яё]/i.test(name)));
    assert.ok(names.slice(firstEnglish).every(name => /^[a-z]/i.test(name)));
  }
  for (const [query, expected] of [
    ['/builder replace дуб', 'дубовыеДоски'],
    ['/builder replace oak_planks АЛМ', 'алмазныйБлок'],
    ['/builder replace oak_planks diamond_b', 'diamond_block'],
  ]) {
    const matches = await completions(player, query);
    assert.ok(matches.some(match => match.match === expected), `${query}: ${JSON.stringify(matches)}`);
  }
  const oakMatches = await completions(player, '/builder replace oak_planks oak_');
  assert.ok(oakMatches.length > 0);
  assert.ok(!oakMatches.some(match => match.match === 'oak_door'));
  player.chat('/builder replace дубовыеДоски алмазныйБлок');
  await expect(player).toHaveReceivedMessage('[▶ Build]');
  observer.chat('/builder confirm');
  await expect(observer).toHaveReceivedMessage('The plan or clipboard expired.');
  assert.equal(itemCount(observer, 'diamond_block'), 2);
  assert.equal(itemCount(observer, 'oak_planks'), 0);
  await assertWorld(server, observer, 'oak_planks');
  await clientBlocks(player, 'oak_planks', signal);
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('completed: 2 blocks.');
  await assertWorld(server, observer, 'diamond_block');
  await clientBlocks(player, 'diamond_block', signal);
  await clientBlocks(observer, 'diamond_block', signal);
  await waitUntil(() => itemCount(player, 'diamond_block') === 0 && itemCount(player, 'oak_planks') === 2, { signal });

  const since = player.messageBuffer.length;
  player.chat('/builder undo');
  await expect(player).toHaveReceivedMessage('[▶ Build]', { since });
  // Spend one refunded plank after the undo preview. Confirmation must recheck the inventory.
  await commands(server, player, [`minecraft:clear ${player.username} minecraft:oak_planks 1`]);
  await waitUntil(() => itemCount(player, 'oak_planks') === 1, { signal });
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('Required items or free inventory space are missing.', { since });
  await assertWorld(server, observer, 'diamond_block');
  await clientBlocks(observer, 'diamond_block', signal);
  assert.equal(itemCount(player, 'diamond_block'), 0);
  assert.equal(itemCount(player, 'oak_planks'), 1);

  await player.giveItem('oak_planks', 1);
  await waitUntil(() => itemCount(player, 'oak_planks') === 2, { signal });
  const retrySince = player.messageBuffer.length;
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('completed: 2 blocks.', { since: retrySince });
  await assertWorld(server, observer, 'oak_planks');
  await clientBlocks(player, 'oak_planks', signal);
  await clientBlocks(observer, 'oak_planks', signal);
  await waitUntil(() => itemCount(player, 'diamond_block') === 2 && itemCount(player, 'oak_planks') === 0, { signal });
  assert.equal(itemCount(observer, 'diamond_block'), 2);
  assert.equal(itemCount(observer, 'oak_planks'), 0);
  player.chat('/builder undo');
  await expect(player).toHaveReceivedMessage('There is no completed operation available to undo.', { since: retrySince });
});

test('cancelled replacement rejects a stale confirmation without consuming or returning materials', async ({ player, server, signal }) => {
  await selectReplacement(player, server, signal);
  player.chat('/builder replace oak_planks diamond_block');
  await expect(player).toHaveReceivedMessage('[▶ Build]');
  player.chat('/builder cancel');
  await expect(player).toHaveReceivedMessage('Preview cancelled.');
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('The plan or clipboard expired.');
  player.chat('/builder undo');
  await expect(player).toHaveReceivedMessage('There is no completed operation available to undo.');
  await assertWorld(server, player, 'oak_planks');
  await clientBlocks(player, 'oak_planks', signal);
  assert.equal(itemCount(player, 'diamond_block'), 2);
  assert.equal(itemCount(player, 'oak_planks'), 0);
});

test('replacement rejects a world change after preview without partial writes or material exchange', async ({ player, server, signal }) => {
  await selectReplacement(player, server, signal);
  player.chat('/builder replace oak_planks diamond_block');
  await expect(player).toHaveReceivedMessage('[▶ Build]');

  // Change the second block so validation must reject the whole two-block plan.
  await commands(server, player, ['minecraft:setblock 1 64 0 birch_planks']);
  await clientBlocks(player, 'oak_planks', signal, 'birch_planks');
  const rejectedSince = player.messageBuffer.length;
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('The plan or clipboard expired.', { since: rejectedSince });
  await assertWorld(server, player, 'oak_planks', 'birch_planks');
  await clientBlocks(player, 'oak_planks', signal, 'birch_planks');
  assert.equal(itemCount(player, 'diamond_block'), 2);
  assert.equal(itemCount(player, 'oak_planks'), 0);
  assert.equal(itemCount(player, 'birch_planks'), 0);
  const undoSince = player.messageBuffer.length;
  player.chat('/builder undo');
  await expect(player).toHaveReceivedMessage('There is no completed operation available to undo.', { since: undoSince });

  const retrySince = player.messageBuffer.length;
  player.chat('/builder replace oak_planks diamond_block');
  await expect(player).toHaveReceivedMessage('[▶ Build]', { since: retrySince });
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('completed: 1 blocks.', { since: retrySince });
  await assertWorld(server, player, 'diamond_block', 'birch_planks');
  await clientBlocks(player, 'diamond_block', signal, 'birch_planks');
  await waitUntil(() => itemCount(player, 'diamond_block') === 1 && itemCount(player, 'oak_planks') === 1, { signal });
  assert.equal(itemCount(player, 'birch_planks'), 0);
});

test('air replacement costs target blocks, creates no source reward and restores air on undo', async ({ player, server, signal }) => {
  await selectReplacement(player, server, signal);
  await commands(server, player, ['minecraft:fill 0 64 0 1 64 0 air']);
  await clientBlocks(player, 'air', signal);
  const matches = await completions(player, '/builder replace воз');
  assert.ok(matches.some(match => match.match === 'воздух'));
  await player.giveItem('stone', 2);
  player.chat('/builder replace air stone');
  await expect(player).toHaveReceivedMessage('[▶ Build]');
  await assertWorld(server, player, 'air');
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('completed: 2 blocks.');
  await assertWorld(server, player, 'stone');
  await clientBlocks(player, 'stone', signal);
  assert.equal(itemCount(player, 'stone'), 0);
  assert.equal(itemCount(player, 'oak_planks'), 0);
  const since = player.messageBuffer.length;
  player.chat('/builder undo');
  await expect(player).toHaveReceivedMessage('[▶ Build]', { since });
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('completed: 2 blocks.', { since });
  await assertWorld(server, player, 'air');
  await clientBlocks(player, 'air', signal);
  await waitUntil(() => itemCount(player, 'stone') === 2, { signal });
});

test('insufficient materials leave the whole replacement untouched; retry commits only once', async ({ player, server, signal }) => {
  await selectReplacement(player, server, signal, 1);
  player.chat('/builder replace oak_planks diamond_block');
  await expect(player).toHaveReceivedMessage('Block replacement 2 blocks');
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('Required items or free inventory space are missing.');
  await assertWorld(server, player, 'oak_planks');
  await clientBlocks(player, 'oak_planks', signal);
  assert.equal(itemCount(player, 'diamond_block'), 1);
  assert.equal(itemCount(player, 'oak_planks'), 0);

  await player.giveItem('diamond_block', 1);
  await waitUntil(() => itemCount(player, 'diamond_block') === 2, { signal });
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('completed: 2 blocks.');
  await waitUntil(() => itemCount(player, 'diamond_block') === 0 && itemCount(player, 'oak_planks') === 2, { signal });
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('The plan or clipboard expired.');
  await assertWorld(server, player, 'diamond_block');
  await clientBlocks(player, 'diamond_block', signal);
  assert.equal(itemCount(player, 'diamond_block'), 0);
  assert.equal(itemCount(player, 'oak_planks'), 2);
});

test('committed replacement updates neighbour redstone physics and undo turns it off; ores stay blocked', async ({ player, server, signal }) => {
  await selectReplacement(player, server, signal);
  await player.giveItem('redstone_block', 2);
  await commands(server, player, ['minecraft:setblock 0 64 -1 redstone_lamp[lit=false]']);
  player.chat('/builder replace oak_planks diamond_ore');
  await expect(player).toHaveReceivedMessage('That material is not supported.');
  await assertWorld(server, player, 'oak_planks');
  player.chat('/builder replace oak_planks redstone_block');
  await expect(player).toHaveReceivedMessage('[▶ Build]');
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('completed: 2 blocks.');
  await assertWorld(server, player, 'redstone_block');
  await waitUntil(() => player.bot.blockAt(player.bot.entity.position.clone().set(0, 64, -1))?.getProperties().lit === true, { signal });
  const lit = `lit-${randomUUID()}`;
  server.execute(`minecraft:execute if block 0 64 -1 redstone_lamp[lit=true] run tellraw ${player.username} {"text":"${lit}"}`);
  await expect(player).toHaveReceivedMessage(lit);
  assert.equal(itemCount(player, 'redstone_block'), 0);
  assert.equal(itemCount(player, 'oak_planks'), 2);
  const since = player.messageBuffer.length;
  player.chat('/builder undo');
  await expect(player).toHaveReceivedMessage('[▶ Build]', { since });
  player.chat('/builder confirm');
  await expect(player).toHaveReceivedMessage('completed: 2 blocks.', { since });
  await assertWorld(server, player, 'oak_planks');
  await waitUntil(() => player.bot.blockAt(player.bot.entity.position.clone().set(0, 64, -1))?.getProperties().lit === false, { signal });
  assert.equal(itemCount(player, 'redstone_block'), 2);
  assert.equal(itemCount(player, 'oak_planks'), 0);
});
