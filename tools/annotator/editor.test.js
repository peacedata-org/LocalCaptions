'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {validate, toTSV, fromTSV, dragRange, autosave, stamp} = require('./editor.js');

const sample = {
  version: 1,
  speakers: [{id:0,name:'А',color:'#abcdef'}, {id:'b',name:'Б',color:'#103040'}],
  segments: [
    {id:0,speaker:0,start:2,end:4,text:'раз: два'},
    {id:'2',speaker:'b',start:3,end:6,text:''}
  ]
};

test('Разные голоса могут звучать одновременно, включая id 0', () => {
  assert.equal(validate(sample,6),sample);
  const tsv = '2\t4\tА: раз: два\n3\t6\tБ: ';
  assert.equal(toTSV(sample),tsv);
  assert.equal(toTSV(fromTSV(tsv,6)),tsv);
  assert.equal(fromTSV('1\t2\tА\r\n2\t3\tА',3).speakers.length,1);
});

test('Импорт отклоняет битые ссылки, дубли, неверное время и лишние поля', () => {
  for (const patch of [{speaker:1},{start:-1},{start:4},{end:7},{id:'2'},{extra:true},{start:NaN}]) {
    const d = structuredClone(sample);
    Object.assign(d.segments[0],patch);
    assert.throws(() => validate(d,6));
  }
  for (const raw of ['', '0\t0\tА','1\t2','\t3\tА','0\t8\tБ']) assert.throws(() => fromTSV(raw,6));
});

test('Обратное выделение, обрезка и перенос без выхода за границы', () => {
  const drag = (mode,t) => dragRange(sample.segments[0],mode,3,t,10);
  assert.deepEqual(drag('new',1),{start:1,end:3});
  assert.deepEqual(drag('start',8),{start:3.99,end:4});
  assert.deepEqual(drag('end',1),{start:2,end:2.01});
  assert.deepEqual(drag('move',0),{start:0,end:2});
  assert.deepEqual(drag('move',11),{start:8,end:10});
  assert.equal(stamp(8721.237,3),'02:25:21.237');
  assert.equal(stamp(3599.9999,3),'01:00:00.000');
});

test('Переключение ждёт последнюю редакцию без параллельных POST', async () => {
  let release, revision = 1;
  const writes = [];
  const queue = autosave(async () => {
    writes.push(revision);
    if (revision === 1) await new Promise(resolve => { release = resolve; });
  }, () => {});
  queue.change();
  const first = queue.flush();
  await Promise.resolve();
  revision++; queue.change();
  const second = queue.flush();
  assert.deepEqual(writes,[1]);
  release();
  assert.deepEqual(await Promise.all([first,second]),[true,true]);
  assert.deepEqual(writes,[1,2]);
  assert.equal(queue.dirty(),false);
});

test('Сбой не снимает защиту от ухода; повтор сохраняет данные', async () => {
  let offline = true;
  const queue = autosave(() => { if (offline) throw Error(); }, () => {});
  queue.change();
  assert.equal(await queue.flush(),false);
  assert.ok(queue.dirty());
  offline = false;
  assert.equal(await queue.flush(),true);
  assert.equal(queue.dirty(),false);
});
