import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { expect, test, waitUntil } from '@drownek/plugwright';

test('a private wand layer spends only stock, undoes once, and the wrench reverses without mining', async ({ player, server, signal, createPlayer }) => {
  const marker = `hand-tools-${randomUUID()}`;
  for (const command of [
    'minecraft:fill -4 64 -3 5 64 5 stone',
    'minecraft:fill -4 65 -3 5 69 5 air',
    'minecraft:fill -1 64 -1 1 64 1 oak_planks',
    'minecraft:setblock 2 64 0 oak_log[axis=y]',
    `minecraft:clear ${player.username}`,
    `minecraft:tellraw ${player.username} {"text":"${marker}"}`,
  ]) server.execute(command);
  await expect(player).toHaveReceivedMessage(marker);
  await player.setGameMode('survival');
  await player.teleport(0.5, 65, 2.5);
  const observer = await createPlayer({ username: 'LayerViewer' });
  await observer.teleport(3.5, 65, 3.5);
  const bot = player.bot;
  const pos = (x, y, z) => bot.entity.position.clone().set(x, y, z);
  const wait = (predicate, message) => waitUntil(predicate, { signal, timeout: 10000, message });
  await wait(() => bot.blockAt(pos(0, 64, 0))?.name === 'oak_planks' &&
    observer.bot.blockAt(pos(0, 64, 0))?.name === 'oak_planks', 'fixture chunks');
  await player.makeOp();
  player.chat(`/lp user ${player.username} permission set arcbuild.use true`);
  await expect(player).toHaveReceivedMessage('Set arcbuild.use to true');
  await player.deOp();
  const equip = async name => {
    await player.giveItem(name, 1);
    await bot.equip(bot.inventory.items().find(item => item.name === name), 'hand');
  };
  let sequence = 0;
  const right = location => bot._client.write('block_place', {
    hand: 0, location, direction: 1, cursorX: 0.5, cursorY: 1, cursorZ: 0.5,
    insideBlock: false, worldBorderHit: false, sequence: ++sequence,
  });
  const left = location => bot._client.write('block_dig', { status: 0, location, face: 1, sequence: ++sequence });
  const count = client => Array.from({ length: 9 }, (_, i) =>
    client.blockAt(pos(i % 3 - 1, 65, Math.floor(i / 3) - 1))?.name === 'oak_planks').filter(Boolean).length;
  const stock = () => bot.inventory.items().filter(item => item.name === 'oak_planks').reduce((n, item) => n + item.count, 0);
  const displays = client => Object.values(client.entities).filter(entity => entity.name === 'block_display').length;
  const eye = pos(0.5, 65, 0.5);
  await player.giveItem('oak_planks', 4);
  await equip('blaze_rod');
  await bot.lookAt(eye, false);
  player.chat('/builder buildwand');
  await expect(player).toHaveReceivedMessage("Builder's wand ready.");
  await wait(() => displays(bot) > 4, 'owner has no wand displays');
  await bot.waitForTicks(4);
  assert.equal(displays(observer.bot), 0);
  assert.equal(count(bot), 0);
  assert.equal(stock(), 4);
  right(pos(0, 64, 0));
  await wait(() => count(bot) === 4 && count(observer.bot) === 4 && stock() === 0, 'survival layer and debit');
  await wait(() => displays(bot) === 0, 'depleted layer preview did not clear');
  await bot.waitForTicks(6);
  bot.setControlState('sneak', true);
  await bot.lookAt(pos(0.5, 66, 0.5), false);
  await bot.waitForTicks(3);
  left(pos(0, 65, 0));
  await wait(() => count(bot) === 0 && stock() === 4, 'wand undo did not refund the layer');
  await bot.waitForTicks(6);
  await bot.lookAt(eye, false);
  left(pos(0, 64, 0));
  await bot.waitForTicks(6);
  assert.equal(stock(), 4, 'second undo must not refund twice');
  assert.equal(count(observer.bot), 0);
  bot.setControlState('sneak', false);
  await bot.waitForTicks(6);
  await equip('iron_ingot');
  player.chat('/builder rotate');
  await expect(player).toHaveReceivedMessage('Rotation wrench ready.');
  await wait(() => displays(bot) === 0, 'stale preview on tool switch');
  const log = pos(2, 64, 0);
  const axis = () => bot.blockAt(log)?.getProperties().axis;
  await bot.lookAt(log.offset(0.5, 1, 0.5), false);
  right(log);
  await wait(() => axis() === 'z', 'right click did not rotate the log');
  await bot.waitForTicks(6);
  left(log);
  await wait(() => axis() === 'y', 'left click did not restore the log');
  await bot.waitForTicks(6);
  assert.equal(stock(), 4);

  await player.setGameMode('creative');
  await bot.waitForTicks(4);
  left(log);
  await wait(() => axis() === 'x' && observer.bot.blockAt(log)?.getProperties().axis === 'x',
    'creative left click broke the log instead of rotating it');
  await bot.waitForTicks(6);
  await bot.equip(bot.inventory.items().find(item => item.name === 'blaze_rod'), 'hand');
  await bot.lookAt(eye, false);
  await wait(() => displays(bot) > 4, 'creative preview missing');
  await bot.waitForTicks(4);
  right(pos(0, 64, 0));
  await wait(() => count(observer.bot) === 9, 'creative layer did not fill 3 by 3');
  assert.equal(stock(), 4);
  assert.equal(displays(observer.bot), 0);
});
