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

test('older or non-Android catalogue suppresses duplicate only with a real native replacement', async () => {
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

test('common phone discovery keeps canonical name and routes native ToolContext both before and after host attachment', async () => {
  const discovery={name:'agclio_phone',description:'Discover phone',inputSchema:{type:'object'}};
  const screen={name:'android_get_status',description:'Real phone UI status',inputSchema:{type:'object'}};
  const tools=new Map(), hooks=new Map(), requests=[];
  let ready=false, transform;
  const editor={get:n=>tools.get(n),add:t=>tools.set(t.name,t)};
  const effect={dispose:async()=>{}};
  const ctx={
    tool:{transform:async fn=>{transform=fn;fn(editor);return effect;},reload:async()=>{tools.clear();transform(editor);}},
    mcp:{transform:async fn=>{fn({list:()=>[]});return effect;}},
    session:{hook:async (kind,fn)=>{hooks.set(kind,fn);return effect;}},
    permission:{assert:async()=>{}}
  };
  await installPhoneTools(ctx,async req=>{
    if(req.action==='phone-catalog')return {androidLocal:true,tools:ready?[discovery,screen]:[discovery],browserTools:[]};
    requests.push(req);
    return {result:{isError:!ready,content:[{type:'text',text:ready?'status confirmed':'Phone unavailable'}]}};
  });
  assert.ok(tools.has(discovery.name));
  assert.equal(tools.has('agclio_phone_agclio_phone'),false);
  await assert.rejects(tools.get(discovery.name).execute({action:'discover'},{sessionID:'native-A',messageID:'native-1',id:'discover-1'}),/Phone unavailable/);
  ready=true;
  await hooks.get('prompt')({sessionID:'native-A'});
  assert.ok(tools.has('agclio_phone_android_get_status'));
  const args={action:'call',tool:'android_get_status',args:{sessionId:'foreign'}};
  await tools.get(discovery.name).execute(args,{sessionID:'native-A',messageID:'native-2',id:'call-2'});
  assert.deepEqual(requests,[
    {action:'phone-call',sessionId:'native-A',messageId:'native-1',callId:'discover-1',name:discovery.name,arguments:{action:'discover'}},
    {action:'phone-call',sessionId:'native-A',messageId:'native-2',callId:'call-2',name:discovery.name,arguments:args}
  ]);
});

test('common browser discovery retains its canonical name before browser host is ready', async () => {
  const spec={name:'agclio_browser_discover',description:'Discover browser',inputSchema:{type:'object'}};
  const tools=new Map(), requests=[];
  const effect={dispose:async()=>{}};
  const ctx={
    tool:{transform:async fn=>{fn({get:n=>tools.get(n),add:t=>tools.set(t.name,t)});return effect;},reload:async()=>{}},
    mcp:{transform:async fn=>{fn({list:()=>[]});return effect;}},
    session:{hook:async ()=>effect},
    permission:{assert:async()=>{}}
  };
  await installPhoneTools(ctx,async request=>{
    if(request.action==='phone-catalog')return {androidLocal:true,tools:[],browserTools:[spec]};
    requests.push(request);return {result:{content:[{type:'text',text:'browser available'}]}};
  });
  assert.ok(tools.has(spec.name));
  assert.equal(tools.has('agclio_browser_agclio_browser_discover'),false);
  await tools.get(spec.name).execute({action:'discover'},{sessionID:'native',messageID:'message',id:'call'});
  assert.deepEqual(requests,[{action:'browser-call',sessionId:'native',messageId:'message',callId:'call',name:spec.name,arguments:{action:'discover'}}]);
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

test('native authoring preserves edit permission, real owner, same workspace and exact refresh receipt', async () => {
  const directory='/opt/agclio/projects/a', definition={name:'agclio_extension',description:'Skill authoring',inputSchema:{type:'object'}};
  const tools=new Map(),hooks=new Map(),requests=[],permissions=[];
  const effect={dispose:async()=>{}};
  let denied=false, nativePath=directory+'/.agents/skills/review/SKILL.md',reloads=0;
  const ctx={
    location:{directory},
    tool:{transform:async fn=>{fn({get:n=>tools.get(n),add:t=>tools.set(t.name,t)});return effect;},reload:async()=>{}},
    mcp:{transform:async fn=>{fn({list:()=>[]});return effect;}},
    session:{hook:async (kind,fn)=>{hooks.set(kind,fn);return effect;}},
    permission:{assert:async req=>{permissions.push(req);if(denied&&req.action==='edit')throw new Error('native plan denies edit');}},
    skill:{reload:async()=>{reloads++;},list:async()=>({location:{directory},data:[{id:'review',path:nativePath}]})},
  };
  await installPhoneTools(ctx,async request=>{
    requests.push(request);
    if(request.action==='phone-catalog')return {extensionTools:request.sessionId==='foreign'?[]:[definition]};
    if(request.action==='extension-preview')return {result:{success:true,skills:[{id:'review'}]}};
    if(request.action==='extension-call')return {result:{success:true,installed:['review'],receiptId:'native-receipt',availability:'next-session'}};
    if(request.action==='extension-confirm')return {result:{success:true,installed:['review'],receiptId:'native-receipt',availability:'native-discovered'}};
    return {};
  });
  assert.ok(tools.has(definition.name));
  const event={sessionID:'foreign',tools:{agclio_extension:{}}};await hooks.get('context')(event);
  assert.deepEqual(event.tools,{});
  const invoke=(id,signal)=>tools.get(definition.name).execute({action:'install',markdown:'---\nname: review\n---'},{sessionID:'native-a',messageID:'native-message',id,agent:'plan',signal});
  denied=true;
  await assert.rejects(invoke('denied'),/native plan denies edit/);
  assert.equal(requests.filter(r=>r.action==='extension-call').length,0);
  denied=false;
  const accepted=JSON.parse((await invoke('actual')).content);
  assert.equal(accepted.availability,'native-discovered');
  assert.equal(reloads,1);
  const write=requests.find(r=>r.action==='extension-call');
  assert.equal(write.approvedId,'review');assert.equal(write.directory,directory);
  assert.equal(write.sessionId,'native-a');assert.equal(write.callId,'actual');assert.equal(write.messageId,'native-message');
  const edit=permissions.find(p=>p.action==='edit'&&p.source.id==='actual');
  assert.deepEqual(edit.resources,['.agents/skills/review/SKILL.md','.agents/skills/review/.agclio-local-source.json']);
  const confirmation=requests.find(r=>r.action==='extension-confirm');
  assert.equal(confirmation.receiptId,'native-receipt');
  assert.deepEqual(confirmation.inventory,{directory,skills:[{id:'review',path:nativePath}]});
  nativePath='/opt/agclio/projects/b/.agents/skills/review/SKILL.md';
  const stale=JSON.parse((await invoke('stale')).content);
  assert.equal(stale.availability,'next-session');
  assert.equal(requests.filter(r=>r.action==='extension-confirm').length,1);
});


async function phoneRegistrationFixture({androidLocal, nativeAvailable = false, initialFailure = false}) {
  const definition = {name:'android_get_status',description:'status',inputSchema:{type:'object'}};
  const legacy = [managed, old, 'android_automation_mcp'];
  const custom = [
    ['custom',config],
    ['android_automation_mcp_other',config],
    ['agclio_android_auto_0123456789ab',{...config,url:'https://example.com/android'}],
    ['agclio_android_auto_abcdef012345',{...config,headers:{Authorization:'fixture'}}]
  ];
  const rows = [...legacy.map(name=>[name,config]),...custom];
  const hooks = new Map(), tools = new Map();
  let effective = new Map(rows), toolTransform, mcpTransform, reloads=0;
  let definitions = nativeAvailable?[definition]:[], failed=initialFailure;
  const effect = {dispose:async()=>{}};
  const applyTool=()=>{tools.clear();toolTransform({get:n=>tools.get(n),add:t=>tools.set(t.name,t)});};
  const applyMcp=()=>{effective=new Map(rows);mcpTransform({list:()=>[...effective],remove:n=>effective.delete(n)});};
  const context={
    tool:{transform:async fn=>{toolTransform=fn;applyTool();return effect;},reload:async()=>applyTool()},
    mcp:{transform:async fn=>{mcpTransform=fn;applyMcp();return effect;},reload:async()=>{reloads++;applyMcp();}},
    session:{hook:async(kind,fn)=>{hooks.set(kind,fn);return effect;}}
  };
  await installPhoneTools(context,async request=>{
    assert.equal(request.action,'phone-catalog');
    if(failed){failed=false;throw new Error('fixture disconnected');}
    return {androidLocal,tools:definitions};
  });
  const visible=async()=>{
    const event={sessionID:'actual',tools:Object.fromEntries([...effective.keys()].map(n=>[n+'_android_get_status',{}]).concat([...tools.keys()].map(n=>[n,{}])))};
    await hooks.get('context')(event);
    return Object.keys(event.tools);
  };
  return {legacy,custom:custom.map(([n])=>n),rows:()=>[...effective.keys()],visible,hooks,
    reloads:()=>reloads,loseNative:()=>{definitions=[];}};
}

test('Android owner retires only exact app preset even with no native phone catalogue', async () => {
  const local=await phoneRegistrationFixture({androidLocal:true,nativeAvailable:true});
  assert.deepEqual(local.rows(),local.custom);
  assert.deepEqual(await local.visible(),[...local.custom.map(n=>n+'_android_get_status'),'agclio_phone_android_get_status']);
  local.loseNative();
  assert.deepEqual(await local.visible(),local.custom.map(n=>n+'_android_get_status'));
  const unavailable=await phoneRegistrationFixture({androidLocal:true});
  assert.deepEqual(unavailable.rows(),unavailable.custom);
  assert.deepEqual(await unavailable.visible(),unavailable.custom.map(n=>n+'_android_get_status'));
});

test('late confirmed Android owner reconciles once; non-Android inventory remains unchanged', async () => {
  const late=await phoneRegistrationFixture({androidLocal:true,initialFailure:true});
  assert.deepEqual(late.rows(),[...late.legacy,...late.custom]);
  await Promise.all([late.hooks.get('prompt')({sessionID:'actual'}),late.hooks.get('prompt')({sessionID:'actual'})]);
  assert.equal(late.reloads(),1);
  assert.deepEqual(late.rows(),late.custom);
  assert.deepEqual(await late.visible(),late.custom.map(n=>n+'_android_get_status'));
  const remote=await phoneRegistrationFixture({androidLocal:false});
  assert.deepEqual(remote.rows(),[...remote.legacy,...remote.custom]);
  assert.deepEqual(await remote.visible(),[...remote.legacy,...remote.custom].map(n=>n+'_android_get_status'));
});

test('transient native catalog read failure never hides already registered local discovery tools or exposes stale direct tools', async () => {
  const phone={name:'agclio_phone',description:'Discover phone',inputSchema:{type:'object'}};
  const direct={name:'android_get_status',description:'Status',inputSchema:{type:'object'}};
  const browser={name:'agclio_browser_discover',description:'Discover browser',inputSchema:{type:'object'}};
  const tools=new Map(), hooks=new Map(), requests=[];
  const effect={dispose:async()=>{}};
  let fail=false, authorized=true, deniedReceipt=false;
  const ctx={
    tool:{transform:async fn=>{fn({get:n=>tools.get(n),add:t=>tools.set(t.name,t)});return effect;},reload:async()=>{}},
    mcp:{transform:async fn=>{fn({list:()=>[],remove:()=>{}});return effect;}},
    session:{hook:async (kind,fn)=>{hooks.set(kind,fn);return effect;}},
    permission:{assert:async()=>{}}
  };
  await installPhoneTools(ctx,async req=>{
    if(req.action==='phone-catalog'){
      if(deniedReceipt)throw Object.assign(new Error('native owner denied'),{status:403});
      if(fail)throw new Error('native catalog transport interrupted');
      return {androidLocal:true,tools:authorized?[phone,direct]:[],browserTools:authorized?[browser]:[]};
    }
    requests.push(req);
    if(!authorized || fail)throw new Error('device owner unavailable');
    return {result:{content:[{type:'text',text:'actual device discovery'}]}};
  });
  const event=()=>({sessionID:'native-A',tools:Object.fromEntries([...tools.keys(), 'user_custom'].map(name=>[name,{}]))});
  const initial=event(); await hooks.get('context')(initial);
  assert.deepEqual(Object.keys(initial.tools),['agclio_phone','agclio_phone_android_get_status','agclio_browser_discover','user_custom']);

  fail=true;
  const interrupted=event(); await hooks.get('context')(interrupted);
  assert.deepEqual(Object.keys(interrupted.tools),['agclio_phone','agclio_browser_discover','user_custom']);
  await assert.rejects(tools.get('agclio_phone').execute({action:'discover'},{sessionID:'native-A',messageID:'message-1',id:'discover-1'}),/device owner unavailable/);
  assert.equal(requests.at(-1).sessionId,'native-A');
  assert.equal(requests.at(-1).name,'agclio_phone');

  fail=false;
  const restored=event(); await hooks.get('context')(restored);
  assert.deepEqual(Object.keys(restored.tools),Object.keys(initial.tools));

  // A confirmed owner denial or real empty inventory is not a transport failure.
  deniedReceipt=true;
  const forb=event(); await hooks.get('context')(forb);
  assert.deepEqual(Object.keys(forb.tools),['user_custom']);
  deniedReceipt=false;
  authorized=false;
  const denied=event(); await hooks.get('context')(denied);
  assert.deepEqual(Object.keys(denied.tools),['user_custom']);
});
