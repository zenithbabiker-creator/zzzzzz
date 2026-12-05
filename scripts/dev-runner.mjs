import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

const rootDir = process.cwd();
const backendDir = path.join(rootDir, 'central-backend');
const pgDataDir = path.join(rootDir, '.pgdata');
const pgRunDir = path.join(rootDir, '.pgrun');
const pgHost = process.env.PGHOST || '127.0.0.1';
const pgPort = process.env.PGPORT || '5432';
const pgUser = process.env.PGUSER || 'agritrack';
const pgDatabase = process.env.PGDATABASE || 'agritrack_field';

function resolvePgBinDir() {
  const base = '/usr/lib/postgresql';
  if (!fs.existsSync(base)) return null;
  const versions = fs
    .readdirSync(base)
    .filter((v) => fs.existsSync(path.join(base, v, 'bin', 'pg_ctl')))
    .sort((a, b) => Number(b) - Number(a));
  return versions.length > 0 ? path.join(base, versions[0], 'bin') : null;
}

function runAsAppUser(cmd) {
  execFileSync('su', ['-s', '/bin/sh', 'appuser', '-c', cmd], { stdio: 'inherit' });
}

function installLocalPostgresIfMissing() {
  if (typeof process.getuid !== 'function' || process.getuid() !== 0) {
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

function ensureLocalPostgresRunning() {
  if (process.env.DATABASE_URL || process.env.SKIP_LOCAL_PG_BOOTSTRAP === 'true') {
    return;
  }

  let pgBinDir = resolvePgBinDir();
  if (!pgBinDir) {
    installLocalPostgresIfMissing();
    pgBinDir = resolvePgBinDir();
  }
  if (!pgBinDir) {
    console.warn('[dev-runner] PostgreSQL binaries not found in /usr/lib/postgresql/*/bin; skipping local PG bootstrap.');
    return;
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
    // Clear stale PID/socket locks left behind across container restarts
    for (const stale of [
      path.join(pgDataDir, 'postmaster.pid'),
      path.join(pgRunDir, `.s.PGSQL.${pgPort}`),
      path.join(pgRunDir, `.s.PGSQL.${pgPort}.lock`),
    ]) {
      if (fs.existsSync(stale)) {
        fs.rmSync(stale, { force: true });
      }
    }

    const pgVersionFile = path.join(pgDataDir, 'PG_VERSION');
    const needsInit = !fs.existsSync(pgVersionFile) || !fs.existsSync(path.join(pgDataDir, 'base'));
    if (needsInit) {
      fs.rmSync(pgDataDir, { recursive: true, force: true });
      fs.mkdirSync(pgDataDir, { recursive: true });
      execFileSync('chown', ['-R', 'appuser:appuser', pgDataDir, pgRunDir], { stdio: 'inherit' });
      runAsAppUser(`${pgBinDir}/initdb -D ${pgDataDir} -U postgres --auth=trust`);
      runAsAppUser(
        `${pgBinDir}/pg_ctl -D ${pgDataDir} -l ${pgRunDir}/postgres.log -o "-k ${pgRunDir} -p ${pgPort} -h ${pgHost}" start`
      );
      runAsAppUser(
        `${pgBinDir}/psql -h ${pgHost} -p ${pgPort} -U postgres -c "CREATE USER ${pgUser} WITH SUPERUSER PASSWORD 'agritrack_dev_pw';"`
      );
      runAsAppUser(
        `${pgBinDir}/createdb -h ${pgHost} -p ${pgPort} -U postgres -O ${pgUser} ${pgDatabase}`
      );
      return;
    }

    execFileSync('chown', ['-R', 'appuser:appuser', pgDataDir, pgRunDir], { stdio: 'inherit' });
    try {
      runAsAppUser(
        `${pgBinDir}/pg_ctl -D ${pgDataDir} -l ${pgRunDir}/postgres.log -o "-k ${pgRunDir} -p ${pgPort} -h ${pgHost}" start`
      );
    } catch {
      // Fallback: if data dir was corrupted across container snapshot, re-initialize cleanly
      console.warn('[dev-runner] Existing .pgdata failed to start; re-initializing clean local PostgreSQL cluster...');
      fs.rmSync(pgDataDir, { recursive: true, force: true });
      fs.mkdirSync(pgDataDir, { recursive: true });
      execFileSync('chown', ['-R', 'appuser:appuser', pgDataDir, pgRunDir], { stdio: 'inherit' });
      runAsAppUser(`${pgBinDir}/initdb -D ${pgDataDir} -U postgres --auth=trust`);
      runAsAppUser(
        `${pgBinDir}/pg_ctl -D ${pgDataDir} -l ${pgRunDir}/postgres.log -o "-k ${pgRunDir} -p ${pgPort} -h ${pgHost}" start`
      );
      runAsAppUser(
        `${pgBinDir}/psql -h ${pgHost} -p ${pgPort} -U postgres -c "CREATE USER ${pgUser} WITH SUPERUSER PASSWORD 'agritrack_dev_pw';"`
      );
      runAsAppUser(
        `${pgBinDir}/createdb -h ${pgHost} -p ${pgPort} -U postgres -O ${pgUser} ${pgDatabase}`
      );
    }
  } catch (err) {
    console.error('[dev-runner] Could not auto-start local PostgreSQL:', err);
  }
}

ensureLocalPostgresRunning();

const backendEnv = {
  ...process.env,
  BACKEND_PORT: process.env.BACKEND_PORT || '3001',
  SYNC_DATA_DIR: path.join(rootDir, '.data'),
  PGHOST: process.env.PGHOST || '127.0.0.1',
  PGPORT: process.env.PGPORT || '5432',
  PGUSER: process.env.PGUSER || 'agritrack',
  PGDATABASE: process.env.PGDATABASE || 'agritrack_field',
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

function shutdown(signal) {
  backend.kill(signal);
  frontend.kill(signal);
  process.exit(0);
}

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));

backend.on('exit', (code) => {
  if (code && code !== 0) {
    console.error(`[dev-runner] central-backend exited with code ${code}`);
  }
});

frontend.on('exit', (code) => {
  backend.kill('SIGTERM');
  process.exit(code ?? 0);
});
