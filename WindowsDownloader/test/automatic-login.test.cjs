'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { FeatherController } = require('../src/controller.cjs');
const { DownloadEngine, DownloadError, FINAL_PREFIX, requiresSiteLogin, prepareAuthentication } = require('../src/core');
const { loginSite } = require('../src/core/site');
const tools = {ytDlp:process.execPath, ffmpeg:process.execPath};
const auto = {type:'auto'};
const gate = {exitCode:1, stderr:'ERROR: This video is only available for registered users'};
const ok = {exitCode:0, stdout:JSON.stringify({id:'fixture',title:'测试视频',formats:[]})};
const grant = {type:'session',profile:'7993ebc0-f24c-401e-8ecd-e2a4b2ce7a78'};
const url = 'https://www.bilibili.com/video/fixture';

test('only explicit website authentication errors open login', () => {
  for(const detail of ['This video is only available for registered users','This video is for premium members only','NSFW tweet requires authentication','Log into an account that has access','Sign in to confirm your age','HTTP Error 401: Unauthorized']) {
    assert.equal(requiresSiteLogin('ERROR: '+detail),true,detail);
  }
  for(const detail of ['HTTP Error 403: Forbidden','HTTP Error 429','Unsupported URL https://x.com/login','This video has been deleted. Sign in to continue','Fresh cookies (not necessarily logged in) are needed','Network timeout','HTTP 404','No video could be found in this tweet']) {
    assert.equal(requiresSiteLogin('ERROR: '+detail),false,detail);
  }
});

test('site bindings include first-party short links and isolate unknown hosts', () => {
  assert.equal(loginSite('https://b23.tv/fixture'),loginSite(url));
  assert.notEqual(loginSite('https://bilibili.com.attacker.example/'),loginSite(url));
  assert.notEqual(loginSite('https://app.example.co.uk/'),loginSite('https://media.example.co.uk/'));
  for(const link of ['https://t.co/item','https://ynvan.com/api','https://mp.weixin.qq.com/s/id','https://127.0.0.1/a','https://bit.ly/auth','http://www.bilibili.com/','https://user@www.bilibili.com/','https://www.bilibili.com:8443/']) assert.equal(loginSite(link),null);
});

test('public preview and transfer only consult a saved source when challenged', async t => {
  const root = await fs.mkdtemp(path.join(os.tmpdir(),'feiyu-auto-test-'));
  t.after(()=>fs.rm(root,{recursive:true,force:true}));
  let lookups=0, prepared=0;
  const calls=[];
  const engine=new DownloadEngine({tools, siteAuthentication:source=>{
    assert.equal(source,url); lookups++; return grant;
  }, sessionAuthentication:async (source,profile)=>{
    assert.equal(source,url); assert.equal(profile,grant.profile); prepared++;
    return {args:['--test-site-grant'],cleanup:async()=>{}};
  }, runner:async options=>{
    const allowed=options.args.includes('--test-site-grant');
    calls.push(allowed?'saved':'public');
    if(options.args.includes('--dump-single-json')) return ok;
    if(!allowed) return gate;
    const filename=path.join(root,'fixture.mp4'); await fs.writeFile(filename,'test');
    options.onLine(FINAL_PREFIX+JSON.stringify(filename),'stdout'); return {exitCode:0};
  }});
  const info=await engine.preview(url,{authentication:auto});
  assert.equal(lookups,0); assert.equal(prepared,0);
  assert.equal((await engine.download(info,{authentication:auto,directory:root})).fileSize,4);
  assert.deepEqual(calls,['public','public','saved','saved']); assert.equal(lookups,1);
});

test('missing, expired and cancelled authorizations have distinct outcomes',async()=>{
  for(const source of [null,grant]){
    let prepared=0;
    const engine=new DownloadEngine({tools,siteAuthentication:()=>source,sessionAuthentication:async()=>{
      prepared++; throw new DownloadError('missingSiteSession');
    },runner:async()=>gate});
    await assert.rejects(engine.preview(url,{authentication:auto}),{code:'loginRequired'});
    assert.equal(prepared,source?1:0);
  }
  const c=new AbortController();
  const engine=new DownloadEngine({tools,siteAuthentication:()=>assert.fail('cancelled'),runner:async()=>{c.abort(); return gate;}});
  await assert.rejects(engine.preview(url,{authentication:auto,signal:c.signal}),{code:'cancelled'});
});

test('manual file grants exclude other sites, expired cookies and public suffixes',async t=>{
  const root=await fs.mkdtemp(path.join(os.tmpdir(),'feiyu-file-test-'));
  t.after(()=>fs.rm(root,{recursive:true,force:true}));
  const file=path.join(root,'fixture.txt');
  await fs.writeFile(file,['# Netscape HTTP Cookie File',...['app.example.co.uk','.co.uk','.elsewhere.com','.example.co.uk'].map(domain=>domain+'\tTRUE\t/\tTRUE\t0\taccount\tfixture'), 'app.example.co.uk\tTRUE\t/\tTRUE\t1\told\texpired'].join('\n'));
  const jar=await prepareAuthentication({type:'file',path:file},{sourceURL:'https://app.example.co.uk/video/1'});
  try {
    const content=await fs.readFile(jar.args[2],'utf8');
    assert.match(content,/app\.example\.co\.uk\t/);
    assert.doesNotMatch(content,/^\.(co\.uk|example\.co\.uk|elsewhere\.com)\t|expired/m);
  } finally { await jar.cleanup(); }
});

test('queue releases a waiting slot, reuses its original task, and bounds reauthorization',async t=>{
  const root=await fs.mkdtemp(path.join(os.tmpdir(),'feiyu-queue-login-'));
  t.after(()=>fs.rm(root,{recursive:true,force:true}));
  const data=path.join(root,'data'); await fs.mkdir(data);
  await fs.writeFile(path.join(data,'settings.json'),JSON.stringify({browser:'chrome'}));
  const c=new FeatherController({dataDirectory:data,downloadDirectory:root,tools,engine:{modelsStatus:async()=>({ready:false})}});
  await c.init(); t.after(()=>c.close());
  assert.equal(c.downloads.options.authentication.type,'auto');
  assert.deepEqual(c.snapshot().settings.siteSources,{});
  const other='https://unrelated.example/one';
  let alwaysReject=false;
  c.downloads.engine={
    preview:async (link,{authentication})=>{
      assert.equal(authentication.type,'auto');
      if(link!==other && (alwaysReject || !c.settings.siteSources[loginSite(link)])) throw new DownloadError('loginRequired');
      return {id:'fixture',sourceURL:link,title:'测试视频'};
    },download:async metadata=>{
      const filePath=path.join(root,metadata.sourceURL===other?'public.mp4':'private.mp4');
      await fs.writeFile(filePath,'media'); return {filePath,fileSize:5};
    }
  };
  const wait=async(id,status)=>{
    for(let index=0;index<300;index++){
      if(c.downloads.tasks.find(task=>task.id===id)?.status===status) return;
      await new Promise(resolve=>setTimeout(resolve,10));
    }
    assert.fail('expected '+id+' to reach '+status);
  };
  const [id,publicID]=await c.addDownloads({text:url+'\n'+other});
  await wait(id,'waitingLogin'); await wait(publicID,'completed');
  await c.preview({text:'https://b23.tv/fixture'});
  assert.equal(c.loginRequests().length,2);
  await c.handleLogin(id,async provided=>{assert.equal(provided,url);return grant;});
  await wait(id,'completed'); assert.equal(c.previewResult.title,'测试视频');
  assert.deepEqual(c.settings.siteSources[loginSite(url)],grant);
  assert.equal(c.settings.siteSources[loginSite(other)],undefined);
  alwaysReject=true;
  const [expired]=await c.addDownloads({text:url});
  await wait(expired,'waitingLogin'); await c.handleLogin(expired,async()=>grant);
  await wait(expired,'failed'); assert.equal(c.downloads.tasks.find(row=>row.id===expired).error.code,'loginRejected');
  const [cancelled]=await c.addDownloads({text:url});
  await wait(cancelled,'waitingLogin'); await c.handleLogin(cancelled,async()=>false);
  await wait(cancelled,'cancelled');
  await c.close();
});

test('changing a site aborts an in-flight authenticated preview and permits new grants',async()=>{
  let ready;
  const started=new Promise(resolve=>{ready=resolve;});
  const engine=new DownloadEngine({tools,siteAuthentication:()=>grant,sessionAuthentication:async()=>({
    args:['--test-site-grant'],cleanup:async()=>{}
  }),runner:async options=>{
    if(!options.args.includes('--test-site-grant')) return gate;
    ready(); return new Promise((_resolve,reject)=>options.signal.addEventListener('abort',()=>reject(new DownloadError('cancelled')),{once:true}));
  }});
  const preview=engine.preview(url,{authentication:auto});
  await started;
  engine.invalidateSite('unrelated.example');
  assert.equal(engine.siteUses.get('bilibili.com').size,1);
  engine.invalidateSite('bilibili.com');
  await assert.rejects(preview,{code:'cancelled'});
  assert.equal(engine.siteUses.size,0);
  engine.runner=async options=>options.args.includes('--test-site-grant')?ok:gate;
  assert.equal((await engine.preview(url,{authentication:auto})).id,'fixture');
});

test('switching accounts or a transfer-only gate refreshes metadata and verifies the original video',async t=>{
  const directory=await fs.mkdtemp(path.join(os.tmpdir(),'feiyu-video-id-'));
  t.after(()=>fs.rm(directory,{recursive:true,force:true}));
  let nextGrant=grant;
  const calls=[];
  const engine=new DownloadEngine({tools,siteAuthentication:()=>nextGrant,sessionAuthentication:async(_url,profile)=>({
    args:[profile],cleanup:async()=>{}
  }),runner:async options=>{
    calls.push(options.args.includes('--dump-single-json')?'metadata':'transfer');
    if(options.args.includes('--no-cookies')) return gate;
    if(options.args.includes(grant.profile)) return ok;
    assert.ok(options.args.includes('--dump-single-json'));
    return {exitCode:0,stdout:JSON.stringify({id:'different-video',title:'其他视频',formats:[]})};
  }});
  const info=await engine.preview(url,{authentication:auto});
  nextGrant={type:'session',profile:'11111111-f24c-401e-8ecd-e2a4b2ce7a78'};
  await assert.rejects(engine.download(info,{authentication:auto,directory}),{code:'invalidMetadata'});
  assert.deepEqual(calls,['metadata','metadata','metadata']);
});
