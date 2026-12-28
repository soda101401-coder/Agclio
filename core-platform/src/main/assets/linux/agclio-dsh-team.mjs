import { createRequire } from 'node:module';
import { realpathSync, statSync } from 'node:fs';
import { isAbsolute } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createHash, timingSafeEqual } from 'node:crypto';
export const name='agclio-scoped-team';
export const inject=['agents','webServer'];
const digest=(body)=>createHash('sha256').update(JSON.stringify([body.actor,body.actorToken,body.url])).digest('hex');
export function scopedOps(registry,mount,secret){
 const expected=Buffer.from(secret); const records=new Map();const phoneRecords=new Map();const busy=new Set();let disposed=false;
 const auth=(v)=>typeof v==='string'&&Buffer.byteLength(v)===expected.length&&timingSafeEqual(Buffer.from(v),expected);
 const result=(code,body={})=>({code,body:{ok:code===200,...body}});
 async function call(provided,body,live=()=>true){
  if(!auth(provided)||disposed)return result(403);if(body?.action==='probe')return result(200,{scoped:true,ready:true});
  const phone=body?.action==='phone-attach';
  if(typeof body?.sessionId!=='string'||(!phone&&typeof body.actor!=='string'))return result(400);
  const agent=registry.get(body.sessionId);if(!agent||agent.id!==body.sessionId||busy.has(agent))return result(409);
  busy.add(agent);try {
   if(phone){
    const url=new URL(body.url);
    if(url.protocol!=='http:'||!['127.0.0.1','localhost','[::1]'].includes(url.hostname)||url.username||url.password||url.pathname!=='/api/local/phone/mcp'||url.search||url.hash||typeof body.scope!=='string'||!/^[a-f0-9]{64}$/.test(body.scope))return result(400);
    const id=createHash('sha256').update(body.scope).digest('hex');const previous=phoneRecords.get(agent);
    if(previous?.id===id)return live()?result(200,{sessionId:agent.id,scope:body.scope}):result(409);
    if(previous){await previous.fiber.dispose();phoneRecords.delete(agent)}
    const fiber=await mount(agent,{transport:'streamable-http',serverName:'agclio-phone',url:url.href,headers:{'x-agclio-phone-scope':body.scope},failOnStartupError:true});
    if(disposed||!live()||registry.get(body.sessionId)!==agent){await fiber.dispose();return result(409)}
    phoneRecords.set(agent,{fiber,id});return result(200,{sessionId:agent.id,scope:body.scope});
   }
   if(body.action==='attach'){
    const url=new URL(body.url);
    if(url.protocol!=='http:'||!['127.0.0.1','localhost','[::1]'].includes(url.hostname)||url.username||url.password||url.pathname!=='/api/mcp/team'||url.search||url.hash||typeof body.actorToken!=='string')return result(400);
    const id=digest(body);const existing=records.get(agent);if(existing)return existing.id===id&&live()?result(200,{sessionId:agent.id,actor:body.actor}):result(409);
    const fiber=await mount(agent,{transport:'streamable-http',serverName:'agclio-team',url:url.href,headers:{'X-Agclio-Team-Session':body.actor,'X-Agclio-Team-Token':body.actorToken},failOnStartupError:true});
    if(disposed||!live()||registry.get(body.sessionId)!==agent){await fiber.dispose();return result(409)}
    records.set(agent,{fiber,actor:body.actor,id});return result(200,{sessionId:agent.id,actor:body.actor});
   }
   const record=records.get(agent);if(body.action==='status')return record?.actor===body.actor?result(200,{sessionId:agent.id,actor:body.actor}):result(409);
   if(body.action==='detach'){
    if(record?.actor!==body.actor)return result(409);await record.fiber.dispose();records.delete(agent);return result(200,{sessionId:agent.id,actor:body.actor});
   }return result(400);
  }catch{return result(409)}finally{busy.delete(agent)}
 }
 return {call,async onDisposed(agent){const owned=[records.get(agent),phoneRecords.get(agent)];records.delete(agent);phoneRecords.delete(agent);await Promise.allSettled(owned.filter(Boolean).map(r=>r.fiber.dispose()))},async dispose(){disposed=true;const owned=[...records.values(),...phoneRecords.values()];records.clear();phoneRecords.clear();await Promise.allSettled(owned.map(r=>r.fiber.dispose()))}};
}
async function privateStartupToken(){
 if(process.env.AGCLIO_DSH_TEAM_STDIN!=="1")return null;delete process.env.AGCLIO_DSH_TEAM_STDIN;
 // Rust runtime-core consumes precisely the launch record and leaves this anonymous stdin pipe to the child.
 const length=Buffer.byteLength("AGCLIO_DSH_TEAM1 ")+64+1;
 return new Promise(resolve=>{let done=false;let timer;const stream=process.stdin;
  const finish=value=>{if(done)return;done=true;clearTimeout(timer);stream.off('readable',read);stream.off('end',end);stream.off('error',end);resolve(value)};
  const end=()=>finish(null);const read=()=>{const bytes=stream.read(length);if(bytes==null)return;const match=Buffer.from(bytes).toString('utf8').match(/^AGCLIO_DSH_TEAM1 ([0-9a-f]{64})\n$/);finish(match?.[1]??null)};
  timer=setTimeout(end,5000);stream.on('readable',read);stream.once('end',end);stream.once('error',end);read();
 });
}
// Returned only on the private native-host token channel; no config is read.
export function usageScopeProof(home){
 try {
  if(typeof home !== 'string'||!isAbsolute(home)||realpathSync(home)!==home)return null;
  const stat=statSync(home,{bigint:true});
  if(!stat.isDirectory())return null;
  return {home,identity:`${stat.dev}:${stat.ino}`};
 }catch{return null}
}
export async function apply(ctx){
 const token=await privateStartupToken();if(!token)return;
 const registry=ctx.agents;let loaded;
 const loadClient=()=>loaded??=import(pathToFileURL(createRequire(process.argv[1]).resolve('@deepseek-ai/dsh-mcp-client')).href);
 const ops=scopedOps(registry,async(agent,config)=>{const client=await loadClient();return await agent.ctx.plugin(client,client.Config(config))},token);
 ctx.on('agent/disposed',({agent})=>ops.onDisposed(agent));
 const route=ctx.webServer.register({kind:'exact',path:'/agclio/team-scope',auth:'required',handler:async(req,res,peer)=>{
  const answer=(code,body)=>{if(res.destroyed)return;res.writeHead(code,{'Content-Type':'application/json','Cache-Control':'no-store'});res.end(JSON.stringify(body))};
  if(!peer||req.method!=='POST')return answer(403,{ok:false});let size=0;const chunks=[];
  if(typeof req.headers['x-agclio-dsh-host-token']!=='string'||Buffer.byteLength(req.headers['x-agclio-dsh-host-token'])!==Buffer.byteLength(token)||!timingSafeEqual(Buffer.from(req.headers['x-agclio-dsh-host-token']),Buffer.from(token)))return answer(403,{ok:false});
  try{for await(const part of req){size+=part.length;if(size>65536)return answer(413,{ok:false});chunks.push(part)};const body=JSON.parse(Buffer.concat(chunks).toString('utf8'));if(body.action==='usage-scope'){const scope=usageScopeProof(process.env.DSH_HOME);return scope?answer(200,{ok:true,...scope}):answer(409,{ok:false})}if(body.action==='probe'){const c=await loadClient();if(typeof c.Config!=='function'||typeof c.apply!=='function')return answer(409,{ok:false})}const result=await ops.call(req.headers['x-agclio-dsh-host-token'],body,()=>!res.destroyed&&!peer.signal?.aborted);answer(result.code,result.body)}catch{answer(400,{ok:false})}
 }});
 ctx.effect(()=>async()=>{route();await ops.dispose()});
}
