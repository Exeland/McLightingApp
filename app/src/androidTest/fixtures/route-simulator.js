const http = require('node:http');

function serve(port, id, name) {
  const page = `<!doctype html><meta name="viewport" content="width=device-width">
<h1>${name}</h1>
<p id="status">POST pending</p><p id="result">File pending</p>
<script>
fetch('/mock-ota', {method:'POST', body:'ota-transport-test'}).then(async response => {
  document.getElementById('status').textContent = await response.text();
});
fetch('/mock-upload', {method:'POST', body:new Blob(['upload-transport-test'])}).then(async response => {
  document.getElementById('result').textContent = await response.text();
});
</script>`;

  http.createServer((request, response) => {
    const path = new URL(request.url, 'http://localhost').pathname;
    const send = (status, type, body) => {
      response.writeHead(status, {'Content-Type': type, 'Connection': 'close'});
      response.end(body);
    };
    if (path === '/discovery.json') {
      return send(200, 'application/json', JSON.stringify({
        type: 'McLighting', name, id, firmware: 'McLightingIDF', version: '0.2.0', api_version: 1
      }));
    }
    if (path === '/info.json') return send(200, 'application/json', '{"firmware":"McLightingIDF"}');
    if (path === '/index.html') return send(200, 'text/html', page);

    const probes = {
      '/mock-ota': ['ota-transport-test', 'POST body verified'],
      '/mock-upload': ['upload-transport-test', 'File body verified']
    };
    const probe = Object.hasOwn(probes, path) && probes[path];
    if (!probe) return send(404, 'text/plain', '');
    if (request.method !== 'POST') return send(405, 'text/plain', 'Wrong method');
    let body = '';
    request.setEncoding('utf8');
    request.on('data', chunk => {
      body += chunk;
      if (body.length > 1024) request.destroy();
    });
    request.on('end', () => {
      if (body !== probe[0]) return send(400, 'text/plain', 'Wrong body');
      send(200, 'text/plain', probe[1]);
    });
  }).listen(port, '127.0.0.1');
}

serve(80, 'mclighting-ab12cd34ef56', 'Route simulator');
serve(8765, 'mclighting-ab12cd34ef57', 'Other route simulator');
