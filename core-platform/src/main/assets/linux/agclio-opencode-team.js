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
export default {id:'agclio.native.team',async setup(ctx){
 const channel=await getStartup();if(!channel)return;
 const rpc=async(body,signal)=>{const response=await fetch(channel.url,{method:'POST',headers:{'Content-Type':'application/json','x-agclio-provider-host':channel.token},body:JSON.stringify(body),redirect:'error',signal});if(!response.ok)throw new Error('Native team bridge unavailable');return response.status===202?{}:response.json()};
 try{return await installTeamTools(ctx,rpc)}catch{return undefined}
},async server(){return {}}};
