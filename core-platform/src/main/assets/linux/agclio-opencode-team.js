// Original Agclio native OpenCode V2 adapter. Only a process-private channel
// can authorize a native session; the model cannot supply its caller identity.
let startup;
function getStartup(){
 if(startup)return startup;
 startup=(async()=>{if(process.env.AGCLIO_OC_TEAM_STDIN!=="1")return null;
 const stream=process.stdin;return new Promise(resolve=>{let timer;let settled=false;let bytes=[];
 const finish=value=>{if(settled)return;settled=true;clearTimeout(timer);stream.off('readable',read);stream.off('end',end);stream.off('error',end);resolve(value)};
 const end=()=>finish(null);const read=()=>{for(let v;(v=stream.read(1))!==null;){bytes.push(v[0]);if(bytes.length>160)return finish(null);if(v[0]===10){const match=Buffer.from(bytes).toString('utf8').match(/^AGCLIO_OC_TEAM1 ([a-f0-9]{64}) (127\.0\.0\.1:\d+|\[::1\]:\d+)\n$/);bytes=[];return finish(match&&{token:match[1],url:`http://${match[2]}/api/mcp/team/provider`})}}};timer=setTimeout(end,5000);stream.on('readable',read);stream.once('end',end);stream.once('error',end);read()});})();return startup;
}
export async function installTeamTools(ctx, rpc){
 const catalog=await rpc({action:'catalog'});const definitions=Array.isArray(catalog.tools)?catalog.tools:[];
 if(!definitions.length)return;
 const visible=new Set(definitions.map(tool=>`agclio_team_${tool.name}`));
 const transform=await ctx.tool.transform(editor=>{for(const tool of definitions){const name=`agclio_team_${tool.name}`;if(editor.get(name))throw new Error('Native team tool collision');editor.add({name,description:tool.description,input:tool.inputSchema,execute:async(input,context)=>{
  if(typeof context.sessionID!=='string'||typeof context.id!=='string')throw new Error('Native team context is missing');
  const sessionId=context.sessionID,requestId=`${context.messageID}:${context.id}`;
  const allowed=await rpc({action:'catalog',sessionId},context.signal);if(!allowed.tools?.some(x=>x.name===tool.name))throw new Error('Native team actor is not enrolled');
  await ctx.permission.assert({sessionID:sessionId,agent:context.agent,source:{type:'tool',messageID:context.messageID,id:context.id},action:name,resources:[sessionId],save:[sessionId]});
  const cancel=()=>{void rpc({action:'cancel',sessionId,requestId}).catch(()=>{})};context.signal?.addEventListener('abort',cancel,{once:true});
  try{const reply=await rpc({action:'call',sessionId,requestId,name:tool.name,arguments:input},context.signal);if(reply.error||reply.result?.isError)throw new Error(reply.result?.content?.filter(x=>x.type==='text').map(x=>x.text).join('\n')||'Native team call failed');return {content:reply.result?.content?.filter(x=>x.type==='text').map(x=>x.text).join('\n')??''}}finally{context.signal?.removeEventListener('abort',cancel)}
 }})}});
 let hook;try{hook=await ctx.session.hook('context',async event=>{let granted=new Set();try{const result=await rpc({action:'catalog',sessionId:event.sessionID});granted=new Set((result.tools??[]).map(t=>`agclio_team_${t.name}`))}catch{}for(const name of visible)if(!granted.has(name))delete event.tools[name]});await rpc({action:'register',directory:ctx.location.directory});}catch(error){await hook?.dispose();await transform.dispose();throw error}return async()=>{await hook.dispose();await transform.dispose()};
}
// Device tools use the actual OpenCode tool context and native cancellation signal.
// Schema refresh is opportunistic at native prompt admission, never another CLI probe.
export function phoneContent(reply){
 const result=reply?.result;
 if(!result||!Array.isArray(result.content)||!result.content.length)throw new Error('Device unavailable or outcome unconfirmed. Stop and do not replay.');
 if(result.isError)throw new Error(result.content.filter(x=>x.type==='text').map(x=>x.text).join('\n')||'Device call failed. Stop and do not replay.');
 return result.content.map(part=>{
  if(part.type==='text'&&typeof part.text==='string')return {type:'text',text:part.text};
  if(part.type==='inputImage'&&typeof part.imageUrl==='string'){
   const image=part.imageUrl.match(/^data:(image\/[a-z0-9.+-]+);base64,/i);
   if(image)return {type:'file',uri:part.imageUrl,mime:image[1]};
  }
  throw new Error('Invalid native device result. Stop and do not replay.');
 });
}
// Exact AndroidAutomationMcpPreset identity, not a prefix or tool-name whitelist.
export function appPhoneMcpNames(rows){
 const normalized=name=>name.replace(/[^a-zA-Z0-9_-]/g,'_');
 const namespaces=new Map();for(const [name] of rows){const n=normalized(name);namespaces.set(n,(namespaces.get(n)??0)+1)}
 return rows.flatMap(([name,config])=>{
  if(!/^(?:android_automation_mcp|agclio_android_(?:auto|automation_mcp)_[a-f0-9]{12})$/.test(name)||config?.type!=='remote'||typeof config.url!=='string'||!/^http:\/\/127\.0\.0\.1:[1-9][0-9]{0,4}\/android$/.test(config.url))return [];
  const headers=Object.entries(config.headers??{});
  if(headers.length!==1||headers[0][0].toLowerCase()!=='x-device-id'||typeof headers[0][1]!=='string'||headers[0][1].length<=5)return [];
  const n=normalized(name);return namespaces.get(n)===1?[n]:[];
 });
}
// The same native ToolContext owns the mutation, its actual destination
// permission and optional native inventory refresh. No model-supplied scope.
export async function executeExtension(ctx,rpc,name,input,context,ids){
 const directory=ctx.location?.directory, signal=context.signal;
 if(typeof directory!=='string'||!directory.startsWith('/'))throw new Error('Native extension location is missing');
 const source={type:'tool',messageID:ids.messageId,id:ids.callId};
 const assertPermission=(action,resources)=>ctx.permission.assert({sessionID:ids.sessionId,agent:context.agent,source,action,resources,save:resources});
 signal?.throwIfAborted();
 await assertPermission(name,[directory]);
 signal?.throwIfAborted();
 const cancel=()=>{void rpc({action:'extension-cancel',...ids}).catch(()=>{})};
 signal?.addEventListener('abort',cancel,{once:true});
 const invoke=async(action,extra={})=>{
   const reply=await rpc({action,...ids,directory,...extra},signal);
   const result=reply?.result;
   if(!result||result.success!==true)throw new Error(result?.error||'Native extension outcome unconfirmed. Inspect before retrying.');
   return result;
 };
 const validId=id=>typeof id==='string'&&id.length<=64&&/^[a-zA-Z0-9][a-zA-Z0-9._-]*$/.test(id);
 try{
   if(input?.action==='read'){
     if(!validId(input.id))throw new Error('Invalid workspace Skill ID');
     await assertPermission('skill',[input.id]);signal?.throwIfAborted();
   }
   let approvedId;
   if(input?.action==='install'){
     const preview=await invoke('extension-preview',{arguments:input});
     const id=preview.skills?.length===1?preview.skills[0].id:null;
     if(!validId(id))throw new Error('Native Skill destination was not resolved');
     // Native edit rules use location-relative resources. The archive core
     // publishes only SKILL.md plus its app-owned source receipt for text input.
     await assertPermission('edit',[`.agents/skills/${id}/SKILL.md`,`.agents/skills/${id}/.agclio-local-source.json`]);
     signal?.throwIfAborted();approvedId=id;
   }
   let result=await invoke('extension-call',{arguments:input,approvedId});
   if(input?.action==='install'&&result.installed?.length===1&&result.installed[0]===approvedId){
     try{
       await ctx.skill.reload();
       signal?.throwIfAborted();
       const native=await ctx.skill.list();
       signal?.throwIfAborted();
       if(Array.isArray(native.data)&&native.location?.directory===directory){
         const skills=native.data.filter(row=>row.id===approvedId).map(row=>({id:row.id,path:row.path}));
         if(skills.length===1&&skills[0].path===`${directory.replace(/\/$/,'')}/.agents/skills/${approvedId}/SKILL.md`){
           result=await invoke('extension-confirm',{receiptId:result.receiptId,inventory:{directory,skills}});
         }
       }
     }catch(error){signal?.throwIfAborted();/* installed, native refresh unconfirmed */}
   }
   signal?.throwIfAborted();
   return {content:JSON.stringify(result)};
 }finally{signal?.removeEventListener('abort',cancel)}
}
export async function installPhoneTools(ctx,rpc){
 const discoveryName=name=>name==='agclio_phone'||name==='agclio_browser_discover';
 const nameOf=tool=>tool.capability==='extension'||(tool.capability==='phone'&&tool.name==='agclio_phone')||(tool.capability==='browser'&&tool.name==='agclio_browser_discover')?tool.name:`agclio_${tool.capability}_${tool.name}`;
 const effectiveName=(server,tool)=>`${server}_${tool.replace(/[^a-zA-Z0-9_-]/g,'_')}`;
 let legacyNames=[],androidLocal=false;
 const catalog=async sessionId=>{try{
  const result=await rpc({action:'phone-catalog',sessionId,directory:ctx.location?.directory});
  // The private catalog identifies the real Android owner independently of socket/tool readiness.
  if(result.androidLocal===true)androidLocal=true;
  const actual=(rows,capability)=>Array.isArray(rows)?rows.filter(t=>typeof t.name==='string'&&typeof t.description==='string'&&t.inputSchema&&typeof t.inputSchema==='object').map(t=>({...t,capability})):[];
  return [...actual(result.tools,'phone'),...actual(result.browserTools,'browser'),...actual(result.extensionTools,'extension')];
 }catch(error){return error?.status===401||error?.status===403?[]:null}};
 let definitions=(await catalog())??[], signature=JSON.stringify(definitions), refresh=Promise.resolve();
 let registered=new Set();
 const transform=await ctx.tool.transform(editor=>{
  const owned=new Set();
  for(const tool of definitions){
   const name=nameOf(tool);if(editor.get(name))continue;
   editor.add({name,description:tool.description,input:tool.inputSchema,options:{codemode:false},execute:async(input,context)=>{
    if(typeof context.sessionID!=='string'||typeof context.messageID!=='string'||typeof context.id!=='string'||context.automation)throw new Error('Native device context is missing');
    const ids={sessionId:context.sessionID,messageId:context.messageID,callId:context.id};
    if(tool.capability==='extension')return executeExtension(ctx,rpc,name,input,context,ids);
    const signal=context.signal;signal?.throwIfAborted();
    await ctx.permission.assert({sessionID:ids.sessionId,agent:context.agent,source:{type:'tool',messageID:ids.messageId,id:ids.callId},action:name,resources:[ids.sessionId],save:[ids.sessionId]});
    signal?.throwIfAborted();
    const cancel=()=>{void rpc({action:`${tool.capability}-cancel`,...ids}).catch(()=>{})};
    signal?.addEventListener('abort',cancel,{once:true});
    try{return {content:phoneContent(await rpc({action:`${tool.capability}-call`,...ids,name:tool.name,arguments:input},signal))}}
    finally{signal?.removeEventListener('abort',cancel)}
   }});owned.add(name);
  }
  registered=owned;
 });
 let promptHook,contextHook,legacyObserver;
 try{
  // Retire exact APP-owned legacy servers in Android's effective native inventory.
  // The native transform owns a runtime location, not saved config or user servers.
  // Without an Android owner receipt keep the existing remote behavior.
  let legacyAndroidApplied=androidLocal;
  try{legacyObserver=await ctx.mcp.transform(editor=>{
   legacyNames=appPhoneMcpNames(editor.list());
   if(androidLocal)for(const name of legacyNames)editor.remove(name);
  })}catch{legacyNames=[]}
  promptHook=await ctx.session.hook('prompt',async event=>{
   const next=await catalog(event.sessionID);
   // If initialization could not read the owner, reconcile once when the existing
   // prompt admission learns it; device catalog can still be empty.
   // OpenCode snapshots executable tools before the context hook; additions must
   // therefore be loaded through its native transform/reload, not fake hook rows.
   refresh=refresh.catch(()=>{}).then(async()=>{
    if(androidLocal&&!legacyAndroidApplied&&legacyObserver){
     await ctx.mcp.reload();legacyAndroidApplied=true;
    }
    if(!next?.length)return;
    const nextSignature=JSON.stringify(next);if(nextSignature===signature)return;
    definitions=next;
    await ctx.tool.reload();signature=nextSignature;
   });
   try{await refresh}catch{/* normal prompts still run */}
  });
  contextHook=await ctx.session.hook('context',async event=>{
   const current=await catalog(event.sessionID);
   if(current===null){
    // A failed inventory read is not an empty native catalog. Keep only the
    // actual, already registered discovery tools of this Android-owned process.
    // They still validate every ToolContext and permission/owner at invocation.
    for(const name of registered)if(!androidLocal||!discoveryName(name))delete event.tools[name];
    return;
   }
   const allowed=new Set(current.map(nameOf));
   for(const name of registered)if(!allowed.has(name))delete event.tools[name];
   // The Android transform removed the exact MCP registration itself. Never use
   // name-prefix filtering for unrelated tools on this owner.
   if(androidLocal&&legacyAndroidApplied)return;
   // Compatibility for non-Android owners: retain the previous same-session
   // deduplication only when a real native tool is visible.
   for(const tool of current){
    // The unowned development-browser MCP remains compatible until its own native owner binding.
    if(tool.capability!=='phone')continue;
    if(!registered.has(nameOf(tool))||!Object.hasOwn(event.tools,nameOf(tool)))continue;
    for(const server of legacyNames)delete event.tools[effectiveName(server,tool.name)];
   }
  });
 }catch(error){await promptHook?.dispose();await contextHook?.dispose();await legacyObserver?.dispose();await transform.dispose();throw error}
 return async()=>{await promptHook.dispose();await contextHook.dispose();await legacyObserver?.dispose();await transform.dispose()};
}
export default {id:'agclio.native.team',async setup(ctx){
 const channel=await getStartup();if(!channel)return;
 const rpc=async(body,signal)=>{const response=await fetch(channel.url,{method:'POST',headers:{'Content-Type':'application/json','x-agclio-provider-host':channel.token},body:JSON.stringify(body),redirect:'error',signal});if(!response.ok)throw Object.assign(new Error('Native team bridge unavailable'),{status:response.status});return response.status===202?{}:response.json()};
 const disposers=[];
 try{const dispose=await installTeamTools(ctx,rpc);if(dispose)disposers.push(dispose)}catch{}
 try{const dispose=await installPhoneTools(ctx,rpc);if(dispose)disposers.push(dispose)}catch{}
 return async()=>{await Promise.allSettled(disposers.map(dispose=>dispose()))};
},async server(){return {}}};
