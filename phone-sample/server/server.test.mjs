import assert from 'node:assert/strict';
import { once } from 'node:events';
import { after, before, test } from 'node:test';
import { createSampleServer } from './server.mjs';

const sent = [];
let answer = () => new Response('{"code":"slow"}', { status: 429, headers: { 'Retry-After': '7' } });
const server = createSampleServer({
  apiKey: 'key', appId: 'app', loginToken: 'login', userId: 'member-1',
  send: async (url, init) => {
    sent.push({ url, ...init });
    return answer(init.method);
  },
});
let base;
before(async () => {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  base = `http://127.0.0.1:${server.address().port}`;
});
after(() => server.close());
const login = { Authorization: 'Bearer login' };

test('로그인하지 않으면 전달하지 않는다', async () => {
  for (const headers of [{}, { Authorization: 'Bearer other' }])
    assert.equal((await fetch(base + '/v2/verification-sessions', { method: 'POST', headers, body: '{}' })).status, 401);
  assert.equal(sent.length, 0);
});

test('앱과 회원은 서버가 정하고 허용한 값만 전달한다', async () => {
  const res = await fetch(base + '/v2/verification-sessions', {
    method: 'POST', headers: login,
    body: JSON.stringify({ phoneNumber: '01000000000', policyId: 'mobile_basic', externalUserId: 'other', appId: 'x', extra: '1' }),
  });
  assert.equal(res.status, 429);
  assert.equal(res.headers.get('retry-after'), '7');
  assert.deepEqual(JSON.parse(sent.at(-1).body), {
    phoneNumber: '01000000000', policyId: 'caller_number', appId: 'app', externalUserId: 'member-1',
  });
  assert.equal(sent.at(-1).headers.Authorization, 'Bearer key');
});

test('정해 둔 경로만 전달한다', async () => {
  const count = sent.length;
  for (const path of ['/v2/calls', '/v2/device-bindings', '/v2/device-bindings/DB_x', '/v2/verification-sessions?x=1'])
    assert.equal((await fetch(base + path, { headers: login })).status, 404, path);
  assert.equal(sent.length, count);
  await fetch(base + '/v2/device-bindings/DB_' + 'a'.repeat(32), { method: 'DELETE', headers: login });
  assert.equal(sent.at(-1).headers['X-Verify-User-Id'], 'member-1');
});

test('등록 결과는 서버가 저장한 세션으로 직접 확인한다', async () => {
  const id = 'VS_' + 'b'.repeat(32);
  const confirm = () => fetch(base + '/me/caller-number/confirm', { method: 'POST', headers: login });
  assert.equal((await confirm()).status, 409);
  let status = 'pending';
  let callerProfileId = null;
  answer = (method) => Response.json(
    method === 'POST' ? { verificationSessionId: id } : { status, callerProfileId });
  await fetch(base + '/v2/verification-sessions', { method: 'POST', headers: login, body: '{}' });
  assert.equal((await confirm()).status, 409);
  status = 'verified';
  assert.equal((await confirm()).status, 409, '본인 확인을 거치지 않은 인증');
  callerProfileId = 'CP_x';
  assert.equal((await confirm()).status, 200);
  assert.ok(sent.at(-1).url.endsWith('/v2/verification-sessions/' + id));
  assert.equal(sent.at(-1).headers['X-Verify-User-Id'], 'member-1');
});
