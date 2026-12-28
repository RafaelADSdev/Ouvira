import test from 'node:test';
import assert from 'node:assert/strict';
import {Quota} from './quota.mjs';
import {Worker} from 'node:worker_threads';
import {once} from 'node:events';
import {mkdtempSync,rmSync} from 'node:fs';
import {join} from 'node:path';
import {tmpdir} from 'node:os';

test('sem franquia confirmada, não reserva. Confirmar e cancelar são irreversíveis',()=>{
  const q=new Quota(':memory:');
  try {
    assert.equal(q.reserve('ia','jan','a',1),'unknown');
    q.openCycle('ia','jan',10);
    assert.equal(q.reserve('ia','jan','a',7),'granted');
    assert.equal(q.reserve('ia','jan','a',7),'duplicate');
    assert.equal(q.settle('ia','jan','a','cancelled'),true);
    assert.equal(q.settle('ia','jan','a','used'),false);
    assert.equal(q.report('ia','jan').remaining,10);
    assert.equal(q.reserve('ia','fev','a',2),'unknown');
    assert.throws(()=>q.reserve('ia','jan','b',-5));
  } finally { q.close(); }
});

test('dois lotes disputam a última cota sem ultrapassar o limite',async t=>{
  const dir=mkdtempSync(join(tmpdir(),'ouvira-quota-'));
  const path=join(dir,'test.sqlite');
  const q=new Quota(path);
  t.after(()=>{q.close();rmSync(dir,{recursive:true,force:true});});
  q.openCycle('mail','jan',100,79);
  assert.equal(q.report('mail','jan').alert,false);
  assert.equal(q.reserve('mail','jan','first',1),'granted');
  assert.equal(q.settle('mail','jan','first','used'),true);
  assert.equal(q.settle('mail','jan','first','cancelled'),false);
  assert.equal(q.report('mail','jan').alert,true);
  const url=new URL('./quota.mjs',import.meta.url).href;
  const outcomes=await Promise.all(['a','b'].map(async operation=>{
    const w=new Worker(`
      const {workerData:d,parentPort}=require('node:worker_threads');
      import(d.url).then(({Quota})=>{
        const q=new Quota(d.path);
        try { parentPort.postMessage(q.reserve('mail','jan',d.operation,15)); }
        finally {q.close();}
      });`,{eval:true,workerData:{path,operation,url}});
    const [[answer],[code]]=await Promise.all([once(w,'message'),once(w,'exit')]);
    assert.equal(code,0);
    return answer;
  }));
  assert.deepEqual(outcomes.sort(),['exhausted','granted']);
  assert.equal(q.report('mail','jan').remaining,5);
});
