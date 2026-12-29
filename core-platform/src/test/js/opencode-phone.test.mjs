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
