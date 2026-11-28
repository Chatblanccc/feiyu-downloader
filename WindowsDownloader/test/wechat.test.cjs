'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const { wechatSite } = require('../src/wechat.cjs');
const script = fs.readFileSync(path.resolve(__dirname, '../../Shared/wechat-media.js'), 'utf8');
const article = 'https://mp.weixin.qq.com/s/test';
const channels = 'https://channels.weixin.qq.com/finder-preview/pages/sph?id=shared';

function scan(url, {entries = [], elements = {}} = {}) {
  const query = selector => selector.split(/,\s*/).map(key => elements[key]).find(Boolean);
  const raw = vm.runInNewContext(script, {location: new URL(url), window: {__videoPageInfos: entries},
    document: {readyState: 'complete', title: '测试文章', querySelector: query,
      querySelectorAll: selector => query(selector) ? [query(selector)] : []},
    navigator: {userAgent: 'Fixture'}, URL, URLSearchParams});
  return JSON.parse(raw);
}

test('微信分享只识别官方文章、短链和播放器地址', () => {
  assert.equal(wechatSite(article), '微信公众号');
  assert.equal(wechatSite('https://mp.weixin.qq.com/s?__biz=test&mid=9'), '微信公众号');
  assert.equal(wechatSite('https://weixin.qq.com/sph/shared'), '微信视频号');
  assert.equal(wechatSite(channels), '微信视频号');
  for (const url of ['https://mp.weixin.qq.com.example/s/post','https://name@mp.weixin.qq.com/s/post','https://weixin.qq.com/foo']) {
    assert.equal(wechatSite(url), null);
  }
});
test('公众号多个视频只返回第一段可用视频及其画质，保留完整媒体参数', () => {
  const url = 'http://mpvideo.qpic.cn/a.mp4?key=abc%2F123&segment=2';
  const first = {video_id:'wxv_test',mp_video_trans_info:[{url,width:1280,height:720,duration_ms:1500},
    {url}, {url:'https://mpvideo.qpic.cn/b.mp4',height:480}, {url:'https://unrelated.example/x'}]};
  const info = scan(article,{entries:[{...first,is_mp_video_forbid:1},first,{...first,video_id:'wxv_other'}]});
  assert.equal(info.id,'wxv_test'); assert.equal(info.duration,1.5);
  assert.deepEqual(info.formats.map(f=>f.height),[720,480]);
  assert.equal(info.formats[0].url,url.replace('http:', 'https:'));
});
test('图片、微信内观看提示和验证页不会产生视频任务结果', () => {
  const prompt = {textContent:'可扫码前往微信观看此内容',getClientRects:()=>[{}]};
  assert.match(scan(channels,{elements:{'.qr-modal-description':prompt}}).message,/封面/);
  assert.equal(scan(channels,{elements:{'.video-container img.video-player':prompt}}),null);
  assert.match(scan(article,{elements:{'#js_content':{}}}).message,/没有可下载/);
  assert.match(scan(article,{elements:{'#js_verify':{}}}).message,/验证/);
});
test('视频号只接受播放器已加载的媒体，不把封面作为下载地址', () => {
  const video={readyState:1,currentSrc:'https://finder.video.qq.com/clip?id=x',videoWidth:720,videoHeight:1280,duration:7,poster:'https://finder.video.qq.com/poster'};
  const elements={'.video-container video':video,'.feed-desc-wrap':{textContent:'测试作品'}};
  assert.equal(scan(channels,{elements}).formats[0].url,video.currentSrc);
  video.currentSrc='blob:https://channels.weixin.qq.com/test'; assert.equal(scan(channels,{elements}),null);
});
test('仅将公开短链交给在线解析，去掉跟踪参数', () => {
  const { channelsEndpoint } = require('../src/wechat.cjs');
  const source = 'https://weixin.qq.com/sph/abc-123';
  const url = new URL(channelsEndpoint(source + '?extra=drop#ignore'));
  assert.equal(url.origin, 'https://ynvan.com');
  assert.equal(url.searchParams.get('url'), source);
  for (const value of [channels, article, source + '/more', 'https://weixin.qq.com/sph/a%2Fb']) {
    assert.equal(channelsEndpoint(value), null);
  }
});

test('在线解析核对作品、媒体来源与实际播放器元数据', () => {
  const { channelsEndpoint } = require('../src/wechat.cjs');
  const source = 'https://weixin.qq.com/sph/work';
  const media = 'https://finder.video.qq.com/video?id=work';
  const cover = 'https://finder.video.qq.com/cover';
  const data = {source:'wechat-channels', share_url:source, title:'作品', video_url:media, cover_url:cover};
  function read(changes, validVideo = true) {
    const context = {location:new URL(channelsEndpoint(source)), URL, URLSearchParams, navigator:{userAgent:'fixture'}, window:{},
      document:{readyState:'complete', querySelector:() => ({textContent:JSON.stringify({code:200,data:{...data,...changes}})}),
        createElement:() => ({readyState:1,videoWidth:validVideo ? 1280 : 0,videoHeight:720,duration:2,get currentSrc(){return this.src;}}),
        body:{appendChild(){}}}};
    return JSON.parse(vm.runInNewContext(script,context));
  }
  assert.equal(read({}).formats[0].url,media);
  assert.equal(read({}).formats[0].height,720);
  for (const changes of [{share_url:article},{video_url:cover},{video_url:''},{video_url:'https://other.example/clip.mp4'}]) {
    assert.ok(read(changes).message);
  }
  assert.ok(read({},false).message);
});
