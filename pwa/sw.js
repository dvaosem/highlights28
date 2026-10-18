const VER='__VER__';
const CORE='h28-core-'+VER, FF='h28-ff';
const SHELL=['./','index.html','web.js','manifest.webmanifest','icon-180.png','icon-192.png','icon-512.png','ff/ffmpeg.js','ff/814.ffmpeg.js'];
self.addEventListener('install',e=>{e.waitUntil(caches.open(CORE).then(c=>c.addAll(SHELL)).then(()=>self.skipWaiting()))});
self.addEventListener('activate',e=>{e.waitUntil(caches.keys().then(ks=>Promise.all(ks.filter(k=>k.startsWith('h28-core-')&&k!==CORE).map(k=>caches.delete(k)))).then(()=>self.clients.claim()))});
self.addEventListener('fetch',e=>{
  const r=e.request;if(r.method!=='GET')return;
  const u=new URL(r.url);if(u.origin!==location.origin)return;
  if(/ffmpeg-core\.(js|wasm)$/.test(u.pathname)){ // veľké súbory: cache-first, doťahujú sa pri prvom exporte
    e.respondWith(caches.open(FF).then(async c=>{const m=await c.match(r);if(m)return m;const n=await fetch(r);if(n.ok)c.put(r,n.clone());return n}));
    return;
  }
  // zvyšok: najprv sieť (aby prišli aktualizácie), potom cache
  e.respondWith(fetch(r).then(n=>{if(n.ok)caches.open(CORE).then(c=>c.put(r,n.clone()));return n}).catch(()=>caches.match(r,{ignoreSearch:true})));
});
