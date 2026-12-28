// Controle de acesso e interoperabilidade pelo PostgREST real. Só é chamado por staging-http.mjs.
// O Auth é simulado: os tokens são assinados aqui, com o segredo descartável do ensaio.
import assert from 'node:assert/strict';
import {execFile,spawn} from 'node:child_process';
import {randomBytes,randomUUID} from 'node:crypto';
import {once} from 'node:events';
import {mkdirSync,writeFileSync} from 'node:fs';
import {dirname,join} from 'node:path';
import {createInterface} from 'node:readline';
import {setTimeout as delay} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {promisify} from 'node:util';
import {OuviraSyncClient,createMemoryStorage} from '../../clients/web/src/sync-client.mjs';
import {OuviraCloudRemoteClient} from '../../clients/web/src/cloud-remote.mjs';
import {OuviraGroupShareClient} from '../../clients/web/src/group-share.mjs';

const origin='https://fixture.invalid', key='sb_publishable_ouvira_fixture';

async function post(base,name,body,bearer,headers={}) {
  const res=await fetch(`${base}/rpc/${name}`,{method:'POST',redirect:'error',signal:AbortSignal.timeout(4000),
    headers:{'Content-Type':'application/json',...(bearer?{Authorization:'Bearer '+bearer}:{}),...headers},body:JSON.stringify(body)});
  return {status:res.status,body:await res.json().catch(()=>null)};
}

/** Todas as RPC publicadas, lidas do catálogo: uma função nova entra na conferência sem mudar este arquivo. */
export async function exerciseAccess({admin,base,token,account,other,profile,first,revoked}) {
  const {rows}=await admin.query(`select p.proname as name, p.proargnames[1:p.pronargs] as args from pg_proc p
    where p.pronamespace='public'::regnamespace and p.proname like 'ouvira\\_%' order by 1`);
  assert.equal(rows.length,42);
  // Estas quatro não recebem o aparelho de quem chama. As demais exigem perfil próprio e vínculo ativo.
  const own=['ouvira_profiles','ouvira_register','ouvira_devices','ouvira_revoke'];
  const mine=token(account), stranger=token(other);
  const sibling=(await post(base,'ouvira_register',{p_name:'Outro perfil',p_profile:null,p_device:randomUUID(),p_label:'Outro'},mine)).body.profile.id;
  const cases=[
    ['outra conta',stranger,profile,first],['aparelho revogado',mine,profile,revoked],['aparelho desconhecido',mine,profile,randomUUID()],
    ['aparelho de outro perfil da conta',mine,sibling,first],['perfil inexistente',mine,randomUUID(),first]];
  for(const {name,args} of rows) {
    const body=(p,d)=>Object.fromEntries((args||[]).map(a=>[a,a==='p_profile'?p:a==='p_device'?d:a==='p_role'?'MEMBER':null]));
    assert.equal((await post(base,name,body(profile,first))).status,401,name+' anônimo');
    if(own.includes(name)) continue;
    assert.ok(args.includes('p_profile') && args.includes('p_device'),name+' sem perfil ou aparelho');
    for(const [label,bearer,p,d] of cases) {
      const res=await post(base,name,body(p,d),bearer);
      assert.deepEqual([res.status,res.body?.code],[403,'42501'],`${name}: ${label}`);
    }
  }
  // Perfil alheio e perfil inexistente têm a mesma resposta.
  for(const [name,extra] of [['ouvira_devices',{}],['ouvira_revoke',{p_device:first}],['ouvira_register',{p_name:'X',p_device:randomUUID(),p_label:'X'}]]) {
    const [real,fake]=[await post(base,name,{...extra,p_profile:profile},stranger),await post(base,name,{...extra,p_profile:randomUUID()},stranger)];
    assert.equal(real.status,403,name);
    assert.deepEqual(real,fake,name);
  }
  assert.equal((await post(base,'ouvira_register',{p_name:'X',p_profile:profile,p_device:revoked,p_label:'X'},mine)).status,403,'aparelho revogado não volta');

  // Tokens que o PostgREST não pode aceitar.
  const bad=[token(account,{seconds:-120}),token(account,{key:randomBytes(32).toString('hex')}),mine.slice(0,-3)+'AAA','x.y.z'];
  for(const bearer of bad) assert.equal((await post(base,'ouvira_profiles',{},bearer)).status,401);
  for(const role of ['service_role','ouvira_fixture'])
    assert.ok([401,403].includes((await post(base,'ouvira_profiles',{},token(account,{role}))).status),role);
  // Nem tabelas nem funções internas têm rota.
  assert.equal((await post(base,'decide_at',{},mine)).status,404);
  assert.equal((await post(base,'create_group',{actor:profile,title:'X'},mine,{'Content-Profile':'ouvira'})).status,406);
  for(const schema of ['public','ouvira']) {
    const res=await fetch(`${base}/profiles`,{headers:{Authorization:'Bearer '+mine,'Accept-Profile':schema},signal:AbortSignal.timeout(4000)});
    await res.text();
    assert.equal(res.status,schema==='public'?404:406);
  }
}

/** Compila o cliente Windows do repositório em pasta temporária, sem tocar em bin ou obj do projeto. Devolve o executável. */
export async function buildWindows(dir) {
  const work=join(dir,'windows-client');
  mkdirSync(work);
  const from=p=>fileURLToPath(new URL(p,import.meta.url));
  writeFileSync(join(work,'Client.csproj'),`<Project Sdk="Microsoft.NET.Sdk"><PropertyGroup><OutputType>Exe</OutputType>
    <TargetFramework>net10.0</TargetFramework><ImplicitUsings>enable</ImplicitUsings><Nullable>enable</Nullable></PropertyGroup>
    <ItemGroup><Compile Include="${from('WindowsInterop.cs')}" /><Compile Include="${from('../../clients/windows/Ouvira.Windows.Core/')}*.cs" /></ItemGroup></Project>`);
  try {
    await promisify(execFile)('dotnet',['build','-c','Release','-v','q','--nologo','-o',join(work,'out')],
      {cwd:work,windowsHide:true,timeout:120000,env:{...process.env,DOTNET_CLI_TELEMETRY_OPTOUT:'1',MSBUILDDISABLENODEREUSE:'1'}});
  } catch(e) {throw Error('Cliente Windows não compilou: '+String(e.stdout||e.message).slice(0,1500));}
  return join(work,'out','Client.dll');
}

/** Recebe e devolve uma linha JSON por passo. */
async function openWindows({program,base,bearer,user}) {
  const child=spawn('dotnet',[program],{cwd:dirname(program),windowsHide:true,stdio:['pipe','pipe','inherit']});
  const exited=once(child,'exit'), lines=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  const step=async(name,args={})=>{
    child.stdin.write(JSON.stringify({step:name,...args})+'\n');
    const line=await Promise.race([lines.next(),delay(20000,null,{ref:false})]);
    if(!line || line.done) throw Error('Cliente Windows sem resposta em '+name);
    return JSON.parse(line.value);
  };
  await step('open',{base,origin,key,bearer,user});
  return {step,close:async()=>{child.stdin.end(); await Promise.race([exited,delay(5000,null,{ref:false})]); if(child.exitCode===null) child.kill(); await exited;}};
}

/** Web e Windows usam o código real dos clientes. Android é representado pelos corpos JSON que o app envia. */
export async function exerciseClients({admin,base,token,windowsClient}) {
  const user=randomUUID(), friend=randomUUID();
  await admin.query('insert into auth.users values ($1),($2)',[user,friend]);
  async function web(sub,label,profileId=null) {
    const client=new OuviraSyncClient({config:{supabaseUrl:origin,supabaseAnonKey:key},sessionStore:createMemoryStorage(),
      fetchImpl:async(url,opts)=>{
        const path=new URL(url).pathname;
        if(path==='/auth/v1/token') return Response.json({user:{id:sub,email:'local@example.invalid'},
          access_token:token(sub,{seconds:600}),refresh_token:'fixture-refresh',expires_in:600});
        assert.ok(path.startsWith('/rest/v1/'),path);
        return fetch(base+path.slice('/rest/v1'.length),opts);
      }});
    await client.signInWithPassword('local@example.invalid','fixture-password');
    const made=await client.registerDevice({profileId,profileName:'Ensaio',deviceLabel:label});
    return {client,profile:made.profile.id};
  }
  const queue=(name,positionMs)=>({kind:'queue',name,current:2,positionMs,shuffle:false,repeat:1,
    items:['Canção','B','Canção'].map(title=>({id:randomUUID(),title,artist:'Grupo',album:'Teste',durationMs:124000}))});
  const {client:pc,profile}=await web(user,'Web');
  const phone={p_profile:profile,p_device:randomUUID()};
  const android=async(name,params={},status=200)=>{
    const res=await post(base,'ouvira_'+name,{...phone,...params},token(user));
    assert.equal(res.status,status,`Android ${name}: ${res.body?.code||''}`);
    return res.body;
  };
  await android('register',{p_name:'Ensaio',p_label:'Android'});
  const windows=await openWindows({program:await windowsClient,base,bearer:token(user,{seconds:600}),user});
  try {
    const link=await windows.step('link',{profile});
    assert.equal(link.name,'Ensaio');
    assert.deepEqual((await pc.listDevices()).devices.map(d=>d.label).sort(),['Android','Web','Windows']);

    // Fila: Web → Windows → Android, com repetição, acento e posição; depois um conflito visto pelos dois lados.
    const body=queue('Viagem',7000), id=randomUUID();
    await pc.pushQueueDocument({body,docId:id});
    assert.deepEqual((await windows.step('pull')).documents,[{id,version:1,body}]);
    const edited={...body,name:'No computador',positionMs:9000};
    assert.equal((await windows.step('push',{id,base:1,body:edited})).status,'applied');
    assert.deepEqual((await android('pull',{p_after:0})).documents.map(d=>[d.version,d.body]),[[2,edited]]);
    const late=await android('push',{p_id:id,p_op:randomUUID(),p_base:1,p_deleted:false,p_body:{...body,name:'Atrasada'}});
    assert.deepEqual([late.status,late.document.body],['conflict',edited]);

    // Connect: Windows controla a Web e Android controla a Web. A Web executa cada comando uma vez.
    const ran=[];
    const host=new OuviraCloudRemoteClient({syncClient:pc,platform:'web',isForegroundFn:()=>true,
      timerApi:{setTimeout:()=>0,clearTimeout(){},setInterval:()=>0,clearInterval(){}},
      getPlaybackState:()=>({playing:true,title:'Canção',queueSize:3,currentIndex:ran.length}),
      onExecuteCommand:async c=>{ran.push(c.type); return {status:'executed',message:'Executado.'};}});
    await host.setHostEnabled(true);
    const control=windows.step('control',{target:pc.getPublicSnapshot().activeDeviceId});
    for(let i=0;i<40 && !ran.length;i++) {await host.pollHostCommands(); await delay(100);}
    assert.equal((await control).status,'executed');
    const seek={p_target:pc.getPublicSnapshot().activeDeviceId,p_command:randomUUID(),p_type:'seek',p_payload:{positionMs:1500},p_ttl_sec:30};
    await android('connect_send',seek);
    assert.equal((await android('connect_send',seek)).deduplicated,true);
    await host.pollHostCommands(); await host.pollHostCommands();
    assert.deepEqual(ran,['next','seek']);
    assert.equal((await android('connect_status',{p_command:seek.p_command})).command.status,'executed');
    const seen=(await android('connect_devices')).devices.find(d=>d.id===seek.p_target);
    assert.deepEqual([seen.online,seen.platform,seen.state.title,seen.state.currentIndex],[true,'web','Canção',2]);

    // Grupo: outra conta publica pela Web; Windows abre e não pode remover. Sair do grupo corta o acesso.
    const {client:guest,profile:owner}=await web(friend,'Web');
    const as=async(name,params)=>{
      const res=await post(base,'ouvira_'+name,{p_profile:owner,p_device:guest.getPublicSnapshot().activeDeviceId,...params},token(friend));
      assert.equal(res.status,200,name+' '+res.body?.code);
      return res.body;
    };
    const group=(await as('org_create',{p_name:'Amigos'})).id;
    const {code}=await as('org_invite',{p_group:group,p_role:'MEMBER'});
    await android('org_accept',{p_code:code});
    const shares=new OuviraGroupShareClient({syncClient:guest});
    await shares.listGroups();
    const items=body.items.map(({id:_,...rest})=>rest);
    const share=await shares.publishShare({groupId:group,name:'Viagem',body:{items},confirmed:true});
    const opened=await windows.step('share',{group,id:share.id});
    assert.deepEqual(opened,{name:'Viagem',mine:false,canRemove:false,items,removeStatus:403});
    await as('org_remove',{p_group:group,p_member:profile});
    assert.equal((await windows.step('shareDenied',{id:share.id})).status,403);

    // Revogação: a Web revoga o Windows, que perde leitura, envio e controle. Os outros seguem.
    await host.revokeDevice(link.device);
    for(const name of ['pullDenied','pushDenied','controlDenied'])
      assert.equal((await windows.step(name,{id,body,target:seek.p_target})).status,403,name);
    assert.equal((await windows.step('devices')).self,true);
    assert.equal((await android('pull',{p_after:0})).documents.length,1);
    // Um vínculo novo volta a funcionar sem reativar o aparelho antigo.
    const again=await windows.step('link',{profile});
    assert.notEqual(again.device,link.device);
    assert.equal((await windows.step('pull')).documents.length,1);
    // A revogação simples, usada por Android e Windows, também encerra o anfitrião do Connect.
    await android('revoke',{p_device:seek.p_target});
    assert.equal((await android('connect_devices')).devices.find(d=>d.id===seek.p_target).online,false);
    await android('connect_send',{...seek,p_command:randomUUID()},403);
    await assert.rejects(pc.pull(),e=>e.status===403);
  } finally {await windows.close();}
}
