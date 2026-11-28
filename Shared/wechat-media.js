// Read the official player, or the public JSON response requested by the native
// resolver for a Channels short link. null means the page or video is loading.
(() => {
  const article = location.hostname === 'mp.weixin.qq.com';
  const channels = location.hostname === 'channels.weixin.qq.com';
  const online = location.origin === 'https://ynvan.com' && location.pathname === '/api/parse';
  if (!article && !channels && !online) return null;

  const text = selector => document.querySelector(selector)?.textContent?.trim() || '';
  const result = message => JSON.stringify({message});
  const visible = selector => [...document.querySelectorAll(selector)].some(el => el.getClientRects().length);
  const urls = new Set();
  const formats = [];
  function mediaURL(value) {
    try {
      const u = new URL(value);
      if (!['https:', 'http:'].includes(u.protocol) || u.username || u.password || u.port) return null;
      if (article ? u.hostname !== 'mpvideo.qpic.cn' :
          !(u.hostname === 'finder.video.qq.com' || u.hostname.endsWith('.video.qq.com'))) return null;
      u.protocol = 'https:';
      return u.href;
    } catch { return null; }
  }
  function add(url, width, height, size) {
    const media = mediaURL(url);
    if (!media || urls.has(media) || formats.length >= 16) return;
    urls.add(media);
    const number = n => Number.isSafeInteger(+n) && +n > 0 ? +n : undefined;
    formats.push({format_id: 'wechat-' + formats.length, url: media, ext: 'mp4',
      vcodec: 'unknown', acodec: 'unknown', width: number(width), height: number(height), filesize: number(size)});
  }

  let id, title, duration, thumbnail;
  if (online) {
    if (document.readyState !== 'complete') return null;
    const source = new URLSearchParams(location.search).get('url') || '';
    const match = /^https:\/\/weixin\.qq\.com\/sph\/([a-zA-Z0-9_-]{1,128})$/.exec(source);
    if (!match) return result('视频号分享链接无效。');
    const failed = '视频号在线解析暂时不可用，请稍后重试。';
    if (!window.__feiyuChannelMedia) {
      const raw = document.querySelector('pre')?.textContent || document.body?.textContent || '';
      if (raw.length > 512000) return result(failed);
      let response;
      try { response = JSON.parse(raw); } catch { return result(failed); }
      const data = response?.data;
      if (response?.code === 429) return result('视频号解析请求过多，请稍后重试。');
      if (response?.code !== 200 || data?.source !== 'wechat-channels' || data.share_url !== source)
        return result(failed);
      const name = typeof data.title === 'string' && data.title.trim().replace(/\s+/g, ' ');
      const cover = mediaURL(data.cover_url);
      if (!name || !data.video_url) return result('这条视频号作品只返回了封面，暂时无法下载视频。');
      const candidates = [data.download_format?.url, data.video_url,
        ...(Array.isArray(data.formats) ? data.formats.slice(0, 8).map(f => f?.url) : [])];
      const videos = [];
      for (const address of new Set(candidates.map(mediaURL))) {
        if (!address || address === cover) continue;
        const video = document.createElement('video');
        video.muted = true;
        video.preload = 'metadata';
        video.src = address;
        document.body.appendChild(video);
        videos.push(video);
      }
      if (!videos.length) return result('解析结果中没有可保存的视频。');
      window.__feiyuChannelMedia = {name, cover, videos, start: Date.now()};
    }
    const {name, cover, videos, start} = window.__feiyuChannelMedia;
    if (Date.now() - start < 8500 && videos.some(v => !v.error && v.readyState < 1)) return null;
    for (const video of videos) {
      if (!video.error && video.videoWidth && video.videoHeight && Number.isFinite(video.duration) && video.duration > 0) {
        if (formats.some(format => format.width === video.videoWidth && format.height === video.videoHeight)) continue;
        add(video.currentSrc, video.videoWidth, video.videoHeight);
        duration = video.duration;
      }
    }
    if (!formats.length) return result('视频号媒体地址已失效或无法播放，请重新解析。');
    id = match[1];
    title = name;
    thumbnail = cover;
  } else if (article) {
    if (document.querySelector('#js_verify') || location.pathname.includes('wappoc_appmsgcaptcha')) {
      return result('微信要求验证后才能访问这篇文章，请先在微信中打开原文。');
    }
    const entries = Array.isArray(window.__videoPageInfos) ? window.__videoPageInfos : [];
    const entry = entries.find(v => v && Array.isArray(v.mp_video_trans_info) &&
      v.mp_video_trans_info.length && !Number(v.is_mp_video_delete) && !Number(v.is_mp_video_forbid) &&
      !Number(v.is_appmsg_unauthorized) && !Number(v.mp_video_overseas_limit));
    if (entry) {
      id = entry.video_id;
      thumbnail = entry.cover_url?.replace(/^http:/, 'https:');
      for (const format of entry.mp_video_trans_info.slice(0, 16)) {
        add(format.url, format.width, format.height, format.filesize);
        if (+format.duration_ms > 0) duration = +format.duration_ms / 1000;
      }
    } else if (!entries.length) {
      const video = document.querySelector('#js_content video, #js_video_page video, video#js_video');
      if (video && !video.error && video.readyState >= 1) {
        add(video.currentSrc, video.videoWidth, video.videoHeight);
        duration = video.duration;
      }
    }
    title = text('#activity-name') || document.querySelector('meta[property="og:title"]')?.content || document.title;
    id ||= location.pathname.split('/').pop() === 's' ? new URLSearchParams(location.search).get('mid') : location.pathname.split('/').pop();
    if (!formats.length && document.readyState === 'complete') {
      if (visible('mp-common-videosnap')) return result('这篇文章嵌入了视频号卡片，请在微信中打开视频号作品。');
      if (document.querySelector('#js_content') && !document.querySelector('iframe.video_iframe, video, mp-common-videosnap')) {
        return result('这篇公众号文章没有可下载的视频。');
      }
    }
  } else {
    const video = document.querySelector('.video-container video, video.video-player');
    if (video && video.readyState >= 1 && !video.error) {
      add(video.currentSrc, video.videoWidth, video.videoHeight);
      duration = video.duration;
      thumbnail = video.poster;
    }
    const params = new URLSearchParams(location.search);
    id = params.get('id') || params.get('eid');
    title = text('.feed-desc-wrap') || text('.author-name');
    const prompt = '.qr-modal-description, .weui-dialog__bd';
    if (!formats.length && !video && visible(prompt) && /前往微信|微信观看/.test(text(prompt))) {
      return JSON.stringify({coverOnly: true, message: '微信分享页只提供封面，请从微信复制视频号分享短链接后重试。'});
    }
  }
  if (!formats.length || !id || !title) return null;
  return JSON.stringify({id: String(id).slice(0, 256), title: title.slice(0, 300),
    thumbnail: thumbnail || undefined, duration: Number.isFinite(duration) && duration > 0 ? duration : undefined,
    extractor: article ? '微信公众号' : '微信视频号', extractor_key: 'Generic',
    http_headers: {Referer: online ? 'https://channels.weixin.qq.com/' : location.origin + '/', 'User-Agent': navigator.userAgent}, formats});
})()
