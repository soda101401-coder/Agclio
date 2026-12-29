import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';

const source = await readFile(new URL('../../main/assets/linux/agclio-opencode-team.js', import.meta.url), 'utf8');
const { appPhoneMcpNames, installPhoneTools } = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));
const id = '537dea56c9e64440aa3bdd6ccbf82283';
const managed = 'agclio_' + 'android_automation_mcp'.slice(0, 12) + '_' + id.slice(0, 12);
const old = 'agclio_android_automation_mcp_' + id.slice(0, 12);
const config = { type: 'remote', url: 'http://127.0.0.1:20817/android', headers: {'X-Device-Id':'fixture-device'} };

test('identify only actual managed legacy phone servers', () => {
  const rows = [[managed,config],[old,config],['android_automation_mcp',config],['custom',config],
    ['agclio_android_auto_0123456789ab',{...config,url:'https://example.com/android'}],
    ['agclio_android_auto_abcdef012345',{...config,headers:{Authorization:'fixture'}}]];
  assert.deepEqual(appPhoneMcpNames(rows), [managed,old,'android_automation_mcp']);
  assert.deepEqual(appPhoneMcpNames([...rows,[managed,config]]), [old,'android_automation_mcp']);
});

test('suppress duplicate only in context with a real native replacement', async () => {
  const definitions = [{name:'android_get_status', description:'status', inputSchema:{type:'object'}}];
  const tools = new Map(), hooks = new Map();
  let grant = true;
  const effect = {dispose: async()=>{}};
  const context = {
    tool: {transform:async fn=>{fn({get:n=>tools.get(n),add:t=>tools.set(t.name,t)});return effect;},reload:async()=>{}},
    mcp: {transform:async fn=>{fn({list:()=>[[managed,config],['custom',config]]});return effect;}},
    session: {hook:async (kind,fn)=>{hooks.set(kind,fn);return effect;}}
  };
  await installPhoneTools(context, async()=>({tools:grant?definitions:[]}));
  const legacy = managed + '_android_get_status';
  const replacement = 'agclio_phone_android_get_status';
  const custom = 'custom_android_get_status';
  const event = () => ({sessionID:'session',tools:{[legacy]:{},[replacement]:{},[custom]:{}}});
  const granted = event();
  await hooks.get('context')(granted);
  assert.deepEqual(Object.keys(granted.tools),[replacement,custom]);
  const absent = event(); delete absent.tools[replacement];
  await hooks.get('context')(absent);
  assert.deepEqual(Object.keys(absent.tools),[legacy,custom]);
  grant = false;
  const denied = event();
  await hooks.get('context')(denied);
  assert.deepEqual(Object.keys(denied.tools),[legacy,custom]);
});

test('native browser uses actual ToolContext independently of phone and preserves development MCP', async () => {
  const definitions = [{name:'web_preview_screenshot', description:'browser', inputSchema:{type:'object'}}];
  const tools = new Map(), hooks = new Map(), requests = [], permissions = [];
  const effect = {dispose: async()=>{}};
  const context = {
    tool: {transform:async fn=>{fn({get:n=>tools.get(n),add:t=>tools.set(t.name,t)});return effect;},reload:async()=>{}},
    mcp: {transform:async fn=>{fn({list:()=>[]});return effect;}},
    session: {hook:async (kind,fn)=>{hooks.set(kind,fn);return effect;}},
    permission: {assert:async request=>{permissions.push(request);}}
  };
  const catalog = {tools:[],browserTools:definitions};
  await installPhoneTools(context, async(request, signal)=>{
    requests.push(request);
    if(request.action==='phone-catalog')return catalog;
    if(request.action==='browser-call'&&request.callId==='cancel-a')return new Promise((resolve,reject)=>{
      signal.addEventListener('abort',()=>reject(new Error('cancelled')),{once:true});
    });
    if(request.action==='browser-call')return {result:{content:[{type:'inputImage',imageUrl:'data:image/jpeg;base64,AA=='},{type:'text',text:request.sessionId}]}};
    return {};
  });
  const alias = 'agclio_browser_web_preview_screenshot';
  assert.ok(tools.has(alias));
  assert.equal(tools.has('agclio_phone_web_preview_screenshot'),false);
  const legacy = 'web_preview_mcp_web_preview_screenshot';
  const event = {sessionID:'native-A',tools:{[alias]:{},[legacy]:{}}};
  await hooks.get('context')(event);
  assert.deepEqual(Object.keys(event.tools),[alias,legacy]);
  const execute = tools.get(alias).execute;
  const result = await execute({sessionId:'forged-B'},{sessionID:'native-A',messageID:'assistant-A',id:'call-A'});
  assert.equal(result.content[0].mime,'image/jpeg');
  assert.equal(result.content[1].text,'native-A');
  const actual = requests.find(r=>r.action==='browser-call');
  assert.equal(actual.name,'web_preview_screenshot');
  assert.equal(actual.sessionId,'native-A');
  assert.equal(actual.messageId,'assistant-A');
  assert.equal(actual.callId,'call-A');
  assert.equal(actual.arguments.sessionId,'forged-B');
  assert.deepEqual(permissions[0].resources,['native-A']);

  const abort = new AbortController();
  const pending = execute({},{sessionID:'native-A',messageID:'assistant-A',id:'cancel-a',signal:abort.signal});
  await new Promise(resolve=>setImmediate(resolve));
  const b = await execute({},{sessionID:'native-B',messageID:'assistant-B',id:'call-B'});
  assert.equal(b.content[1].text,'native-B');
  abort.abort();
  await assert.rejects(pending,/cancelled/);
  const cancels = requests.filter(r=>r.action==='browser-cancel');
  assert.deepEqual(cancels,[{action:'browser-cancel',sessionId:'native-A',messageId:'assistant-A',callId:'cancel-a'}]);
});

test('browser catalogue arrives at native prompt and stale browser aliases are hidden without touching legacy', async () => {
  let browserTools = [];
  const definition = {name:'dev_web_preview_status',description:'dev',inputSchema:{type:'object'}};
  const tools = new Map(), hooks = new Map();
  let transform;
  let reloads = 0;
  const editor = {get:n=>tools.get(n),add:t=>tools.set(t.name,t)};
  const effect = {dispose: async()=>{}};
  const context = {
    tool:{transform:async fn=>{transform=fn;fn(editor);return effect;},reload:async()=>{reloads++;tools.clear();transform(editor);}},
    mcp:{transform:async fn=>{fn({list:()=>[]});return effect;}},
    session:{hook:async (kind,fn)=>{hooks.set(kind,fn);return effect;}}
  };
  await installPhoneTools(context, async()=>({tools:[],browserTools}));
  const alias = 'agclio_browser_dev_web_preview_status';
  assert.equal(tools.has(alias),false);
  browserTools=[definition];
  await hooks.get('prompt')({sessionID:'actual'});
  assert.ok(tools.has(alias));
  assert.equal(reloads,1);
  await hooks.get('prompt')({sessionID:'actual'});
  assert.equal(reloads,1);
  const legacy='web_preview_mcp_web_preview_status';
  browserTools=[];
  const contextEvent={sessionID:'actual',tools:{[alias]:{},[legacy]:{}}};
  await hooks.get('context')(contextEvent);
  assert.deepEqual(Object.keys(contextEvent.tools),[legacy]);
});
