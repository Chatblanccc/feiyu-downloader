'use strict';

function wechatSite(value) {
  let url;
  try { url = new URL(value); } catch { return null; }
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.port) return null;
  if (url.hostname === 'mp.weixin.qq.com' && /^\/s(?:\/|$)/.test(url.pathname)) return '微信公众号';
  if ((url.hostname === 'weixin.qq.com' && url.pathname.startsWith('/sph/')) ||
      (url.hostname === 'channels.weixin.qq.com' && url.pathname.startsWith('/finder-preview/pages/'))) return '微信视频号';
  return null;
}

function channelsEndpoint(value) {
  if (wechatSite(value) !== '微信视频号') return null;
  const url = new URL(value);
  if (url.hostname !== 'weixin.qq.com' || !/^\/sph\/[A-Za-z0-9_-]{1,128}$/.test(url.pathname)) return null;
  const endpoint = new URL('https://ynvan.com/api/parse');
  endpoint.searchParams.set('url', 'https://weixin.qq.com' + url.pathname);
  return endpoint.href;
}

module.exports = { wechatSite, channelsEndpoint };
