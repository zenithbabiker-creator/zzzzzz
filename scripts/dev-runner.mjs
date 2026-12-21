import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';

const rootDir = process.cwd();
const backendDir = path.join(rootDir, 'central-backend');
const pgDataDir = path.join(rootDir, '.pgdata');
const pgRunDir = path.join(rootDir, '.pgrun');
const pgHost = process.env.PGHOST || '127.0.0.1';
const pgPort = process.env.PGPORT || '5432';
const pgUser = process.env.PGUSER || 'agritrack';
const pgPassword = process.env.PGPASSWORD || 'agritrack_dev_pw';
const pgDatabase = process.env.PGDATABASE || 'agritrack_field';
const isRoot = typeof process.getuid === 'function' && process.getuid() === 0;

let embeddedPg = null;

function resolvePgBinDir() {
  const base = '/usr/lib/postgresql';
  if (!fs.existsSync(base)) return null;
  const versions = fs
    .readdirSync(base)
    .filter((v) => fs.existsSync(path.join(base, v, 'bin', 'pg_ctl')))
    .sort((a, b) => Number(b) - Number(a));
  return versions.length > 0 ? path.join(base, versions[0], 'bin') : null;
}

function isTcpPortOpen(host, port, timeoutMs = 600) {
  return new Promise((resolve) => {
    const socket = net.createConnection({ host, port: Number(port) });
    const done = (ok) => {
      socket.removeAllListeners();
      socket.destroy();
      resolve(ok);
    };
    socket.setTimeout(timeoutMs);
    socket.once('connect', () => done(true));
    socket.once('timeout', () => done(false));
    socket.once('error', () => done(false));
  });
}

function runPgCmd(cmd) {
  if (isRoot) {
    execFileSync('su', ['-s', '/bin/sh', 'appuser', '-c', cmd], { stdio: 'inherit' });
  } else {
    execFileSync('/bin/sh', ['-c', cmd], { stdio: 'inherit' });
  }
}

function clearStalePgLocks() {
  for (const stale of [
    path.join(pgDataDir, 'postmaster.pid'),
    path.join(pgRunDir, `.s.PGSQL.${pgPort}`),
    path.join(pgRunDir, `.s.PGSQL.${pgPort}.lock`),
  ]) {
    if (fs.existsSync(stale)) {
      fs.rmSync(stale, { force: true });
    }
  }
}

function installLocalPostgresIfMissing() {
  if (!isRoot) {
    return;
  }
  try {
    console.log('[dev-runner] PostgreSQL binaries missing; installing postgresql-15...');
    execFileSync(
      '/bin/sh',
      [
        '-c',
        'DEBIAN_FRONTEND=noninteractive apt-get update -qq && ' +
          'DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ' +
          '-o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" postgresql-15 || true; ' +
          'DEBIAN_FRONTEND=noninteractive dpkg --configure -a --force-confdef --force-confold || true; ' +
          'rm -rf /var/lib/apt/lists/*',
      ],
      { stdio: 'inherit' }
    );
  } catch (err) {
    console.warn('[dev-runner] Automatic postgresql-15 installation failed:', err);
  }
}

async function ensureDatabaseWithEmbeddedPg() {
  const { default: EmbeddedPostgres } = await import('embedded-postgres');
  fs.mkdirSync(pgRunDir, { recursive: true });
  clearStalePgLocks();

  const createInstance = () =>
    new EmbeddedPostgres({
      databaseDir: pgDataDir,
      port: Number(pgPort),
      user: pgUser,
      password: pgPassword,
      authMethod: 'password',
      persistent: true,
      autoRehydrateSymlinks: true,
      postgresFlags: ['-h', pgHost, '-k', pgRunDir],
      onLog: () => {},
      onError: (msg) => {
        const text = String(msg ?? '').trim();
        if (text) console.error('[embedded-postgres]', text);
      },
    });

  const needsInit = !fs.existsSync(path.join(pgDataDir, 'PG_VERSION')) || !fs.existsSync(path.join(pgDataDir, 'base'));
  let pg = createInstance();
  let freshlyInitialized = false;

  if (needsInit) {
    fs.rmSync(pgDataDir, { recursive: true, force: true });
    fs.mkdirSync(pgDataDir, { recursive: true });
    console.log(`[dev-runner] Initializing embedded PostgreSQL cluster on ${pgHost}:${pgPort}...`);
    await pg.initialise();
    freshlyInitialized = true;
  }

  try {
    await pg.start();
  } catch (startErr) {
    console.warn('[dev-runner] Existing .pgdata failed to start; re-initializing embedded PostgreSQL...', startErr);
    fs.rmSync(pgDataDir, { recursive: true, force: true });
    fs.mkdirSync(pgDataDir, { recursive: true });
    clearStalePgLocks();
    pg = createInstance();
    await pg.initialise();
    await pg.start();
    freshlyInitialized = true;
  }

  const ensureDb = async () => {
    try {
      await pg.createDatabase(pgDatabase);
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      if (!/already exists/i.test(msg)) {
        throw err;
      }
    }
  };

  if (freshlyInitialized) {
    await pg.createDatabase(pgDatabase);
  } else {
    await ensureDb();
  }

  embeddedPg = pg;
  console.log(`[dev-runner] Embedded PostgreSQL ready on ${pgHost}:${pgPort} (db=${pgDatabase})`);
}

async function ensureLocalPostgresRunning() {
  if (process.env.DATABASE_URL || process.env.SKIP_LOCAL_PG_BOOTSTRAP === 'true') {
    return;
  }

  if (await isTcpPortOpen(pgHost, pgPort)) {
    return;
  }

  let pgBinDir = resolvePgBinDir();
  if (!pgBinDir) {
    installLocalPostgresIfMissing();
    pgBinDir = resolvePgBinDir();
  }
  if (!pgBinDir) {
    try {
      await ensureDatabaseWithEmbeddedPg();
      return;
    } catch (err) {
      console.error('[dev-runner] Embedded PostgreSQL bootstrap failed:', err);
      return;
    }
  }

  const pgIsReadyBin = path.join(pgBinDir, 'pg_isready');
  try {
    execFileSync(pgIsReadyBin, ['-h', pgHost, '-p', pgPort], { stdio: 'ignore' });
    return;
  } catch {
    // PostgreSQL is not yet listening on pgHost:pgPort; recover or start it cleanly.
  }

  try {
    fs.mkdirSync(pgRunDir, { recursive: true });
    clearStalePgLocks();

    const pgVersionFile = path.join(pgDataDir, 'PG_VERSION');
    const needsInit = !fs.existsSync(pgVersionFile) || !fs.existsSync(path.join(pgDataDir, 'base'));
    if (needsInit) {
      fs.rmSync(pgDataDir, { recursive: true, force: true });
      fs.mkdirSync(pgDataDir, { recursive: true });
      if (isRoot) {
        execFileSync('chown', ['-R', 'appuser:appuser', pgDataDir, pgRunDir], { stdio: 'inherit' });
      }
      runPgCmd(`${pgBinDir}/initdb -D ${pgDataDir} -U postgres --auth=trust`);
      runPgCmd(
        `${pgBinDir}/pg_ctl -D ${pgDataDir} -l ${pgRunDir}/postgres.log -o "-k ${pgRunDir} -p ${pgPort} -h ${pgHost}" start`
      );
      runPgCmd(
        `${pgBinDir}/psql -h ${pgHost} -p ${pgPort} -U postgres -c "CREATE USER ${pgUser} WITH SUPERUSER PASSWORD '${pgPassword}';"`
      );
      runPgCmd(
        `${pgBinDir}/createdb -h ${pgHost} -p ${pgPort} -U postgres -O ${pgUser} ${pgDatabase}`
      );
      return;
    }

    if (isRoot) {
      execFileSync('chown', ['-R', 'appuser:appuser', pgDataDir, pgRunDir], { stdio: 'inherit' });
    }
    try {
      runPgCmd(
        `${pgBinDir}/pg_ctl -D ${pgDataDir} -l ${pgRunDir}/postgres.log -o "-k ${pgRunDir} -p ${pgPort} -h ${pgHost}" start`
      );
    } catch {
      console.warn('[dev-runner] Existing .pgdata failed to start; re-initializing clean local PostgreSQL cluster...');
      fs.rmSync(pgDataDir, { recursive: true, force: true });
      fs.mkdirSync(pgDataDir, { recursive: true });
      if (isRoot) {
        execFileSync('chown', ['-R', 'appuser:appuser', pgDataDir, pgRunDir], { stdio: 'inherit' });
      }
      runPgCmd(`${pgBinDir}/initdb -D ${pgDataDir} -U postgres --auth=trust`);
      runPgCmd(
        `${pgBinDir}/pg_ctl -D ${pgDataDir} -l ${pgRunDir}/postgres.log -o "-k ${pgRunDir} -p ${pgPort} -h ${pgHost}" start`
      );
      runPgCmd(
        `${pgBinDir}/psql -h ${pgHost} -p ${pgPort} -U postgres -c "CREATE USER ${pgUser} WITH SUPERUSER PASSWORD '${pgPassword}';"`
      );
      runPgCmd(
        `${pgBinDir}/createdb -h ${pgHost} -p ${pgPort} -U postgres -O ${pgUser} ${pgDatabase}`
      );
    }
  } catch (err) {
    console.error('[dev-runner] Could not auto-start local PostgreSQL:', err);
  }
}

await ensureLocalPostgresRunning();

const backendEnv = {
  ...process.env,
  BACKEND_PORT: process.env.BACKEND_PORT || '3001',
  SYNC_DATA_DIR: path.join(rootDir, '.data'),
  PGHOST: pgHost,
  PGPORT: pgPort,
  PGUSER: pgUser,
  PGPASSWORD: pgPassword,
  PGDATABASE: pgDatabase,
  ALLOW_TEST_HOOKS: process.env.NODE_ENV === 'production' ? 'false' : (process.env.ALLOW_TEST_HOOKS ?? 'true'),
};

const backend = spawn('npx', ['tsx', 'server.ts'], {
  cwd: backendDir,
  env: backendEnv,
  stdio: 'inherit',
});

const frontend = spawn('npx', ['vite', '--port=3000', '--host=0.0.0.0'], {
  cwd: rootDir,
  env: process.env,
  stdio: 'inherit',
});

let shuttingDown = false;
async function shutdown(signal, exitCode = 0) {
  if (shuttingDown) return;
  shuttingDown = true;
  backend.kill(signal);
  frontend.kill(signal);
  if (embeddedPg) {
    try {
      await embeddedPg.stop();
    } catch {
      // Ignore shutdown error if postgres already stopped
    }
  }
  process.exit(exitCode);
}

process.on('SIGINT', () => {
  void shutdown('SIGINT', 0);
});
process.on('SIGTERM', () => {
  void shutdown('SIGTERM', 0);
});

backend.on('exit', (code) => {
  if (code && code !== 0) {
    console.error(`[dev-runner] central-backend exited with code ${code}`);
  }
});

frontend.on('exit', (code) => {
  void shutdown('SIGTERM', code ?? 0);
});
