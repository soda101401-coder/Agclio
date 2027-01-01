import fs from 'node:fs';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
const dir=fileURLToPath(new URL('../../main/kotlin/com/agclio/data/webpreview',import.meta.url));
const src=fs.readFileSync(dir+'/WebPreviewScripts.kt','utf8');
const p=fs.readFileSync(dir+'/WebPreviewProbes.kt','utf8');
const cut=(s,a,b)=>s.slice(s.indexOf(a),s.indexOf(b,s.indexOf(a)));
const declarations=cut(src,'  const refToEl =','  let lastMutationTs');
const refFns=cut(src,src.includes('  function refIsCurrent')?'  function refIsCurrent':'  function refFor','  function snapshot');
const snap=cut(src,'  function snapshot','  function pollSettle');
const wait=cut(src,'  function checkWait','  function emitActionVisual');
const actions=cut(p,p.includes('  function normalizedKey')?'  function normalizedKey':'  function dispatchKey','\n"""');
const observer=cut(src,'    const domObserver = new MutationObserver','    domObserver.observe');
const fn=new Function('document','window','KeyboardEvent','performance',`
${declarations}
let domWaitUntil=0,networkWaitUntil=0,lastMutationTs=0;
let callback;function MutationObserver(fn){callback=fn;}
function wakeWait(){}function inspectErrorOverlays(){}
${observer}
const INTERACTIVE_SEL='input';
const isVisible=e=>e.visible;
const accessibleName=e=>'';
const countErrors=()=>0,countNetErrors=()=>0;
const location={href:'fixture'};
function emitActionVisual(){}
${refFns}
${snap}
${wait}
${actions}
return {act,checkWait,snapshot,refFor,refToEl,callback};
`);
let current=[];const doc={querySelectorAll(selector){if(selector==='bad[')throw Error('bad');return selector==='[aria-modal="true"]'?[]:current;},querySelector(selector){return this.querySelectorAll(selector)[0]},title:'fixture'};
const window={innerWidth:100,innerHeight:100,scrollY:0};
class KB{constructor(type,init){this.type=type;Object.assign(this,init)}}
const rt=fn(doc,window,KB,performance);
function el(tag='INPUT',type='text',form=null){return {tagName:tag,type,form,ownerDocument:doc,isConnected:true,visible:true,events:[],getAttribute(){return null},focus(){},scrollIntoView(){},dispatchEvent(e){this.events.push(e);return this.cancel!==e.type}}}
let submissions=0;
const form={elements:[],requestSubmit(){submissions++}};
const target=el('INPUT','text',form);form.elements=[target];doc.activeElement=target;
function key(v){return rt.act('press_key',null,v,null,false)}
import test from 'node:test';
test('literal space remains space, never submit',()=>{submissions=0;assert.equal(key(' ').key,' ');assert.equal(submissions,0);assert.equal(target.events.at(-1).code,'Space')});
test('named space remains space',()=>{submissions=0;assert.equal(key('Space').key,' ');assert.equal(submissions,0)});
test('missing/invalid keys emit nothing',()=>{for(const v of [null,undefined,'','  ',false,42,'Enter Now']){const n=target.events.length;submissions=0;assert.equal(key(v).ok,false);assert.equal(target.events.length,n);assert.equal(submissions,0)}});
test('normal Enter submits single-line',()=>{submissions=0;assert.equal(key('Enter').ok,true);assert.equal(submissions,1)});
test('valid default button is clicked, disabled button blocks implicit submit',()=>{const b=el('BUTTON','submit',form);b.click=()=>submissions++;current=[b];form.elements=[target,b];submissions=0;key('Enter');assert.equal(submissions,1);b.disabled=true;key('Enter');assert.equal(submissions,1);current=[];form.elements=[target]});
test('textarea and editable Enter do not submit',()=>{for(const tag of ['TEXTAREA','DIV']){let t=el(tag,'text',form);t.isContentEditable=tag==='DIV';doc.activeElement=t;submissions=0;assert.equal(key('Enter').ok,true);assert.equal(t.events.length,3);assert.equal(submissions,0)}doc.activeElement=target});
test('cancelled keypress does not submit',()=>{target.cancel='keypress';submissions=0;key('Enter');assert.equal(submissions,0);delete target.cancel});
test('multiple blocking inputs without submit button do not implicitly submit',()=>{form.elements=[target,el('INPUT','text',form)];submissions=0;key('Enter');assert.equal(submissions,0);form.elements=[target]});
test('explicit textarea submit still submits',()=>{let t=el('TEXTAREA','text',form);t.isContentEditable=true;const ref=rt.refFor(t);submissions=0;let old=globalThis.Event;globalThis.Event=class {};try {assert.equal(rt.act('type',ref,'hello',null,true).ok,true);assert.equal(submissions,1)} finally {globalThis.Event=old;}});
test('textarea and text space edit selection without submit',()=>{const t=el('TEXTAREA','text',form);t.value='ab';t.selectionStart=1;t.selectionEnd=1;t.setRangeText=function(text,start,end){this.value=this.value.slice(0,start)+text+this.value.slice(end);this.selectionStart=this.selectionEnd=start+text.length};doc.activeElement=t;submissions=0;assert.equal(key('Enter').edited,true);assert.equal(t.value,'a\nb');assert.equal(key(' ').edited,true);assert.equal(t.value,'a\n b');assert.equal(submissions,0);doc.activeElement=target});
test('Kotlin single and batch preserve string keys without coercion',()=>{const m=fs.readFileSync(dir+'/WebPreviewMcp.kt','utf8');assert.ok(/item\.optString\("action"\) == "press_key"\) item\.opt\("value"\) as\? String/.test(m));assert.ok(/args\.optString\("action"\) == "press_key"\) args\.opt\("value"\) as\? String/.test(m));});
test('wait selector any visible, invalid selector error',()=>{current=[el(),el()];current[0].visible=false;assert.equal(rt.checkWait('wait_selector','input').matched,true);current[1].visible=false;assert.equal(rt.checkWait('wait_selector','input').matched,false);assert.equal(rt.checkWait('wait_selector','bad[').ok,false);assert.equal(rt.checkWait('wait_selector','').ok,false);assert.equal(rt.checkWait('wait_selector',null).ok,false)});
test('existing mutation observer immediately releases removed refs',()=>{const e=el();const ref=rt.refFor(e);e.isConnected=false;rt.callback([{type:'childList',removedNodes:[e]}]);assert.equal(rt.refToEl.has(ref),false);e.isConnected=true;assert.notEqual(rt.refFor(e),ref)});
test('1000 detached DOM snapshots prune stale strong refs, no ref reuse',()=>{rt.refToEl.clear();current=[];let last;let active=el();current=[active];rt.snapshot({});let activeRef=rt.refFor(active);let ids=new Set();for(let i=0;i<1000;i++){if(last)last.isConnected=false;last=el();current=[active,last];rt.snapshot({});const ref=rt.refFor(last);assert(!ids.has(ref));ids.add(ref);assert.equal(rt.refToEl.size,2)}assert.equal(rt.refFor(active),activeRef);let stale=[...ids][0];assert.equal(rt.act('press_key',stale,'Enter',null,false).ok,false);last.isConnected=false;current=[active];rt.snapshot({});last.isConnected=true;current.push(last);rt.snapshot({});assert(!ids.has(rt.refFor(last)));});

test('ordinary mutations keep waits responsive without repeating document overlay searches', () => {
  const overlayProbe = cut(src, '  // Watch <vite-error-overlay>', "  if (typeof window.fetch");
  const install = new Function('document', 'notifyHost', `
    let lastMutationTs = 0, lastErrorOverlaySig = '', wakes = 0, callback;
    const location = { href: 'fixture' }, trunc = v => v;
    function MutationObserver(fn) { callback = fn; this.observe = () => {}; }
    function wakeWait() { wakes++; }
    function pruneRefs() {}
    ${overlayProbe}
    return { callback, wakes: () => wakes };
  `);
  let searches = 0;
  const vite = [], next = [], messages = [];
  const doc = {
    documentElement: {},
    getElementsByTagName(tag) { searches++; return tag === 'vite-error-overlay' ? vite : next; },
    querySelector(tag) { return this.getElementsByTagName(tag)[0]; },
  };
  const probe = install(doc, msg => messages.push(msg));
  const initial = searches;
  for (let i = 0; i < 1000; i++) {
    probe.callback([{ type: i % 2 ? 'attributes' : 'characterData' }]);
  }
  assert.equal(probe.wakes(), 1000);
  assert.equal(searches - initial, 0);
  assert.deepEqual(messages, []);
  const change = () => probe.callback([{ type: 'childList', removedNodes: [] }]);
  vite.push({ shadowRoot: { querySelector: s => s === '.message-body' ? { textContent: 'bad import' } : null } });
  change();
  change();
  vite.pop();
  change();
  next.push({ shadowRoot: { querySelector: () => null, textContent: 'hydration failed' } });
  change();
  next.pop();
  change();
  assert.deepEqual(messages.map(m => m.message ?? m.type),
    ['bad import', 'viteOverlayCleared', 'hydration failed', 'viteOverlayCleared']);
});
