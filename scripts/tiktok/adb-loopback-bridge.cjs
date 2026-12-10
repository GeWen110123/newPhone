'use strict';
// Existing Windows portproxy: 192.168.0.27:5555 -> 127.0.0.1:5555.
// Keep the listener local; bridge it to the dedicated TikTok BlueStacks instance.
const net = require('node:net');
const sockets = new Set();
const server = net.createServer(client => {
  const upstream = net.connect({host: '127.0.0.1', port: 5565});
  sockets.add(client); sockets.add(upstream);
  const close = () => { client.destroy(); upstream.destroy(); sockets.delete(client); sockets.delete(upstream); };
  client.on('error', close); upstream.on('error', close);
  client.on('close', close); upstream.on('close', close);
  upstream.setTimeout(10000, () => { if (upstream.connecting) close(); });
  upstream.on('connect', () => upstream.setTimeout(0));
  client.pipe(upstream); upstream.pipe(client);
});
server.on('error', error => { console.error(error.message); process.exitCode = 1; });
server.listen(5555, '127.0.0.1', () => console.log('TikTok ADB bridge: 127.0.0.1:5555 -> 127.0.0.1:5565'));
for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => { for (const socket of sockets) socket.destroy(); server.close(); });
