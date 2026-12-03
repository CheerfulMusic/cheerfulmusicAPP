import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';

const launcher = fileURLToPath(new URL('./start-main.ps1', import.meta.url));
const frontend = fileURLToPath(new URL('../Qingfeng_AI_Music_VUE/', import.meta.url));
const require = createRequire(new URL('../Qingfeng_AI_Music_VUE/package.json', import.meta.url));
const localApi = 'http://127.0.0.1:8080';

async function generatedConfig(development) {
  // Evaluate only the configuration here-string, without launching Java, SSH, or a database.
  const render = [
    "$ErrorActionPreference = 'Stop'",
    '$ast = [Management.Automation.Language.Parser]::ParseFile($env:QF_TEST_LAUNCHER, [ref]$null, [ref]$null)',
    "$template = $ast.Find({param($n) $n -is [Management.Automation.Language.AssignmentStatementAst] -and $n.Left.Extent.Text -eq '$safeViteConfig'}, $true)",
    '$frontendJson = ConvertTo-Json $env:QF_TEST_FRONTEND -Compress',
    '$developmentFeaturesJson = $env:QF_TEST_DEVELOPMENT',
    "$withdrawalJson = 'null'",
    '& ([scriptblock]::Create($template.Right.Extent.Text))',
  ].join('\n');
  const source = execFileSync('pwsh', ['-NoProfile', '-NonInteractive', '-Command', render], {
    encoding: 'utf8',
    env: { ...process.env, QF_TEST_LAUNCHER: launcher, QF_TEST_FRONTEND: frontend, QF_TEST_DEVELOPMENT: String(development) },
  });
  const module = await import('data:text/javascript;charset=utf-8,' + encodeURIComponent(source));
  return module.default;
}

async function listen(server) {
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  return 'http://127.0.0.1:' + server.address().port;
}

async function close(server) {
  await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
}

test('the daily frontend forwards business and media requests to the local Java service', async t => {
  const script = await readFile(launcher, 'utf8');
  assert.doesNotMatch(script, /production-main\.gateway\.json|prepare-main-gateway\.py/);
  const previous = process.env.VITE_API_PROXY_TARGET;
  process.env.VITE_API_PROXY_TARGET = localApi;
  t.after(() => {
    if (previous === undefined) delete process.env.VITE_API_PROXY_TARGET;
    else process.env.VITE_API_PROXY_TARGET = previous;
  });
  const { createServer: createVite } = await import(pathToFileURL(require.resolve('vite')).href);
  const scratch = await mkdtemp(join(tmpdir(), 'qf-local-proxy-'));
  t.after(() => rm(scratch, { recursive: true, force: true }));
  const echo = createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    res.end(JSON.stringify({ method: req.method, path: req.url, body: Buffer.concat(chunks).toString() }));
  });
  const fakeApi = await listen(echo);
  t.after(() => close(echo));

  for (const development of [false, true]) {
    const config = await generatedConfig(development);
    const proxy = {};
    for (const [key, rule] of Object.entries(config.server.proxy)) {
      const options = typeof rule === 'string' ? { target: rule } : rule;
      assert.equal(options.target, localApi, key);
      proxy[key] = { ...options, target: fakeApi };
    }
    const vite = await createVite({
      configFile: false, envDir: false, root: scratch, logLevel: 'silent',
      optimizeDeps: { noDiscovery: true }, appType: 'custom',
      server: { proxy, middlewareMode: true, watch: null, hmr: false, ws: false },
    });
    const http = createServer(vite.middlewares);
    try {
      const url = await listen(http);
      const share = 'a'.repeat(43);
      for (const [method, path] of [
        ['POST', '/api/app/works'], ['PUT', '/api/app/works/123'], ['DELETE', '/api/app/works/123'],
        ['POST', '/api/public/auth/native/login'], ['GET', '/api/public/hot-songs?limit=2'],
        ['GET', '/api/admin/overview'], ['GET', '/api/app/music-videos/options'],
        ['GET', '/api/songs/' + share + '/audio'], ['GET', '/media/example.mp3'],
        ['GET', '/song/' + share], ['GET', '/s/short-code'],
      ]) {
        const body = method === 'POST' || method === 'PUT' ? '{"title":"proxy-test"}' : undefined;
        const response = await fetch(url + path, { method, body });
        assert.equal(response.status, 200, path);
        assert.deepEqual(await response.json(), { method, path, body: body ?? '' });
      }
    } finally {
      await close(http);
      await vite.close();
    }
  }
});
