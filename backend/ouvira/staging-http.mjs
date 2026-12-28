// Only called from the ephemeral PostgreSQL fixture. No external endpoint or account.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {randomBytes, randomUUID, createHmac} from 'node:crypto';
import {once} from 'node:events';
import {createServer} from 'node:net';
import {join, delimiter} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {exerciseAccess,exerciseClients} from './interop.mjs';

export async function exerciseRest({admin,host,port,dir,deps,bin,account,profile,first,windowsClient}) {
  const password=randomBytes(24).toString('hex'), secret=randomBytes(32).toString('hex');
  const other=randomUUID();
  await admin.query('insert into auth.users values ($1)',[other]);
  await admin.query(`create role fixture_gateway login noinherit password '${password}';
    grant authenticated,anon to fixture_gateway;
    create or replace function auth.uid() returns uuid language sql stable as $$
      select coalesce(nullif(current_setting('request.jwt.claim.sub',true),''),
        nullif(current_setting('request.jwt.claims',true),'')::jsonb->>'sub')::uuid $$;`);
  const listener=createServer().listen(0,host);
  await once(listener,'listening');
  const web=listener.address().port;
  await new Promise(resolve=>listener.close(resolve));
  const server=spawn(join(deps,'rest','postgrest.exe'),[],{
    cwd:dir,windowsHide:true,stdio:['ignore','ignore','pipe'],
    env:{SystemRoot:process.env.SystemRoot,USERPROFILE:process.env.USERPROFILE,APPDATA:process.env.APPDATA,
      LOCALAPPDATA:process.env.LOCALAPPDATA,TEMP:dir,TMP:dir,PATH:bin+delimiter+process.env.PATH,
      PGRST_DB_URI:`postgresql://fixture_gateway:${password}@${host}:${port}/postgres`,
      PGRST_DB_CHANNEL_ENABLED:'false',PGSSLMODE:'disable',GHCRTS:'-N1',
      PGRST_DB_ANON_ROLE:'anon',PGRST_DB_SCHEMAS:'public',PGRST_DB_POOL:'2',
      PGRST_SERVER_HOST:host,PGRST_SERVER_PORT:String(web),PGRST_JWT_SECRET:secret}
  });
  let diagnostic='';
  server.stderr.on('data',chunk=>{ diagnostic=(diagnostic+chunk).slice(-500).replaceAll(password,'***').replaceAll(secret,'***'); });
  const stopped=once(server,'exit');
  await once(server,'spawn');
  const url=`http://${host}:${web}/rpc/ouvira_`;
  function token(sub,{role='authenticated',seconds=90,key=secret}={}) {
    const part=v=>Buffer.from(JSON.stringify(v)).toString('base64url');
    const text=part({alg:'HS256',typ:'JWT'})+'.'+part({role,sub,exp:Math.floor(Date.now()/1000)+seconds});
    return text+'.'+createHmac('sha256',key).update(text).digest('base64url');
  }
  async function rpc(name,params={},who=account,status=200) {
    const response=await fetch(url+name,{method:'POST',redirect:'error',signal:AbortSignal.timeout(4000),
      headers:{'Content-Type':'application/json',...(who?{Authorization:'Bearer '+token(who)}:{})},
      body:JSON.stringify({p_profile:profile,p_device:first,...params})});
    const body=await response.json();
    assert.equal(response.status,status,name+' '+response.status+' '+(body.code||''));
    return body;
  }
  try {
    for(let i=0;i<80;i++) {
      if(server.exitCode!==null)throw Error('PostgREST saiu com código '+server.exitCode+' '+diagnostic);
      try {
        const r=await fetch(url+'profiles',{method:'POST',signal:AbortSignal.timeout(1000)});
        await r.text();
        if(r.status<500) break;
      }catch{}
      await delay(125);
    }
    const routes=[['org_list',{}],['collection_pull',{p_kind:'favorites'}],['event_list',{}],['connect_devices',{}]];
    await rpc('org_list',{},null,401);
    await rpc('org_create',{p_name:'Grupo de ensaio'});
    assert.equal((await rpc('org_list')).groups.length,1);
    assert.equal((await rpc('collection_pull',{p_kind:'favorites'})).version,1);
    assert.equal((await rpc('connect_presence',{p_enabled:true,p_platform:'web'})).enabled,true);
    await rpc('event_list');
    await rpc('connect_devices');
    for(const [name,args] of routes) await rpc(name,args,other,403);
    const temp=randomUUID();
    await admin.query("select set_config('request.jwt.claim.sub',$1,false)",[account]);
    await admin.query("select public.ouvira_register('Perfil',$1,$2,'Temporário')",[profile,temp]);
    const id=randomUUID();
    const command={p_device:temp,p_target:first,p_type:'next',p_command:id,p_payload:{},p_ttl_sec:15};
    assert.equal((await rpc('connect_send',command)).command.status,'pending');
    assert.equal((await rpc('connect_send',command)).deduplicated,true);
    const batch=await rpc('connect_poll');
    assert.deepEqual(batch.commands.map(c=>c.id),[id]);
    await rpc('connect_ack',{p_command:id,p_status:'executed',p_message:'Avançou'});
    assert.equal((await rpc('connect_status',{p_device:temp,p_command:id})).command.status,'executed');
    assert.equal((await rpc('connect_poll')).commands.length,0);
    await admin.query('select public.ouvira_revoke($1,$2)',[profile,temp]);
    for(const [name,args] of routes) await rpc(name,{...args,p_device:temp},account,403);
    await exerciseAccess({admin,base:`http://${host}:${web}`,token,account,other,profile,first,revoked:temp});
    await exerciseClients({admin,base:`http://${host}:${web}`,token,windowsClient});
  } finally {
    if(server.exitCode===null)server.kill();
    await stopped;
  }
}
