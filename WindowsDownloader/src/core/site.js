'use strict';

// Short links for these platforms share the same first-party login.
const GROUPS = [
  ['douyin.com', 'iesdouyin.com'], ['bilibili.com', 'b23.tv'], ['youtube.com', 'youtu.be'],
  ['x.com', 'twitter.com'], ['xiaohongshu.com', 'xhslink.com'],
  ['tiktok.com'], ['kuaishou.com', 'gifshow.com'], ['instagram.com'],
  ['facebook.com','fb.watch'], ['vimeo.com'], ['weibo.com','weibo.cn']
];
function within(host, domain) { return host === domain || host.endsWith('.' + domain); }
function siteDomains(host) { return GROUPS.find(group => group.some(domain => within(host, domain))); }
function loginSite(value) {
  let url;
  try { url = new URL(value); } catch { return null; }
  if (url.protocol !== 'https:' || url.port || url.username || url.password || !url.hostname.includes('.')) return null;
  const host=url.hostname, labels=host.split('.');
  if (host.length>253 || labels.some(label=>!/^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(label)) || !/[a-z]/.test(labels.at(-1))) return null;
  if (['weixin.qq.com','ynvan.com','t.co','bit.ly','tinyurl.com','t.cn','local','localhost'].some(domain=>within(host,domain))) return null;
  return siteDomains(host)?.[0] || host;
}
function acceptsCookieDomain(host, domain) {
  const group = siteDomains(host);
  return group ? group.some(site => within(domain, site)) : host === domain;
}
const SITE_NAMES = {
  'bilibili.com':'哔哩哔哩', 'youtube.com':'YouTube', 'x.com':'X', 'douyin.com':'抖音',
  'xiaohongshu.com':'小红书', 'tiktok.com':'TikTok', 'kuaishou.com':'快手', 'instagram.com':'Instagram',
  'facebook.com':'Facebook', 'vimeo.com':'Vimeo', 'weibo.com':'微博'
};
function siteName(site) { return SITE_NAMES[site] || site; }
module.exports = { loginSite, acceptsCookieDomain, siteName };
