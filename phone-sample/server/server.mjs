// 고객사 서버 예제. 앱의 로그인을 확인한 뒤 한국AI통신 API로 요청을 전달합니다.
// API 키는 이 서버에만 둡니다. 전화번호, 토큰, 서명은 로그에 남기지 않습니다.
import { createHash, timingSafeEqual } from 'node:crypto';
import { createServer } from 'node:http';
import { pathToFileURL } from 'node:url';

const ROUTES = [
  ['POST', /^\/v2\/verification-sessions$/, ['phoneNumber', 'platform', 'keyFingerprint', 'idempotencyKey']],
  ['GET', /^\/v2\/verification-sessions\/VS_[a-f0-9]{32}$/],
  ['DELETE', /^\/v2\/verification-sessions\/VS_[a-f0-9]{32}$/],
  ['GET', /^\/v2\/device-bindings\/DB_[a-f0-9]{32}$/],
  ['DELETE', /^\/v2\/device-bindings\/DB_[a-f0-9]{32}$/],
];
const hash = (value) => createHash('sha256').update(value).digest();

export function createSampleServer({ apiKey, appId, loginToken, userId, api = 'https://api.koreaaitel.com', send = fetch }) {
  // 실제 서버에서는 로그인 토큰으로 회원을 찾습니다. 앱이 보낸 회원 ID를 쓰지 마세요.
  const signedInUser = (header) =>
    timingSafeEqual(hash(header ?? ''), hash('Bearer ' + loginToken)) ? userId : null;

  // 회원별 등록 정보. 실제 서버에서는 회원 데이터베이스에 저장합니다.
  const members = new Map();
  const call = (method, path, user, body) =>
    send(api + path, {
      method,
      body,
      redirect: 'error',
      signal: AbortSignal.timeout(12_000),
      headers: {
        Authorization: 'Bearer ' + apiKey,
        'Content-Type': 'application/json',
        ...(body ? {} : { 'X-Verify-App-Id': appId, 'X-Verify-User-Id': user }),
      },
    });

  return createServer(async (req, res) => {
    const reply = (status, body, headers = {}) => {
      res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', ...headers });
      res.end(typeof body === 'string' ? body : JSON.stringify(body));
    };
    try {
      const user = signedInUser(req.headers.authorization);
      if (!user) return reply(401, { code: 'unauthorized' });
      // 앱이 등록을 마치면 부르는 고객사 API. 앱이 보낸 결과를 믿지 않고 직접 조회합니다.
      if (req.method === 'POST' && req.url === '/me/caller-number/confirm') {
        const id = members.get(user)?.verificationSessionId;
        if (!id) return reply(409, { code: 'not_registered' });
        const found = await call('GET', '/v2/verification-sessions/' + id, user);
        const result = found.ok ? await found.json() : {};
        console.log('confirm', found.status, result.status ?? '');
        // callerProfileId 는 010 본인 확인을 마친 등록에만 있다.
        if (result.status !== 'verified' || !result.callerProfileId) return reply(409, { code: 'not_registered' });
        members.set(user, { verificationSessionId: id, callerProfileId: result.callerProfileId });
        return reply(200, { registered: true });
      }
      const route = ROUTES.find(([method, path]) => method === req.method && path.test(req.url));
      if (!route) return reply(404, { code: 'not_found' });

      let body;
      if (route[2]) {
        let raw = '';
        for await (const chunk of req) {
          raw += chunk;
          if (raw.length > 4096) return reply(413, { code: 'too_large' });
        }
        let input;
        try { input = JSON.parse(raw); } catch { return reply(400, { code: 'invalid_input' }); }
        const allowed = route[2].filter((key) => typeof input?.[key] === 'string').map((key) => [key, input[key]]);
        body = JSON.stringify({
          ...Object.fromEntries(allowed), policyId: 'caller_number', appId, externalUserId: user,
        });
      }
      const upstream = await call(req.method, req.url, user, body);
      const text = await upstream.text();
      if (body && upstream.ok)
        members.set(user, { ...members.get(user), verificationSessionId: JSON.parse(text).verificationSessionId });
      const retry = upstream.headers.get('retry-after');
      reply(upstream.status, text, retry ? { 'Retry-After': retry } : {});
      console.log(req.method, req.url.split('/')[2], upstream.status);
    } catch (error) {
      console.error('요청 실패', error?.name);
      if (!res.headersSent) reply(502, { code: 'upstream_unavailable' });
    }
  });
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  const need = (name) => process.env[name] || (console.error(name + ' 값이 필요합니다.'), process.exit(1));
  const port = Number(process.env.PORT ?? 8787);
  createSampleServer({
    apiKey: need('KAT_API_KEY'),
    appId: need('KAT_APP_ID'),
    loginToken: need('SAMPLE_LOGIN_TOKEN'),
    userId: need('SAMPLE_USER_ID'),
  }).listen(port, '127.0.0.1', () => console.log(`http://127.0.0.1:${port}`));
}
