// Run with Node 24 and a separate directory with node_modules/pg and
// node_modules/@embedded-postgres/windows-x64. Never accepts a connection URL.
import assert from 'node:assert/strict';
import test from 'node:test';
import { createRequire } from 'node:module';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { createServer } from 'node:net';
import { randomUUID, randomBytes } from 'node:crypto';
import { validateQueueDocument } from '../../clients/web/src/sync-contract.mjs';
import { OuviraSyncClient, createMemoryStorage } from '../../clients/web/src/sync-client.mjs';
import { exerciseRest } from './staging-http.mjs';
import { exerciseRaces } from './races.mjs';
import { buildWindows } from './interop.mjs';

const deps = resolve(process.argv[2] || '.');
const { Client } = createRequire(join(deps, 'package.json'))('pg');
const bin = join(deps, 'node_modules/@embedded-postgres/windows-x64/native/bin');
const dir = mkdtempSync(join(tmpdir(),'ouvira-postgres-'));
const host = '127.0.0.1', user = 'ouvira_fixture', password = randomBytes(24).toString('hex');
const data = join(dir,'db'), pw = join(dir,'pw');
// Compila enquanto as corridas são testadas. A falha aparece no teste que usa o cliente.
const windowsClient = process.argv.includes('--http') ? buildWindows(dir) : null;
windowsClient?.catch(()=>{});
const clients = [];
let running = false;
function tool(name, ...args) {
  // A background postgres process must not inherit a pipe awaited by execFileSync.
  execFileSync(join(bin,name+'.exe'),args,{cwd:dir,windowsHide:true,timeout:60000,stdio:'ignore'});
}
const port = await new Promise((resolve,reject)=>{
  const s = createServer();
  s.once('error',reject);
  s.listen(0,host,()=>{const port=s.address().port; s.close(()=>resolve(port));});
});
const one = async (c,sql,params=[]) => (await c.query(sql,params)).rows[0].value;
const register = (c,device,profile=null) => one(c,"select public.ouvira_register('Piloto',$1,$2,'Desktop') as value",[profile,device]);
const account=randomUUID(), first=randomUUID(), second=randomUUID(), item=randomUUID();
const queue={kind:'queue',name:'Ensaio',current:2,positionMs:7000,shuffle:false,repeat:1,
  items:['A','B','A'].map(title=>({id:randomUUID(),title,artist:'Grupo',album:'Teste',durationMs:124000}))};
let profile;
const push = (client,device,op,id,base,body=queue) =>
  one(client,'select public.ouvira_push($1,$2,$3,$4,$5,$6,false) as value',[profile,device,op,id,base,body]);
try {
  writeFileSync(pw,password+'\n',{mode:0o600});
  tool('initdb','-D',data,'--locale=C','-E','UTF8','-U',user,'--pwfile='+pw,'--auth=scram-sha-256');
  rmSync(pw);
  tool('pg_ctl','-D',data,'-l',join(dir,'postgres.log'),'-o','-h '+host+' -p '+port+' -c shared_buffers=16MB -c max_connections=12','-w','start');
  running=true;
  for(let i=0;i<5;i++) {
    const c=new Client({host,port,user,password,database:'postgres',ssl:false,statement_timeout:10000});
    await c.connect();
    clients.push(c);
  }
  const [admin,a,b,c,d]=clients;
  await admin.query("create role anon; create role authenticated; create role service_role bypassrls; create schema auth; create table auth.users (id uuid primary key); create function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub',true),'')::uuid $$; grant usage on schema auth,public to authenticated;");
  await admin.query('insert into auth.users values ($1)',[account]);
  for (const file of ['001_access.sql','002_sync.sql','003_organizations.sql','004_collection.sql','005_connect.sql','006_events.sql','007_pilot.sql','008_shares.sql'])
    await admin.query(readFileSync(new URL(file,import.meta.url),'utf8'));
  for(const client of [a,b,c,d]) {
    await client.query('set role authenticated');
    await client.query("select set_config('request.jwt.claim.sub',$1,false)",[account]);
  }
  await test('Registro concorrente usa um único perfil para o mesmo vínculo',async ()=>{
    const replies=await Promise.all([a,b,c,d].map(db=>register(db,first)));
    profile=replies[0].profile.id;
    assert.ok(replies.every(r=>r.profile.id===profile));
    assert.equal((await one(admin,'select count(*)::int as value from ouvira.profiles')),1);
    await register(b,second,profile);
  });
  await test('Envios concorrentes com mesma operação recebem o mesmo recibo',async ()=>{
    assert.equal(validateQueueDocument(queue).ok,true);
    const op=randomUUID();
    const replies=await Promise.all([a,b,c,d].map(db=>push(db,first,op,item,0)));
    assert.ok(replies.every(r=>r.status==='applied' && r.document.seq===1));
    assert.deepEqual(replies[0].document.body,queue);
  });
  await test('Duas edições simultâneas preservam o vencedor e sinalizam o conflito',async ()=>{
    const replies=await Promise.all([push(a,first,randomUUID(),item,1),push(b,second,randomUUID(),item,1,{...queue,name:'Alternativa'})]);
    assert.deepEqual(replies.map(r=>r.status).sort(),['applied','conflict']);
    assert.deepEqual(replies[0].document,replies[1].document);
  });
  await test('Sessenta envios de quatro conexões não deixam lacunas entre páginas',async ()=>{
    const writers=[a,b,c,d];
    await Promise.all(writers.map(async (db,i)=>{
      for(let j=0;j<15;j++)await push(db,i%2?second:first,randomUUID(),randomUUID(),0);
    }));
    let cursor=2;
    const seen=[];
    do {
      const res=await one(b,'select public.ouvira_pull($1,$2,$3) as value',[profile,second,cursor]);
      seen.push(...res.documents.map(row=>row.seq));
      assert.ok(res.cursor>cursor);
      cursor=res.cursor;
      if(!res.more)break;
    } while(cursor<62);
    assert.deepEqual(seen,Array.from({length:60},(_,i)=>i+3));
  });
  await test('Revogação pendente impede o próximo envio do aparelho',async ()=>{
    await a.query('begin');
    try {
      await one(a,'select public.ouvira_revoke($1,$2) as value',[profile,second]);
      const blocked=assert.rejects(push(b,second,randomUUID(),randomUUID(),0),{code:'42501'});
      await a.query('commit');
      await blocked;
    } finally {await a.query('rollback');}
    assert.equal((await one(c,'select public.ouvira_pull($1,$2,62) as value',[profile,first])).cursor,62);
  });
  await test('Cliente Web envia e recupera a fila pelo contrato SQL com outra instalação',async ()=>{
    const methods = {
      ouvira_register:['p_name','p_profile','p_device','p_label'],
      ouvira_profiles:[], ouvira_devices:['p_profile'], ouvira_pull:['p_profile','p_device','p_after'],
      ouvira_push:['p_profile','p_device','p_op','p_id','p_base','p_body','p_deleted']
    };
    // Use the actual RPCs with named parameters. Only Auth and the HTTP layer are simulated.
    function client(db) {
      return new OuviraSyncClient({
        config:{supabaseUrl:'https://fixture.invalid',supabaseAnonKey:'sb_publishable_ouvira_fixture'},
        sessionStore:createMemoryStorage(),
        fetchImpl:async (url,opts)=>{
          const {pathname}=new URL(url);
          if(pathname==='/auth/v1/token')return Response.json({user:{id:account,email:'local@example.invalid'},
            access_token:'fixture-access',refresh_token:'fixture-refresh',expires_in:3600});
          const method=pathname.split('/').at(-1);
          assert.ok(Object.hasOwn(methods,method));
          const args=JSON.parse(opts.body), names=methods[method];
          assert.deepEqual(Object.keys(args).sort(),[...names].sort());
          const vars=names.map((n,i)=>n+' => $'+(i+1));
          const sql='select public.'+method+'('+vars.join(',')+') as value';
          return Response.json(await one(db,sql,names.map(n=>args[n])));
        },
      });
    }
    const phone=client(c),pc=client(d);
    for(const device of [phone,pc])await device.signInWithPassword('local@example.invalid','fixture-password');
    const created=await phone.registerDevice({profileId:null,profileName:'Perfil Web',deviceLabel:'Telefone'});
    await pc.registerDevice({profileId:created.profile.id,profileName:'Perfil Web',deviceLabel:'Computador'});
    await phone.pushQueueDocument({body:queue});
    const result=await pc.pull();
    assert.deepEqual(result.documents[0].body,queue);
    assert.equal(result.documents.length,1);
  });
  await test('Dois aparelhos disputam a mesma versão de favoritos sem sobrescrever a edição vencedora',async ()=>{
    const device=randomUUID();
    await register(b,device,profile);
    const write=(db,id,title)=>one(db,"select public.ouvira_collection_push($1,$2,'favorites',$3,0,$4) as value",
      [profile,id,randomUUID(),{items:[{title,artist:'Grupo',album:'Teste',durationMs:10000}]}]);
    const results=await Promise.all([write(a,first,'Um'),write(b,device,'Dois')]);
    assert.deepEqual(results.map(r=>r.status).sort(),['applied','conflict']);
  });
  await test('Um convite de festa de uso único admite apenas um participante concorrente',async ()=>{
    const room=await one(a,"select public.ouvira_event_create($1,$2,'Festa',p_max_uses=>1) as value",[profile,first]);
    const joinRoom=async db=>{
      const device=randomUUID(), guest=await register(db,device);
      return one(db,'select public.ouvira_event_join($1,$2,$3) as value',[guest.profile.id,device,room.invite.code]);
    };
    const results=await Promise.allSettled([joinRoom(b),joinRoom(c)]);
    assert.equal(results.filter(r=>r.status==='fulfilled').length,1);
    assert.equal(results.find(r=>r.status==='rejected').reason.code,'22023');
  });
  await exerciseRaces({clients,one,register,account});
  if(process.argv.includes('--http')) await test('PostgREST real isola perfis e bloqueia o aparelho revogado nas quatro frentes',()=>
    exerciseRest({admin,host,port,dir,deps,bin,account,profile,first,windowsClient}));
  await test('Recuperação em uma cópia física isolada do cluster de teste',async ()=>{
    const query='select count(*)::int as value from ouvira.profiles';
    const expected=await one(admin,query);
    await Promise.all(clients.splice(0).map(c=>c.end()));
    tool('pg_ctl','-D',data,'-m','fast','-w','stop');
    running=false;
    const {cpSync}=await import('node:fs');
    const copy=join(dir,'recovered');
    cpSync(data,copy,{recursive:true});
    tool('pg_ctl','-D',copy,'-l',join(dir,'recovered.log'),'-o','-h '+host+' -p '+port+' -c shared_buffers=16MB -c max_connections=12','-w','start');
    try {
      const check=new Client({host,port,user,password,database:'postgres',ssl:false,statement_timeout:10000});
      await check.connect();
      try {
        assert.equal(await one(check,query),expected);
        assert.deepEqual(await one(check,'select public.ouvira_profiles() as value').catch(e=>e.code),'42501');
        await check.query("select set_config('request.jwt.claim.sub',$1,false)",[account]);
        const page=await one(check,'select public.ouvira_pull($1,$2,0) as value',[profile,first]);
        assert.ok(page.documents.length>0);
        await assert.rejects(one(check,'select public.ouvira_pull($1,$2,0) as value',[profile,second]),{code:'42501'});
      } finally {await check.end();}
    } finally {tool('pg_ctl','-D',copy,'-m','fast','-w','stop');}
  });
} finally {
  await Promise.allSettled([windowsClient,...clients.map(c=>c.end())]);
  if(running)tool('pg_ctl','-D',data,'-m','fast','-w','stop');
  rmSync(dir,{recursive:true,force:true,maxRetries:3});
}
