import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { request } from 'node:https';
import { once } from 'node:events';
import { ConnectStore } from '../store.mjs';
import { createConnectServer } from '../server.mjs';
import { makeBridge } from '../bridge.mjs';

test('HTTPS com certificado validado, código único, comando e revogação', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'ouvira-tls-'));
  t.after(() => rmSync(dir, {recursive:true,force:true}));
  execFileSync(process.env.OPENSSL || 'openssl', [
    'req','-x509','-newkey','rsa:2048','-nodes','-days','1','-keyout','key.pem','-out','cert.pem',
    '-subj','/CN=localhost','-addext','subjectAltName=IP:127.0.0.1'
  ], {cwd:dir, stdio:'ignore'});
  const cert = readFileSync(join(dir,'cert.pem'));
  const key = readFileSync(join(dir,'key.pem'));
  const store = new ConnectStore();
  const server = createConnectServer({store,port:0});
  const info = await server.listen();
  t.after(() => server.close());
  const bridge = makeBridge({key,cert,upstreamPort:info.port});
  bridge.listen(0,'127.0.0.1');
  await once(bridge,'listening');
  t.after(() => bridge.close());
  const call = (path,body,token) => new Promise((resolve,reject) => {
    const req=request({host:'127.0.0.1',port:bridge.address().port,ca:cert,method:body?'POST':'GET',
      path:'/api/v1/'+path,headers:token?{Authorization:'Bearer '+token}:{}}, res=>{
      let text='';
      res.on('data',chunk=>{text+=chunk});
      res.on('end',()=>resolve({status:res.statusCode,...JSON.parse(text)}));
    });
    req.on('error',reject);
    req.end(body && JSON.stringify(body));
  });
  const host=store.registerSession({deviceName:'Sala',platform:'web'});
  const id=host.session.sessionId;
  const {code}=store.createPairCode(id,host.hostToken).pairingCode;
  assert.equal((await call('sessions')).status,403);
  assert.equal((await call('remote/session')).status,401);
  const claim=await call('pairings/claim',{code,controllerPlatform:'android'});
  assert.equal(claim.targetSession.sessionId,id);
  assert.equal((await call('pairings/claim',{code})).ok,false);
  assert.equal((await call('remote/session',null,claim.controlToken)).session.sessionId,id);
  const command={commandId:'cmd_android_12345',targetSessionId:id,type:'next',ttlMs:15000,issuedAt:Date.now(),payload:{}};
  assert.equal((await call('commands',command,claim.controlToken)).ok,true);
  store.revokePairing(id,host.hostToken,claim.pairing.pairingId);
  assert.equal((await call('remote/session',null,claim.controlToken)).ok,false);
});
