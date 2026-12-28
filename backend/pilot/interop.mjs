// Disposable account only. Never print credentials, RPC payloads or tokens.
import { readFileSync } from 'node:fs';
import { randomUUID } from 'node:crypto';
import { OuviraSyncClient, createMemoryStorage } from '../../clients/web/src/sync-client.mjs';
const config=JSON.parse(readFileSync(process.argv[2],'utf8'));
const {email,password}=JSON.parse(readFileSync(process.argv[3],'utf8'));
const web=new OuviraSyncClient({config,sessionStore:createMemoryStorage()});
let phase='settings';
try {
  const settings=await web.diagnoseServer();
  if (!settings.ok) throw Error('settings');
  phase='sign in';
  await web.signInWithPassword(email,password);
  phase='user';
  await web.fetchCurrentUser();
  phase='check empty account';
  if ((await web.listProfiles()).profiles.length) throw Error('Use a new account');
  phase='register';
  await web.registerDevice({profileId:null,profileName:'Interop',deviceLabel:'Web'});
  phase='push';
  const items=['A','B','A'].map(title=>({id:randomUUID(),title,artist:'Grupo',album:'Teste',durationMs:123000}));
  await web.pushQueueDocument({body:{kind:'queue',name:'Ensaio',current:2,positionMs:7000,shuffle:false,repeat:1,items}});
  phase='refresh';
  await web.refreshSession();
  phase='pull';
  const result=await web.pull();
  if (result.documents[0].body.items.map(x=>x.title).join()!=='A,B,A') throw Error('queue');
  console.log('Web HTTPS OK');
} catch(e) {
  console.error('Web failure',phase,e.status||0,e.code||'');
  process.exitCode=1;
} finally {
  await web.logout();
}
