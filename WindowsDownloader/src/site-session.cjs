'use strict';
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { wechatSite, channelsEndpoint } = require('./wechat.cjs');
const { randomUUID, createHash } = require('node:crypto');
const { DownloadError, parseShareLinks, hasXAccountCookie } = require('./core/protocol');
const { readDouyinPage, douyinInfo, supportsDouyinURL, douyinVideoID } = require('./douyin.cjs');

const { loginSite, acceptsCookieDomain } = require('./core/site');
function browserUserAgent(value) {
  // Electron adds the app name, which can be Chinese. HTTP libraries used by
  // yt-dlp encode headers as Latin-1, so forward only the browser's ASCII UA.
  return String(value).replace(/\s(?:Electron|feiyu-downloader|飞羽下载(?:\s*Windows)?)\/\S+/gi, '').replace(/[^\x20-\x7e]/g, '');
}
function siteURL(text) {
  const value = parseShareLinks(text)[0];
  if (!value) throw new DownloadError('noURL');
  return new URL(value);
}
function cookieFileContent(cookies, sourceURL, now = Date.now() / 1000) {
  const host = siteURL(sourceURL).hostname.toLowerCase();
  const rows = ['# Netscape HTTP Cookie File'];
  for (const cookie of cookies) {
    const domain = String(cookie.domain || ''), bare = domain.replace(/^\./, '').toLowerCase();
    if (!bare || /[\s\/#:]/.test(bare)) continue;
    if (!acceptsCookieDomain(host, bare)) continue;
    if (Number.isFinite(cookie.expirationDate) && cookie.expirationDate <= now) continue;
    const fields = [domain, domain.startsWith('.') && !cookie.hostOnly ? 'TRUE' : 'FALSE', cookie.path || '/', cookie.secure ? 'TRUE' : 'FALSE', cookie.session || !Number.isFinite(cookie.expirationDate) ? '0' : String(Math.floor(cookie.expirationDate)), cookie.name, cookie.value];
    if (fields.some(field => typeof field !== 'string' || /[\r\n\t\0]/.test(field))) continue;
    if (cookie.httpOnly) fields[0] = '#HttpOnly_' + fields[0];
    rows.push(fields.join('\t'));
  }
  if (loginSite(sourceURL)==='x.com' && !hasXAccountCookie(rows)) throw new DownloadError('xGuestCookies');
  if (rows.length === 1) throw new DownloadError('missingSiteSession');
  const content = rows.join('\n') + '\n';
  if (Buffer.byteLength(content) > 16 * 1024 * 1024) throw new DownloadError('invalidCookieFile');
  return content;
}

function createSiteSession({ BrowserWindow, WebContentsView, ipcMain, session, parent, wechatScriptPath, onBusyChange = () => {} }) {
  const userAgent = browserUserAgent((session.defaultSession || session.fromPartition('persist:feiyu-websites')).getUserAgent());
  const stores = new Map();
  function siteStore(value, profile = '') {
    const site = loginSite(value);
    if (!site) throw new DownloadError('invalidAuthentication');
    const key = site + ':' + profile;
    if (!stores.has(key)) {
      const suffix = createHash('sha256').update(key).digest('hex');
      const store = session.fromPartition('persist:feiyu-site-' + suffix);
      store.setPermissionRequestHandler((_contents, _permission, callback) => callback(false));
      store.setPermissionCheckHandler(() => false);
      store.on('will-download', event => event.preventDefault());
      store.setUserAgent(userAgent);
      stores.set(key, store);
    }
    return stores.get(key);
  }
  async function clear(value, profile) {
    const store = siteStore(value, profile);
    await store.clearStorageData();
    await store.clearCache();
    stores.delete(loginSite(value) + ':' + (profile || ''));
  }
  let websiteWindow;
  const extractionWindows = new Set();
  function navigationAllowed(value) {
    try { const url = new URL(value); return ['https:', 'http:'].includes(url.protocol) && !url.username && !url.password; }
    catch { return false; }
  }
  async function open(text, {signal} = {}) {
    if (signal?.aborted) return false;
    if (websiteWindow && !websiteWindow.isDestroyed()) {
      websiteWindow.focus();
      throw new Error('请先完成或关闭当前网站的登录窗口。');
    }
    const url = siteURL(text).href, site = loginSite(url), profile=randomUUID(), store = siteStore(url,profile);
    const win = new BrowserWindow({ width:1050, height:780, minWidth:700, minHeight:450,
      title:'登录 ' + site, parent:parent(), show:false,
      webPreferences:{preload:path.join(__dirname,'login-preload.cjs'),contextIsolation:true,nodeIntegration:false,sandbox:true} });
    websiteWindow=win; onBusyChange(); win.removeMenu();
    const view = new WebContentsView({webPreferences:{session:store,contextIsolation:true,nodeIntegration:false,sandbox:true,webSecurity:true,devTools:false}});
    win.contentView.addChildView(view);
    const resize = () => {
      const [width, height] = win.getContentSize();
      view.setBounds({x:0,y:64,width,height:Math.max(0,height-64)});
    };
    resize(); win.on('resize',resize);
    const page = view.webContents;
    const allowed = value => {
      if (!navigationAllowed(value)) return false;
      const next=new URL(value);
      return loginSite(value)===site || (site==='youtube.com' && next.origin==='https://accounts.google.com');
    };
    for (const event of ['will-navigate','will-redirect']) page.on(event,(e,value)=>{ if(!allowed(value)) e.preventDefault(); });
    page.on('will-attach-webview',e=>e.preventDefault());
    page.setWindowOpenHandler(({url:next})=>{
      if(allowed(next)) void page.loadURL(next).catch(()=>{});
      return {action:'deny'};
    });
    const hasXLogin=async () => {
      const cookies=await store.cookies.get({url:'https://api.x.com/1.1/',name:'auth_token'});
      return cookies.some(cookie=>!!cookie.value);
    };
    const canApprove=async () => loginSite(page.getURL())===site && (site!=='x.com' || await hasXLogin().catch(()=>false));
    let locationVersion=0;
    const showLocation = async () => {
      if(win.isDestroyed()) return;
      const version=++locationVersion, here=page.getURL(), canFinish=await canApprove();
      if(win.isDestroyed() || version!==locationVersion || page.getURL()!==here) return;
      let host='';
      try { host=new URL(here).host; } catch {}
      if (site==='x.com' && !canFinish && host) host+=' · 请先完成 X 账号登录';
      win.webContents.send('feiyu-login:location',{host,canFinish});
    };
    page.on('did-navigate',showLocation); page.on('did-navigate-in-page',showLocation);
    const changed=(_event,cookie)=>{ if(cookie.name==='auth_token') void showLocation(); };
    if(site==='x.com') store.cookies.on('changed',changed);
    let approved=false;
    const decide=async (event,finish)=>{
      if(event.sender!==win.webContents || event.senderFrame!==win.webContents.mainFrame) return;
      if(finish===true && (!(await canApprove()) || win.isDestroyed() || loginSite(page.getURL())!==site)) return;
      approved=finish===true;
      win.close();
    };
    ipcMain.on('feiyu-login:decision',decide);
    const abort=()=>{if(!win.isDestroyed()) win.destroy();};
    const result=new Promise(resolve=>win.once('closed',()=>{
      signal?.removeEventListener('abort',abort);
      ipcMain.removeListener('feiyu-login:decision',decide);
      if(site==='x.com') store.cookies.removeListener('changed',changed);
      if(!page.isDestroyed()) page.close();
      websiteWindow=null; onBusyChange();
      if (!approved) void clear(url,profile).catch(()=>{});
      resolve(approved ? {type:'session',profile} : false);
    }));
    signal?.addEventListener('abort',abort,{once:true});
    try {
      await win.loadFile(path.join(__dirname,'../renderer/login.html'),{query:{site}});
      if(!win.isDestroyed()){
        win.show();
        const loginURL=site==='x.com' ? 'https://x.com/i/flow/login' : url;
        void page.loadURL(loginURL).catch(error=>{
          if(error.code!=='ERR_ABORTED' && !win.isDestroyed()) win.webContents.send('feiyu-login:location',{host:'网站暂时无法打开，请检查网络。',canFinish:false});
        });
      }
    } catch(error) { if(!win.isDestroyed()) win.destroy(); if(!signal?.aborted) throw error; }
    return result;
  }
  async function prepare(sourceURL,profile) {
    // Export only the requested site's cookies from our own session. Never touch Chrome/Edge databases.
    const content = cookieFileContent(await siteStore(sourceURL,profile).cookies.get({}), sourceURL);
    const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'FeiyuSiteCookies-'));
    const filename = path.join(directory, 'cookies.txt');
    try { await fs.writeFile(filename, content, { mode: 0o600 }); }
    catch (error) { await fs.rm(directory, { recursive: true, force: true }); throw error; }
    return { args: ['--no-cookies-from-browser', '--cookies', filename, '--user-agent', userAgent], cleanup: () => fs.rm(directory, { recursive: true, force: true }) };
  }
  async function metadata(sourceURL, { signal, anonymous = false, profile } = {}) {
    const url = siteURL(sourceURL);
    const wechat = wechatSite(url.href);
    const online = channelsEndpoint(url.href);
    if (online) anonymous = true;
    if (!wechat && !supportsDouyinURL(url.href)) return null;
    if (signal?.aborted) throw new DownloadError('cancelled');
    // No persist: prefix: each anonymous request starts with an empty in-memory
    // session, independent of both personal browsers and our optional login window.
    const pageSession = anonymous ? session.fromPartition('feiyu-anonymous-' + randomUUID(), { cache: false }) : siteStore(sourceURL,profile);
    if (anonymous) {
      pageSession.setPermissionRequestHandler((_contents, _permission, callback) => callback(false));
      pageSession.setPermissionCheckHandler(() => false);
      pageSession.setUserAgent(userAgent);
      pageSession.on('will-download', event => event.preventDefault());
    }
    let browser;
    try { browser = new BrowserWindow({ show: false, webPreferences: { session: pageSession, sandbox: true, contextIsolation: true, nodeIntegration: false, webSecurity: true, devTools: false } }); }
    catch (error) { if (anonymous) await Promise.allSettled([pageSession.clearStorageData(), pageSession.clearCache()]); throw error; }
    extractionWindows.add(browser); onBusyChange(); browser.webContents.setAudioMuted(true);
    browser.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
    let targetID = douyinVideoID(url.href);
    for (const eventName of ['will-navigate', 'will-redirect']) browser.webContents.on(eventName, (event, value) => {
      if (wechat) {
        if (online && value === online) return;
        const next = new URL(value);
        const verification = wechat === '微信公众号' && next.hostname === 'mp.weixin.qq.com' && next.pathname.startsWith('/mp/');
        if (!navigationAllowed(value) || next.protocol !== 'https:' || (wechatSite(value) !== wechat && !verification)) event.preventDefault();
        return;
      }
      if (!navigationAllowed(value) || loginSite(value)!=='douyin.com' || (targetID && douyinVideoID(value) && douyinVideoID(value)!==targetID)) event.preventDefault();
    });
    let timer, abort;
    const guard = new Promise((_resolve, reject) => {
      timer = setTimeout(() => reject(new DownloadError(anonymous ? 'anonymousExtractionUnavailable' : 'timedOut')), 35000);
      abort = () => reject(new DownloadError('cancelled'));
      signal?.addEventListener('abort', abort, { once: true });
      if (signal?.aborted) abort();
    });
    const read = async () => {
      const initialURL = !wechat && targetID ? 'https://www.douyin.com/video/' + targetID : url.href;
      let requestedOnline = false;
      const loadOnline = async () => {
        requestedOnline = true;
        await browser.loadURL(online).catch(() => { throw new DownloadError('wechat', '视频号在线解析暂时不可用，请稍后重试。'); });
      };
      await browser.loadURL(initialURL).catch(async error => {
        if (online) await loadOnline();
        else if (error.code !== 'ERR_ABORTED') throw new DownloadError(anonymous ? 'anonymousExtractionUnavailable' : 'processFailed','视频网站暂时无法打开，请检查网络后重试。');
      });
      if (wechat) {
        const script = await fs.readFile(wechatScriptPath, 'utf8');
        const started = Date.now();
        while (!browser.isDestroyed() && !signal?.aborted) {
          if (!requestedOnline && online && Date.now() - started > 7000) await loadOnline();
          const raw = requestedOnline
            ? await browser.webContents.executeJavaScriptInIsolatedWorld(999, [{ code: script }])
            : await browser.webContents.executeJavaScript(script);
          if (typeof raw === 'string' && raw.length < 256000) {
            const info = JSON.parse(raw);
            if (info.coverOnly && online && !requestedOnline) { await loadOnline(); continue; }
            if (info.message) throw new DownloadError('wechat', String(info.message).slice(0, 200));
            if (!Array.isArray(info.formats) || !info.formats.length) throw new DownloadError('invalidMetadata');
            info.webpage_url = url.href;
            return info;
          }
          await new Promise(resolve => setTimeout(resolve, 400));
        }
        throw new DownloadError('cancelled');
      }
      if (!targetID) {
        const landedURL = browser.webContents.getURL();
        if (!supportsDouyinURL(landedURL)) throw new DownloadError('invalidMetadata');
        targetID = douyinVideoID(landedURL);
      }
      if (!targetID) throw new DownloadError('invalidMetadata');
      while (!browser.isDestroyed() && !signal?.aborted) {
        const value = await browser.webContents.executeJavaScript('(' + readDouyinPage.toString() + ')()');
        if (value && value.length <= 1024 * 1024) {
          const info = douyinInfo(value, userAgent), expected = targetID;
          if (expected && expected !== info.id) throw new DownloadError('invalidMetadata');
          return info;
        }
        await new Promise(resolve => setTimeout(resolve, 300));
      }
      throw new DownloadError('cancelled');
    };
    try { return await Promise.race([read(), guard]); }
    finally {
      clearTimeout(timer); signal?.removeEventListener('abort', abort); extractionWindows.delete(browser); onBusyChange(); if (!browser.isDestroyed()) browser.destroy();
      if (anonymous) await Promise.allSettled([pageSession.clearStorageData(), pageSession.clearCache()]);
    }
  }
  function close() { if (websiteWindow && !websiteWindow.isDestroyed()) websiteWindow.destroy(); for (const browser of extractionWindows) if (!browser.isDestroyed()) browser.destroy(); }
  const isBusy = () => !!((websiteWindow && !websiteWindow.isDestroyed()) || extractionWindows.size);
  return { open, prepare, metadata, clear, isBusy, anonymousMetadata: (sourceURL, options) => metadata(sourceURL, { ...options, anonymous: true }), close };
}
module.exports = { createSiteSession, cookieFileContent, siteURL, browserUserAgent };
