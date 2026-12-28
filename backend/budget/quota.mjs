// Ledger local para o piloto. Nenhum acesso externo ou compromisso financeiro.
// Um ciclo é identificado pelo serviço e por um id do provedor (ex. 2026-12).
import { DatabaseSync } from 'node:sqlite';

function checkCount(n) {
  if (!Number.isSafeInteger(n) || n < 0) throw new RangeError('Quantidade inválida');
  return n;
}

function key(s) {
  if (typeof s !== 'string' || !s.trim() || s.length > 180) throw new TypeError('Identificador inválido');
  return s;
}

export class Quota {
  #db;
  constructor(path) {
    this.#db = new DatabaseSync(path);
    this.#db.exec(`
      PRAGMA busy_timeout=4000;
      CREATE TABLE IF NOT EXISTS allowance (
        service TEXT NOT NULL, cycle TEXT NOT NULL,
        included INTEGER NOT NULL, initial INTEGER NOT NULL,
        PRIMARY KEY(service,cycle), CHECK(initial>=0 AND included>=initial)
      );
      CREATE TABLE IF NOT EXISTS reservations (
        service TEXT NOT NULL, cycle TEXT NOT NULL, operation TEXT NOT NULL,
        units INTEGER NOT NULL CHECK(units>0),
        state TEXT NOT NULL CHECK(state IN ('pending','used','cancelled')),
        PRIMARY KEY(service,cycle,operation),
        FOREIGN KEY(service,cycle) REFERENCES allowance(service,cycle)
      );`);
  }

  // Só cadastrar uma franquia comprovadamente incluída, sem renovação paga.
  openCycle(service,cycle,included,initial=0) {
    this.#db.prepare('INSERT INTO allowance VALUES(?,?,?,?)')
      .run(key(service),key(cycle),checkCount(included),checkCount(initial));
  }

  report(service,cycle) {
    const row=this.#db.prepare(`SELECT a.included, a.initial +
      COALESCE(SUM(CASE WHEN r.state='used' THEN r.units ELSE 0 END),0) AS used,
      COALESCE(SUM(CASE WHEN r.state='pending' THEN r.units ELSE 0 END),0) AS pending
      FROM allowance a LEFT JOIN reservations r USING(service,cycle)
      WHERE a.service=? AND a.cycle=? GROUP BY a.service,a.cycle`).get(key(service),key(cycle));
    if (!row) return {known:false,remaining:0,alert:true};
    const remaining=row.included-row.used-row.pending;
    return {...row, known:true, remaining, alert:remaining<=row.included*0.2};
  }

  reserve(service,cycle,operation,units) {
    if (!checkCount(units)) throw new RangeError('Lote vazio');
    const args=[key(service),key(cycle),key(operation)];
    this.#db.exec('BEGIN IMMEDIATE');
    try {
      const existing=this.#db.prepare(`SELECT state FROM reservations
        WHERE service=? AND cycle=? AND operation=?`).get(...args);
      const budget=this.report(service,cycle);
      // Só a resposta granted autoriza uma primeira execução.
      const result=existing ? 'duplicate' : !budget.known ? 'unknown' :
        units>budget.remaining ? 'exhausted' : 'granted';
      if(result==='granted')
        this.#db.prepare("INSERT INTO reservations VALUES(?,?,?,?,'pending')").run(...args,units);
      this.#db.exec('COMMIT');
      return result;
    } catch(error) {
      this.#db.exec('ROLLBACK');
      throw error;
    }
  }

  // Em caso de resposta incerta conservar a reserva até reconciliação.
  settle(service,cycle,operation,state) {
    if(!['used','cancelled'].includes(state)) throw new TypeError('Estado inválido');
    return this.#db.prepare(`UPDATE reservations SET state=?
      WHERE service=? AND cycle=? AND operation=? AND state='pending'`)
      .run(state,key(service),key(cycle),key(operation)).changes===1;
  }

  close() { this.#db.close(); }
}
