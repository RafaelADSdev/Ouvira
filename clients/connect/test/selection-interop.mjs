// Called by PcWindowsInteropTest with a small, synthetic selection on stdin.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { once } from 'node:events';
import { parseFriendSelectionInput, serializeFriendSelection } from '../../web/src/friend-selection.mjs';

let input = '';
for await (const chunk of process.stdin) input += chunk;
const android = parseFriendSelectionInput(Buffer.from(input.trim(), 'base64'));
assert.equal(android.ok, true);
const { name, items } = android.document;
const web = serializeFriendSelection({ name, items }, { confirmed: true });
assert.equal(web.ok, true);

const runner = spawn(process.argv[2], ['--pc-interop'], { windowsHide: true, timeout: 20000 });
const finished = once(runner, 'close');
const lines = createInterface({ input: runner.stdout })[Symbol.asyncIterator]();
try {
  // The server's first line contains pairing information. Keep it out of the logs.
  assert.equal((await lines.next()).done, false);
  runner.stdin.end(Buffer.from(web.json).toString('base64') + '\n');
  const returned = await lines.next();
  assert.equal(returned.done, false);
  const windows = parseFriendSelectionInput(Buffer.from(returned.value, 'base64'));
  assert.equal(windows.ok, true);
  assert.deepEqual(windows.document, android.document);
  assert.equal((await finished)[0], 0);
  process.stdout.write(returned.value);
} finally {
  if (runner.exitCode === null) runner.kill();
}
