import pg from "pg";
import type { ObjectStore } from "./objects.js";
export * from "./objects.js";
import { DatabaseSync } from "node:sqlite";
import { mkdirSync } from "node:fs";
import { dirname } from "node:path";

type Param = string | number | null;
export interface Transaction {
  now: number;
  readonly pg: boolean;
  emitHints?: boolean;
  objects?: ObjectStore;
  readOnly?: boolean;
  rows<T = any>(sql: string, ...args: Param[]): Promise<T[]>;
  one<T = any>(sql: string, ...args: Param[]): Promise<T | undefined>;
  exec(sql: string, ...args: Param[]): Promise<number>;
}
export interface Database {
  transact<T>(
    action: (tx: Transaction) => Promise<T>,
    readOnly?: boolean,
  ): Promise<T>;
  close(): Promise<void>;
}
const schema = [
  "CREATE TABLE IF NOT EXISTS agentrt_gc(object_key TEXT PRIMARY KEY)",
  `CREATE TABLE IF NOT EXISTS agentrt_deadlines(tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,due BIGINT NOT NULL,PRIMARY KEY(tenant,sid,turn_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_timers ON agentrt_deadlines(due)",
  `CREATE TABLE IF NOT EXISTS agentrt_outbox(tenant TEXT NOT NULL, sid TEXT NOT NULL, message_id TEXT NOT NULL,
  available BIGINT NOT NULL, receipt TEXT, body TEXT NOT NULL, priority INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(tenant,message_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_hints ON agentrt_outbox(tenant,available)",
  `CREATE TABLE IF NOT EXISTS agentrt_artifacts(
   tenant TEXT NOT NULL, sid TEXT NOT NULL, artifact_id TEXT NOT NULL, created BIGINT NOT NULL,
   metadata TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(tenant,sid,artifact_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_session_artifacts ON agentrt_artifacts(tenant,sid,created)",
  "CREATE INDEX IF NOT EXISTS agentrt_pending_objects ON agentrt_artifacts(created) WHERE body NOT LIKE '@%'",
  `CREATE TABLE IF NOT EXISTS agentrt_restrictions(
   tenant TEXT NOT NULL, subject TEXT NOT NULL, disabled INTEGER NOT NULL, revision BIGINT NOT NULL, PRIMARY KEY(tenant,subject))`,
  `CREATE TABLE IF NOT EXISTS agentrt_tombstones(tenant TEXT NOT NULL,sid TEXT NOT NULL,removed BIGINT NOT NULL, PRIMARY KEY(tenant,sid))`,

  `CREATE TABLE IF NOT EXISTS agentrt_sessions(
   tenant TEXT NOT NULL, sid TEXT NOT NULL, seq BIGINT NOT NULL, floor_seq BIGINT NOT NULL DEFAULT 0,
   payload TEXT NOT NULL, PRIMARY KEY(tenant,sid))`,
  `CREATE TABLE IF NOT EXISTS agentrt_members(
   tenant TEXT NOT NULL, sid TEXT NOT NULL, subject TEXT NOT NULL, role TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,subject))`,
  "CREATE INDEX IF NOT EXISTS agentrt_directory ON agentrt_members(tenant,subject,sid)",
  `CREATE TABLE IF NOT EXISTS agentrt_threads(
   tenant TEXT NOT NULL, sid TEXT NOT NULL, tid TEXT NOT NULL, payload TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,tid))`,
  `CREATE TABLE IF NOT EXISTS agentrt_turns(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,tid TEXT NOT NULL,turn_id TEXT NOT NULL,
   ordinal BIGINT NOT NULL,harness TEXT NOT NULL,version TEXT NOT NULL,model_route TEXT NOT NULL,
   status TEXT NOT NULL, active INTEGER NOT NULL,due BIGINT NOT NULL,payload TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,turn_id),UNIQUE(tenant,sid,ordinal))`,
  `CREATE TABLE IF NOT EXISTS agentrt_task_budgets(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,owner TEXT NOT NULL,
   max_calls INTEGER NOT NULL,used INTEGER NOT NULL,parallelism INTEGER NOT NULL,
   deadline BIGINT NOT NULL,PRIMARY KEY(tenant,sid,turn_id))`,
  `CREATE TABLE IF NOT EXISTS agentrt_task_members(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,
   root_sid TEXT NOT NULL,root_turn TEXT NOT NULL,PRIMARY KEY(tenant,sid,turn_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_task_roots ON agentrt_task_members(tenant,root_sid,root_turn)",
  "CREATE INDEX IF NOT EXISTS agentrt_route_queue ON agentrt_turns(tenant,harness,version,model_route,due,ordinal) WHERE active=1",
  "CREATE INDEX IF NOT EXISTS agentrt_runs_thread ON agentrt_turns(tenant,sid,tid,ordinal)",
  "CREATE INDEX IF NOT EXISTS agentrt_runs_status ON agentrt_turns(tenant,sid,status,ordinal)",
  "CREATE INDEX IF NOT EXISTS agentrt_active_session ON agentrt_turns(tenant,sid,ordinal) WHERE active=1",
  "CREATE INDEX IF NOT EXISTS agentrt_fifo ON agentrt_turns(tenant,sid,tid,ordinal) WHERE active=1",
  `CREATE TABLE IF NOT EXISTS agentrt_calls(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,exec_id TEXT NOT NULL,
   call_id TEXT NOT NULL,route TEXT NOT NULL,target TEXT NOT NULL,status TEXT NOT NULL,due BIGINT NOT NULL,
   payload TEXT NOT NULL, PRIMARY KEY(tenant,exec_id),UNIQUE(tenant,sid,turn_id,call_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_dispatch ON agentrt_calls(tenant,route,target,due)",
  `CREATE TABLE IF NOT EXISTS agentrt_checkpoints(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,tid TEXT NOT NULL,position BIGINT NOT NULL,turn_id TEXT,created BIGINT NOT NULL,
   fingerprint TEXT NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(tenant,sid,tid,position))`,
  `CREATE TABLE IF NOT EXISTS agentrt_messages(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,seq BIGINT NOT NULL,tid TEXT NOT NULL,payload TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,seq))`,
  "CREATE INDEX IF NOT EXISTS agentrt_thread_messages ON agentrt_messages(tenant,sid,tid,seq)",
  `CREATE TABLE IF NOT EXISTS agentrt_events(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,seq BIGINT NOT NULL,tid TEXT,turn_id TEXT,payload TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,seq))`,
  "CREATE INDEX IF NOT EXISTS agentrt_scoped_events ON agentrt_events(tenant,sid,tid,seq)",
  "CREATE INDEX IF NOT EXISTS agentrt_turn_events ON agentrt_events(tenant,sid,turn_id,seq)",
  `CREATE TABLE IF NOT EXISTS agentrt_receipts(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,scope TEXT NOT NULL,rid TEXT NOT NULL,
   subject TEXT NOT NULL,digest TEXT NOT NULL,response TEXT NOT NULL,PRIMARY KEY(tenant,sid,scope,rid))`,
  `CREATE TABLE IF NOT EXISTS agentrt_workers(
    tenant TEXT NOT NULL, instance_id TEXT NOT NULL, subject TEXT NOT NULL, role TEXT NOT NULL,
    profile TEXT NOT NULL, capacity INTEGER NOT NULL, heartbeat BIGINT NOT NULL, expires BIGINT NOT NULL,
    draining INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(tenant,instance_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_worker_ttl ON agentrt_workers(tenant,expires)",
  `CREATE TABLE IF NOT EXISTS agentrt_drains(
   tenant TEXT NOT NULL,subject TEXT NOT NULL,PRIMARY KEY(tenant,subject))`,
  `CREATE TABLE IF NOT EXISTS agentrt_wakeups(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,generation BIGINT NOT NULL,PRIMARY KEY(tenant,sid,turn_id))`,
  `CREATE TABLE IF NOT EXISTS agentrt_consumers(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,subject TEXT NOT NULL,tid TEXT NOT NULL,name TEXT NOT NULL,position BIGINT NOT NULL,
   PRIMARY KEY(tenant,sid,subject,tid,name))`,
  `CREATE TABLE IF NOT EXISTS agentrt_jobs(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,parent_id TEXT NOT NULL,mode TEXT NOT NULL,exec_id TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,turn_id),UNIQUE(tenant,sid,exec_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_parent_jobs ON agentrt_jobs(tenant,sid,parent_id)",
  `CREATE TABLE IF NOT EXISTS agentrt_observable(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,tid TEXT NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(tenant,sid,tid))`,
  `CREATE TABLE IF NOT EXISTS agentrt_turn_routes(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,queue_name TEXT NOT NULL,definition_version TEXT NOT NULL,worker_role TEXT NOT NULL,agent_id TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,turn_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_route_workers ON agentrt_turn_routes(tenant,worker_role,queue_name,definition_version)",
  `CREATE TABLE IF NOT EXISTS agentrt_requirements(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,capability TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,turn_id,capability))`,
  `CREATE TABLE IF NOT EXISTS agentrt_operations(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,op_id TEXT NOT NULL,seq BIGINT NOT NULL,kind TEXT NOT NULL,status TEXT NOT NULL,payload TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,turn_id,op_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_operation_order ON agentrt_operations(tenant,sid,turn_id,seq)",
  `CREATE TABLE IF NOT EXISTS agentrt_attempts(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,op_id TEXT NOT NULL,ordinal INTEGER NOT NULL,attempt_id TEXT NOT NULL,run_id TEXT NOT NULL,payload TEXT NOT NULL,
   PRIMARY KEY(tenant,sid,turn_id,op_id,ordinal),UNIQUE(tenant,sid,attempt_id))`,
  "CREATE INDEX IF NOT EXISTS agentrt_run_attempts ON agentrt_attempts(tenant,sid,run_id)",
  `CREATE TABLE IF NOT EXISTS agentrt_metering(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,attempt_id TEXT NOT NULL,
   input_tokens BIGINT NOT NULL,output_tokens BIGINT NOT NULL,cost_micros BIGINT,
   PRIMARY KEY(tenant,sid,attempt_id))`,
  `CREATE TABLE IF NOT EXISTS agentrt_steps(
   tenant TEXT NOT NULL,sid TEXT NOT NULL,turn_id TEXT NOT NULL,seq BIGINT NOT NULL,
   run_id TEXT NOT NULL,kind TEXT NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(tenant,sid,turn_id,seq))`,
  `CREATE TABLE IF NOT EXISTS agentrt_devices(
   tenant TEXT NOT NULL,target TEXT NOT NULL,subject TEXT NOT NULL,expires BIGINT NOT NULL,payload TEXT NOT NULL,
   PRIMARY KEY(tenant,target))`,
  "CREATE INDEX IF NOT EXISTS agentrt_peer_devices ON agentrt_devices(tenant,subject,expires)",
];
function placeholder(sql: string) {
  let count = 0;
  return sql.replace(/\?/g, () => "$" + ++count);
}
export class WriterUnavailable extends Error {}

class Postgres implements Database {
  private pool: pg.Pool;
  constructor(url: string) {
    this.pool = new pg.Pool({
      connectionString: url,
      max: 20,
      connectionTimeoutMillis: 10000,
    });
    // pg removes broken idle clients from the pool. Keep the HTTP process available for retries.
    this.pool.on("error", (err) =>
      console.warn("storage: disconnected idle client", err.name),
    );
  }
  async transact<T>(
    fn: (tx: Transaction) => Promise<T>,
    readOnly = false,
  ): Promise<T> {
    const c = await this.pool.connect();
    let broken = false;
    const disconnect = () => {
      broken = true;
    };
    c.on("error", disconnect);
    try {
      await c.query(
        readOnly ? "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY" : "BEGIN",
      );
      // Even receipt and permission reads must reach the writer. A replica may
      // still be missing an accepted operation. Check with the existing clock
      // query, ignoring READ ONLY set by our own read transactions.
      const {
        rows: [clock],
      } = await c.query(
        `SELECT floor(extract(epoch from clock_timestamp()) * 1000)::bigint AS ms,
         pg_is_in_recovery() OR current_setting('${readOnly ? "default_transaction_read_only" : "transaction_read_only"}')::boolean AS standby`,
      );
      if (clock.standby) {
        broken = true; // Do not pin pooled connections to the former replica.
        throw new WriterUnavailable("PostgreSQL writer unavailable");
      }
      const tx: Transaction = {
        now: Number(clock.ms),
        pg: true,
        readOnly,
        rows: async (q, ...args) => (await c.query(placeholder(q), args)).rows,
        one: async (q, ...args) =>
          (await c.query(placeholder(q), args)).rows[0],
        exec: async (q, ...args) =>
          (await c.query(placeholder(q), args)).rowCount ?? 0,
      };
      const value = await fn(tx);
      await c.query("COMMIT");
      return value;
    } catch (error) {
      await c.query("ROLLBACK").catch(() => {
        broken = true;
      });
      throw error;
    } finally {
      c.removeListener("error", disconnect);
      c.release(broken);
    }
  }
  close() {
    return this.pool.end();
  }
}
class Sqlite implements Database {
  private db: DatabaseSync;
  private queue: Promise<void> = Promise.resolve();
  constructor(path: string) {
    if (path !== ":memory:")
      mkdirSync(dirname(path), { recursive: true, mode: 0o700 });
    this.db = new DatabaseSync(path);
    this.db.exec(
      "PRAGMA busy_timeout=8000;PRAGMA journal_mode=WAL;PRAGMA synchronous=FULL;PRAGMA foreign_keys=ON",
    );
  }
  async transact<T>(
    fn: (tx: Transaction) => Promise<T>,
    readOnly = false,
  ): Promise<T> {
    const prev = this.queue;
    let unlock!: () => void;
    this.queue = new Promise<void>((resolve) => {
      unlock = resolve;
    });
    await prev;
    try {
      this.db.exec(readOnly ? "BEGIN" : "BEGIN IMMEDIATE");
      const tx: Transaction = {
        now: Date.now(),
        pg: false,
        rows: async <T>(q: string, ...args: Param[]) =>
          this.db.prepare(q).all(...args) as T[],
        one: async <T>(q: string, ...args: Param[]) =>
          this.db.prepare(q).get(...args) as T | undefined,
        exec: async (q, ...args) =>
          Number(this.db.prepare(q).run(...args).changes),
      };
      const value = await fn(tx);
      this.db.exec("COMMIT");
      return value;
    } catch (error) {
      try {
        this.db.exec("ROLLBACK");
      } catch {}
      throw error;
    } finally {
      unlock();
    }
  }
  async close() {
    await this.queue;
    this.db.close();
  }
}
export async function openDatabase(
  url = ".agentrt/runtime.db",
): Promise<Database> {
  const db = /^postgres(ql)?:/.test(url)
    ? new Postgres(url)
    : new Sqlite(url.replace(/^sqlite:/, ""));
  try {
    await db.transact(async (tx) => {
      if (tx.pg) await tx.exec("SELECT pg_advisory_xact_lock(729350712)");
      for (const ddl of schema) await tx.exec(ddl);
      for (const table of ["agentrt_turns", "agentrt_calls"]) {
        const column = await tx.one(
          tx.pg
            ? `SELECT 1 FROM pg_attribute WHERE attrelid='${table}'::regclass AND attname='worker_instance' AND NOT attisdropped`
            : `SELECT 1 FROM pragma_table_info('${table}') WHERE name='worker_instance'`,
        );
        if (!column)
          await tx.exec(`ALTER TABLE ${table} ADD COLUMN worker_instance TEXT`);
        await tx.exec(
          `CREATE INDEX IF NOT EXISTS ${table}_workers ON ${table}(tenant,worker_instance,due) WHERE worker_instance IS NOT NULL`,
        );
      }
      const priority = await tx.one(
        tx.pg
          ? "SELECT 1 FROM pg_attribute WHERE attrelid='agentrt_outbox'::regclass AND attname='priority' AND NOT attisdropped"
          : "SELECT 1 FROM pragma_table_info('agentrt_outbox') WHERE name='priority'",
      );
      if (!priority)
        await tx.exec(
          "ALTER TABLE agentrt_outbox ADD COLUMN priority INTEGER NOT NULL DEFAULT 0",
        );
      await tx.exec(
        "CREATE INDEX IF NOT EXISTS agentrt_dispatch_due ON agentrt_outbox(tenant,priority,available)",
      );
      // Older stores keyed routes only by version. Rebuild once from the
      // pinned thread definition, never from the live agent catalogue.
      const agentColumn = await tx.one(
        tx.pg
          ? "SELECT 1 FROM pg_attribute WHERE attrelid='agentrt_turn_routes'::regclass AND attname='agent_id' AND NOT attisdropped"
          : "SELECT 1 FROM pragma_table_info('agentrt_turn_routes') WHERE name='agent_id'",
      );
      if (!agentColumn) {
        await tx.exec(
          "ALTER TABLE agentrt_turn_routes ADD COLUMN agent_id TEXT NOT NULL DEFAULT ''",
        );
        const agent = tx.pg
          ? "h.payload::json -> 'definition' ->> 'id'"
          : "json_extract(h.payload, '$.definition.id')";
        await tx.exec(
          `UPDATE agentrt_turn_routes SET agent_id=(SELECT ${agent}
           FROM agentrt_turns t JOIN agentrt_threads h ON h.tenant=t.tenant AND h.sid=t.sid AND h.tid=t.tid
           WHERE t.tenant=agentrt_turn_routes.tenant AND t.sid=agentrt_turn_routes.sid
             AND t.turn_id=agentrt_turn_routes.turn_id)`,
        );
      }
      await tx.exec(
        "CREATE INDEX IF NOT EXISTS agentrt_route_agents ON agentrt_turn_routes(tenant,agent_id,worker_role,queue_name,definition_version)",
      );
    });
  } catch (err) {
    await db.close();
    throw err;
  }
  return db;
}
export { previewChannel } from "./notifications.js";
