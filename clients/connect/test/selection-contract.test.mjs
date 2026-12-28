import test from 'node:test';
import assert from 'node:assert/strict';
import { parseFriendSelectionInput } from '../../web/src/friend-selection.mjs';

const item = { title: 'Trecho "A" {1.5}', artist: 'Lia', album: '', durationMs: 2000 };
const document = JSON.stringify({ format: 'ouvira-selection', version: 1, name: 'Seleção', items: [item, item] });

test('campos com escapes e números no texto são distintos de chaves e números JSON', () => {
  const result = parseFriendSelectionInput(document);
  assert.equal(result.ok, true);
  assert.deepEqual(result.document.items, [item, item]);
});

test('seleções rejeitam chaves repetidas e números não inteiros na origem', () => {
  for (const invalid of [
    document.replace('"name"', '"nome":"A","name"').replace('"nome"', '"\\u006eame"'),
    document.replace('"title"', '"title":"B","title"'),
    document.replace('2000', '2e3'),
    document.replace('"version":1', '"version":1.0'),
  ]) assert.equal(parseFriendSelectionInput(invalid).ok, false);
});
