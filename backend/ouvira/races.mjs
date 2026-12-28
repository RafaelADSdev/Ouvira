// Corridas entre conexões reais. Só é chamado por concurrency.test.mjs, no PostgreSQL efêmero.
// Uma transação do administrador segura uma linha; as chamadas param nela em ordem conhecida e são soltas juntas.
import assert from 'node:assert/strict';
import test from 'node:test';
import {randomUUID} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {setTimeout as delay} from 'node:timers/promises';

export async function exerciseRaces({clients,one,register,account}) {
  const [admin,a,b,c,d]=clients;
  const rpc=(db,name,params)=>one(db,`select public.ouvira_${name}(${Object.keys(params).map((k,i)=>`${k} => $${i+1}`).join(',')}) as value`,Object.values(params));
  const sql=(text,params)=>admin.query(text,params);
  const outcomes=list=>list.map(r=>r.status==='fulfilled'?'ok':r.reason.code).sort();
  const pids=new Map();
  for(const db of [a,b,c,d]) pids.set(db,await one(db,'select pg_backend_pid() as value'));

  async function waiting(db) {
    for(let i=0;i<200;i++) {
      if(await one(admin,'select cardinality(pg_blocking_pids($1))>0 as value',[pids.get(db)])) return;
      await delay(10);
    }
    throw Error('A chamada não chegou à trava esperada');
  }
  /** Executa as chamadas com a linha presa e só a solta depois que todas estiverem paradas. */
  async function together(lock,params,calls) {
    await sql('begin');
    let pending=[];
    try {
      await sql(lock,params);
      for(const [db,run] of calls) {
        const call=run(db);
        call.catch(()=>{});
        pending.push(call);
        await waiting(db);
      }
    } finally {await sql('commit');}
    return Promise.allSettled(pending);
  }
  /** Perfil novo com aparelhos vinculados. */
  async function person(amount=1) {
    const first=randomUUID(), devices=[first];
    const profile=(await register(a,first)).profile.id;
    while(devices.length<amount) {
      const id=randomUUID();
      await register(a,id,profile);
      devices.push(id);
    }
    return {profile,devices};
  }
  // Cada cenário usa uma conta própria: o limite do piloto é de cinco perfis por conta.
  async function scenario(name,body) {
    await test(name,async()=>{
      const id=randomUUID();
      await sql('insert into auth.users values ($1)',[id]);
      for(const db of [a,b,c,d]) await db.query("select set_config('request.jwt.claim.sub',$1,false)",[id]);
      try {await body(id);} finally {
        for(const db of [a,b,c,d]) await db.query("select set_config('request.jwt.claim.sub',$1,false)",[account]);
        await sql('delete from auth.users where id=$1',[id]);
      }
    });
  }
  const presence=(db,profile,device,on=true)=>rpc(db,'connect_presence',{p_profile:profile,p_device:device,p_enabled:on,p_platform:'web'});
  const send=(db,profile,from,to,id=randomUUID())=>rpc(db,'connect_send',{p_profile:profile,p_device:from,p_target:to,p_command:id,p_type:'next',p_payload:{},p_ttl_sec:60});
  const poll=(db,profile,device)=>rpc(db,'connect_poll',{p_profile:profile,p_device:device});
  const age=(id,span)=>sql(`update ouvira.connect_commands set created_at=clock_timestamp()-interval '${span}'-interval '1 second', expires_at=clock_timestamp()-interval '${span}' where id=$1`,[id]);

  await test('A correção do Connect pode ser reaplicada sozinha e mantém a função fechada aos clientes',async()=>{
    const text=readFileSync(new URL('005_connect.sql',import.meta.url),'utf8').replaceAll('\r\n','\n');
    const block=text.match(/^create or replace function ouvira\.connect_lock_device[\s\S]*?^end \$\$;/m)[0];
    await sql(block);
    for(const role of ['anon','authenticated','service_role'])
      assert.equal(await one(admin,"select has_function_privilege($1,'ouvira.connect_lock_device(uuid,uuid)','execute') as value",[role]),false);
  });

  await scenario('Dois aparelhos que se revogam ao mesmo tempo: um vence e o outro perde o acesso',async()=>{
    const {profile,devices:[x,y]}=await person(2);
    const revoke=(me,other)=>db=>rpc(db,'connect_revoke',{p_profile:profile,p_device:me,p_target:other});
    const res=await together('select 1 from ouvira.sync_devices where id=any($1) for share',[[x,y]],[[a,revoke(x,y)],[b,revoke(y,x)]]);
    assert.deepEqual(outcomes(res),['42501','ok']);
    assert.equal(await one(admin,'select count(*)::int as value from ouvira.sync_devices where profile=$1 and revoked is null',[profile]),1);
  });

  await scenario('Confirmar um comando enquanto o controle é desligado não trava nenhum dos dois',async()=>{
    const {profile,devices:[x,y]}=await person(2);
    await presence(a,profile,y);
    const id=randomUUID();
    await send(a,profile,x,y,id);
    const state=await one(admin,'select ouvira.connect_idle_state() as value');
    const res=await together('select 1 from ouvira.connect_commands where id=$1 for update',[id],[
      [a,db=>rpc(db,'connect_ack',{p_profile:profile,p_device:y,p_command:id,p_status:'executed',p_message:'',p_state:state})],
      [b,db=>presence(db,profile,y,false)]]);
    assert.deepEqual(outcomes(res),['ok','ok']);
    assert.equal((await poll(a,profile,y)).enabled,false);
  });

  await scenario('Comando enviado durante o desligamento não reaparece ao ligar de novo',async()=>{
    const {profile,devices:[x,y]}=await person(2);
    await presence(a,profile,y);
    const old=randomUUID();
    await send(a,profile,x,y,old);
    await age(old,'5 seconds');
    const res=await together('select 1 from ouvira.connect_commands where id=$1 for update',[old],[
      [a,db=>send(db,profile,x,y)],[b,db=>presence(db,profile,y,false)]]);
    assert.deepEqual(outcomes(res),['ok','ok']);
    await presence(a,profile,y);
    assert.deepEqual((await poll(a,profile,y)).commands,[]);
  });

  await scenario('Dois aparelhos voltando com comandos vencidos limpam a fila sem travar',async()=>{
    const {profile,devices:[x,y,z]}=await person(3);
    await presence(a,profile,y);
    await presence(a,profile,z);
    const ids=[randomUUID(),randomUUID(),randomUUID()];
    await send(a,profile,y,z,ids[0]);
    await rpc(a,'connect_ack',{p_profile:profile,p_device:z,p_command:ids[0],p_status:'executed'});
    await send(a,profile,x,y,ids[1]);
    await send(a,profile,x,z,ids[2]);
    await age(ids[0],'30 minutes');
    await age(ids[1],'20 minutes');
    await age(ids[2],'20 minutes');
    const res=await together('select 1 from ouvira.connect_commands where id=$1 for update',[ids[0]],
      [[a,db=>poll(db,profile,y)],[b,db=>poll(db,profile,z)]]);
    assert.deepEqual(outcomes(res),['ok','ok']);
    assert.equal(await one(admin,'select count(*)::int as value from ouvira.connect_commands where profile=$1',[profile]),0);
  });

  await scenario('O mesmo comando repetido por quatro conexões entra uma única vez',async()=>{
    const {profile,devices:[x,y]}=await person(2);
    await presence(a,profile,y);
    const id=randomUUID();
    const res=await Promise.all([a,b,c,d].map(db=>send(db,profile,x,y,id)));
    assert.equal(res.filter(r=>!r.deduplicated).length,1);
    assert.deepEqual((await poll(a,profile,y)).commands.map(r=>r.id),[id]);
  });

  await scenario('Destino com revogação em curso não recebe comando',async()=>{
    const {profile,devices:[x,y]}=await person(2);
    await presence(a,profile,y);
    await a.query('begin');
    try {
      await rpc(a,'revoke',{p_profile:profile,p_device:y});
      const blocked=assert.rejects(send(b,profile,x,y),{code:'42501'});
      await waiting(b);
      await a.query('commit');
      await blocked;
    } finally {await a.query('rollback');}
  });

  await scenario('Limites de perfis, aparelhos e festas valem com quatro criações simultâneas',async id=>{
    const {profile,devices}=await person(8);
    const racing=run=>Promise.allSettled([a,b,c,d].map(run));
    const split=['22023','22023','ok','ok'];
    assert.deepEqual(outcomes(await racing(db=>register(db,randomUUID(),profile))),split);
    await rpc(a,'event_create',{p_profile:profile,p_device:devices[0],p_name:'Primeira'});
    assert.deepEqual(outcomes(await racing(db=>rpc(db,'event_create',{p_profile:profile,p_device:devices[0],p_name:'Festa'}))),split);
    await person(); await person();
    assert.deepEqual(outcomes(await racing(db=>register(db,randomUUID()))),split);
    assert.equal(await one(admin,'select count(*)::int as value from ouvira.profiles where account=$1',[id]),5);
  });

  await scenario('Convite de grupo de uso único, remoção durante a publicação e rebaixamento durante o convite',async()=>{
    const boss=await person(), left=await person(), right=await person(), extra=await person();
    const who=p=>({p_profile:p.profile,p_device:p.devices[0]});
    const group=(await rpc(a,'org_create',{...who(boss),p_name:'Equipe'})).id;
    const invite=async uses=>(await rpc(a,'org_invite',{...who(boss),p_group:group,p_role:'COLLABORATOR',p_uses:uses})).code;
    const once=await invite(1);
    assert.deepEqual(outcomes(await Promise.allSettled([[b,left],[c,right],[d,extra]].map(([db,p])=>rpc(db,'org_accept',{...who(p),p_code:once})))),['22023','22023','ok']);
    const code=await invite(3);
    for(const p of [left,right,extra]) await rpc(a,'org_accept',{...who(p),p_code:code}).catch(e=>assert.equal(e.code,'22023'));
    // O proprietário remove quem está publicando: a publicação espera e depois é recusada.
    const body={items:[{title:'A',artist:'',album:'',durationMs:1000}]};
    const publish=(db,p)=>rpc(db,'share_publish',{...who(p),p_group:group,p_id:randomUUID(),p_name:'Viagem',p_body:body});
    await publish(b,left);
    await a.query('begin');
    try {
      await rpc(a,'org_remove',{...who(boss),p_group:group,p_member:left.profile});
      const blocked=assert.rejects(publish(b,left),{code:'42501'});
      await waiting(b);
      await a.query('commit');
      await blocked;
    } finally {await a.query('rollback');}
    // Rebaixar e usar o poder antigo em seguida: a promoção vencida não gera convite.
    await rpc(a,'org_role',{...who(boss),p_group:group,p_member:right.profile,p_role:'ADMIN'});
    await a.query('begin');
    try {
      await rpc(a,'org_role',{...who(boss),p_group:group,p_member:right.profile,p_role:'MEMBER'});
      const blocked=assert.rejects(rpc(c,'org_invite',{...who(right),p_group:group,p_role:'MEMBER'}),{code:'42501'});
      await waiting(c);
      await a.query('commit');
      await blocked;
    } finally {await a.query('rollback');}
  });

  await scenario('Avanço duplicado da festa toca uma faixa e a remoção corta o pedido em curso',async()=>{
    const host=await person(), guest=await person();
    const who=p=>({p_profile:p.profile,p_device:p.devices[0]});
    const room=await rpc(a,'event_create',{...who(host),p_name:'Festa'}), event=room.event.id;
    await rpc(b,'event_join',{...who(guest),p_code:room.invite.code});
    const ask=(db,p)=>rpc(db,'event_request',{...who(p),p_event:event,p_item:randomUUID(),p_title:'Faixa'});
    await ask(b,guest); await ask(b,guest);
    const moves=await Promise.all([a,b,c,d].map(db=>rpc(db,'event_advance',{...who(host),p_event:event,p_seen:null})));
    assert.equal(new Set(moves.map(r=>r.event.currentItemId)).size,1);
    assert.equal(moves[0].items.filter(i=>i.status==='QUEUED').length,1);
    await a.query('begin');
    try {
      await rpc(a,'event_remove_member',{...who(host),p_event:event,p_target:guest.profile});
      const blocked=assert.rejects(ask(b,guest),{code:'42501'});
      await waiting(b);
      await a.query('commit');
      await blocked;
    } finally {await a.query('rollback');}
  });
}
