const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { requestJson, runCommand } = require('./recovery-http.cjs');

async function server(t, handler) {
  const app = http.createServer(handler);
  await new Promise(resolve => app.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => app.close(resolve)));
  return `http://127.0.0.1:${app.address().port}`;
}
test('a lost write response reports request context and is never retried implicitly', async t => {
  let writes = 0;
  const url = await server(t, (req) => { writes++; req.socket.destroy(); });
  await assert.rejects(requestJson(url + '/complete', { method: 'POST' }), error => {
    assert.equal(error.request.method, 'POST');
    assert.equal(error.request.url, url + '/complete');
    assert.equal(error.code, 'ECONNRESET');
    return true;
  });
  assert.equal(writes, 1);
});
test('requests do not reuse a socket across a restarted service', async t => {
  const sockets = new Set();
  const url = await server(t, (req, res) => { sockets.add(req.socket); res.end('{"status":"UP"}'); });
  for (let n=0;n<2;n++) assert.equal((await requestJson(url + '/actuator/health')).data.status, 'UP');
  assert.equal(sockets.size, 2);
});
test('a stalled response has a finite deadline', async t => {
  const url = await server(t, () => {});
  await assert.rejects(requestJson(url, { timeoutMs: 50 }), { code: 'ETIMEDOUT' });
});
test('redirects are returned without forwarding authorization to a different endpoint', async t => {
  let followed = false;
  const url = await server(t, (req, res) => {
    if(req.url==='/target') followed=true;
    res.writeHead(302, { Location: '/target' }); res.end();
  });
  assert.equal((await requestJson(url, { headers: { Authorization: 'Bearer test-only' } })).status, 302);
  assert.equal(followed, false);
});
test('diagnostic callbacks never include authorization headers', async t => {
  const events=[];
  const url=await server(t, (req,res)=>res.end('{}'));
  await requestJson(url, { headers: { Authorization: 'Bearer test-only-secret' }, onEvent: event=>events.push(event) });
  assert.ok(!JSON.stringify(events).includes('test-only-secret'));
});
test('external or credential-bearing URLs are rejected before making a connection', () => {
  assert.throws(()=>requestJson('https://example.com'), /loopback/);
  assert.throws(()=>requestJson('http://user:password@127.0.0.1'), /loopback/);
});
test('launcher waits asynchronously and rejects timeout or nonzero exit', async t => {
  const directory=fs.mkdtempSync(path.join(os.tmpdir(),'finance-recovery-'));
  const logPath=path.join(directory,'launcher.txt');
  t.after(()=>{ if(fs.existsSync(logPath))fs.unlinkSync(logPath);fs.rmdirSync(directory); });
  let ticked=false;
  setTimeout(()=>ticked=true,10);
  await runCommand(process.execPath, ['-e','setTimeout(()=>process.exit(0),80)'], { logPath });
  assert.equal(ticked,true);
  await assert.rejects(runCommand(process.execPath,['-e','process.exit(3)'],{logPath}),{code:'ELAUNCHER'});
  await assert.rejects(runCommand(process.execPath,['-e','setInterval(()=>{},1000)'],{logPath,timeoutMs:50}),{code:'ETIMEDOUT'});
});
