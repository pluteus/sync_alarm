// 同期アラーム Service Worker
// アプリ本体（シェル）とVRM表示ライブラリ・モデル等をキャッシュし、オフラインでも表示できるようにする。
// Firebaseとの通信は常にネットワークを使う。
const CACHE = "sync-alarm-v69";
const LIB_CACHE = "sync-alarm-lib-v1";     // three.js / three-vrm 等のCDNライブラリ
const ASSET_CACHE = "sync-alarm-assets-v1"; // モデル・モーション・一覧テキスト
const KEEP = [CACHE, LIB_CACHE, ASSET_CACHE, "sync-alarm-bgm-v1", "sync-alarm-vrm-v1"];
const SHELL = ["./", "./index.html", "./about.html", "./manifest.json", "./icon-192.png", "./icon-512.png"];
const LIBS = [
  "https://cdn.jsdelivr.net/npm/three@0.180.0/build/three.module.js",
  "https://cdn.jsdelivr.net/npm/three@0.180.0/examples/jsm/loaders/GLTFLoader.js",
  "https://cdn.jsdelivr.net/npm/three@0.180.0/examples/jsm/utils/BufferGeometryUtils.js",
  "https://cdn.jsdelivr.net/npm/@pixiv/three-vrm@3/lib/three-vrm.module.min.js",
  "https://cdn.jsdelivr.net/npm/@pixiv/three-vrm-animation@3/lib/three-vrm-animation.module.js"
];

self.addEventListener("install", (e) => {
  e.waitUntil(
    Promise.all([
      caches.open(CACHE).then((c) => c.addAll(SHELL)),
      // ライブラリは事前にキャッシュ（失敗しても本体のインストールは続ける）
      caches.open(LIB_CACHE).then((c) => Promise.allSettled(LIBS.map((u) => c.add(u))))
    ]).then(() => self.skipWaiting())
  );
});
self.addEventListener("activate", (e) => {
  e.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => !KEEP.includes(k)).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});
self.addEventListener("fetch", (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== "GET") return;
  // CDNライブラリ：キャッシュ優先（オフライン表示の要）
  if (url.hostname === "cdn.jsdelivr.net") {
    e.respondWith(
      caches.open(LIB_CACHE).then(async (c) => {
        const hit = await c.match(e.request);
        if (hit) return hit;
        const res = await fetch(e.request);
        if (res.ok) c.put(e.request, res.clone());
        return res;
      })
    );
    return;
  }
  // モデル・モーション等の素材：一覧はネットワーク優先、実ファイルはキャッシュ優先
  if (url.hostname === "pluteus.github.io" && url.pathname.startsWith("/man_in_the_mirror/")) {
    const isList = /\/(vrm|vrma|bgm)\.txt$/.test(url.pathname);
    e.respondWith(
      caches.open(ASSET_CACHE).then(async (c) => {
        if (isList) {
          try {
            const res = await fetch(e.request);
            if (res.ok) c.put(e.request, res.clone());
            return res;
          } catch (_) {
            const hit = await c.match(e.request);
            if (hit) return hit;
            throw _;
          }
        }
        const hit = await c.match(e.request);
        if (hit) return hit;
        const res = await fetch(e.request);
        if (res.ok) c.put(e.request, res.clone());
        return res;
      })
    );
    return;
  }
  // Firebase / Google の通信はキャッシュしない
  if (url.origin !== self.location.origin) return;
  if (e.request.mode === "navigate") {
    e.respondWith(
      fetch(e.request).then((res) => {
        const copy = res.clone();
        caches.open(CACHE).then((c) => c.put(e.request, copy));
        return res;
      }).catch(() => caches.match(e.request).then((hit) => hit || caches.match("./index.html")))
    );
    return;
  }
  e.respondWith(caches.match(e.request).then((hit) => hit || fetch(e.request)));
});
