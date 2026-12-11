const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const web = path.resolve(process.argv[2] || '../McLightingIDF/web_interface');
if (!fs.existsSync(path.join(web, 'modes.html'))) throw new Error('Provide the firmware web_interface directory');
const type = {'.css':'text/css','.js':'application/javascript','.html':'text/html','.json':'application/json','.lang':'application/json','.svg':'image/svg+xml'};
function serve(port, id, name, protectedPage) {
  http.createServer((request, response) => {
    const url = new URL(request.url, 'http://localhost').pathname;
    const send = (status, mime, body) => {
      response.writeHead(status, {'Content-Type':mime + '; charset=utf-8','Cache-Control':'no-store','Connection':'close'});
      response.end(body);
    };
    if (request.method !== 'GET') return send(405,'text/plain','');
    if (url === '/favicon.ico') { response.writeHead(204); return response.end(); }
    if (url === '/discovery.json') return send(200,'application/json',JSON.stringify({type:'McLighting',name,id,firmware:'McLightingIDF',version:'0.2.0',api_version:1}));
    if (url === '/info.json') return protectedPage ? send(404,'text/plain','') : send(200,'application/json','{"firmware":"McLightingIDF","version":"0.2.0","api_version":1}');
    if (url === '/modes.json') return send(200, 'application/json', JSON.stringify({
      names: ['Solid', 'Blink', 'Colorloop', 'Plasma 2D'],
      dimensions: [1, 1, 1, 2],
    }));
    if (url === '/state.json') return send(200,'application/json','{"mode":0,"speed":50,"brghtns":75,"color":[0,207,232],"state":"ON"}');
    const file = path.resolve(web, '.' + url);
    if (!file.startsWith(path.resolve(web) + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile())
      return send(404,'text/plain','');
    send(200,type[path.extname(file)] || 'application/octet-stream',fs.readFileSync(file));
  }).listen(port,'127.0.0.1');
}
serve(80,'mclighting-ab12cd34ef56','esp_1964',false);
serve(8765,'mclighting-ab12cd34ef57','esp_5820',true);
