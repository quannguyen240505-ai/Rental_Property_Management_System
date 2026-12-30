// Loopback-only QA transport. Never retries a business write implicitly.
const http = require('node:http');
const { spawn } = require('node:child_process');
const fs = require('node:fs');

function loopbackUrl(value) {
  const url = new URL(value);
  if (url.protocol !== 'http:' || !['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)
      || url.username || url.password) throw new Error('Recovery QA requires a loopback HTTP URL without credentials');
  return url;
}

function requestJson(urlValue, { method = 'GET', headers = {}, body, timeoutMs = 10000, onEvent = () => {} } = {}) {
  const url = loopbackUrl(urlValue);
  const started = Date.now();
  // A fresh connection also avoids a stale keep-alive socket after killing a service.
  return new Promise((resolve, reject) => {
    const context = { method, url: url.href };
    onEvent({ event: 'request-start', ...context });
    let settled = false;
    const fail = error => {
      if (settled) return;
      settled = true;
      error.request = { ...context, elapsedMs: Date.now() - started };
      onEvent({ event: 'request-error', ...error.request, code: error.code, message: error.message });
      reject(error);
    };
    const request = http.request(url, { method, headers: { ...headers, Connection: 'close' }, agent: false }, response => {
      const chunks = [];
      response.on('data', chunk => chunks.push(chunk));
      response.on('error', fail);
      response.on('aborted', () => fail(Object.assign(new Error('Response aborted'), { code: 'ECONNRESET' })));
      response.on('end', () => {
        if (settled) return;
        const text = Buffer.concat(chunks).toString('utf8');
        let data;
        try { data = text ? JSON.parse(text) : null; }
        catch { data = text; }
        settled = true;
        onEvent({ event: 'request-end', ...context, status: response.statusCode, elapsedMs: Date.now() - started });
        resolve({ status: response.statusCode, headers: response.headers, data, text });
      });
    });
    const deadline = setTimeout(() => request.destroy(Object.assign(new Error('HTTP request deadline exceeded'), { code: 'ETIMEDOUT' })), timeoutMs);
    request.once('close', () => clearTimeout(deadline));
    request.on('error', fail);
    if (body !== undefined) request.write(body);
    request.end();
  });
}

function runCommand(file, args, { timeoutMs = 90000, logPath, env = process.env } = {}) {
  if (!logPath) throw new Error('A separate command log is required');
  // File-backed output avoids inherited pipe handles keeping spawnSync open on Windows.
  const log = fs.openSync(logPath, 'a');
  return new Promise((resolve, reject) => {
    let child;
    try { child = spawn(file, args, { env, windowsHide: true, stdio: ['ignore', log, log] }); }
    catch (error) { fs.closeSync(log); reject(error); return; }
    fs.closeSync(log);
    const deadline = setTimeout(() => {
      child.kill();
      finish(Object.assign(new Error('Restart launcher deadline exceeded'), { code: 'ETIMEDOUT' }));
    }, timeoutMs);
    let settled = false;
    function finish(error, result) {
      if (settled) return;
      settled = true;
      clearTimeout(deadline);
      if (error) reject(error); else resolve(result);
    }
    child.once('error', error => finish(error));
    child.once('exit', (code, signal) => {
      if (code !== 0) finish(Object.assign(new Error(`Restart launcher exited with code ${code}, signal ${signal}`), { code: 'ELAUNCHER' }));
      else finish(null, { code, pid: child.pid });
    });
  });
}

module.exports = { requestJson, runCommand };
