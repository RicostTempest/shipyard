# Linux all-in-one deployment test image

This image runs the Spring Boot deployment platform and Nginx in the same Linux container. It is based on the official Nginx Debian image, adds OpenJDK 21 and Supervisor, and copies the Maven-built application JAR. Supervisor owns both long-running processes and a one-shot bootstrap task.

## Services

- Nginx: container port `80`, serves `/srv/www/vue3-demo`.
- Spring Boot: container port `8210`, stores SQLite data under `/app/db` and uploads under `/app/uploads`.
- Nginx `/api/`: reverse proxy to the Spring Boot API.
- Nginx `/platform/`: reverse proxy to the platform management entry.
- Nginx `/console/`: reverse proxy to the Vue console assets embedded in the Spring Boot JAR; `/legacy` retains the previous management page.
- Nginx allows the configured `500MB` upload size and a `600s` proxy timeout for `/api/` uploads.

The bootstrap task initializes `/srv/www/vue3-demo/config.js`. It does not write deployment configurations unless `QUICK_DEPLOY_SEED_DEMO_CONFIG=true` is explicitly set. When enabled, it creates the demo `FRONTEND` configuration only when neither the same code nor the same name exists; existing configurations are never updated or overwritten. Deployments must include `config.js` in the ZIP; the Java platform preserves the server copy during staging and directory switching.

## Run

Build on a machine with Java, Maven and Node.js 22.12+. Maven builds `src/main/frontend/` into `src/main/resources/static/console/` and packages it in `target/shipyard-server.jar`. The Docker image copies this one JAR; the console requires no separate frontend deployment or Node.js runtime. Nginx also serves the sample application under `/srv/www/vue3-demo`, which is a deployment target managed by the platform.

```bash
mvn package
docker compose -f compose.linux-test.yml up --build -d
```

`compose.linux-test.yml` explicitly enables one-time demo seeding for the isolated test environment. Production deployments should leave `QUICK_DEPLOY_SEED_DEMO_CONFIG` unset or set it to `false`.

Production must set `QUICK_DEPLOY_DB_PATH` to a stable absolute path on a persistent volume. With the default `QUICK_DEPLOY_DB_REQUIRE_EXISTING=false`, first startup creates the database and applies the migrations declared in `db/platform-migrations.sha256`. Set `QUICK_DEPLOY_DB_REQUIRE_EXISTING=true` on upgrades so that a missing database fails startup. SQLite stores the last committed migration version in `PRAGMA user_version`.

Endpoints:

- Sample deployment target: `http://localhost:8088`
- Embedded platform console: `http://localhost:8088/console/`
- Platform through Nginx: `http://localhost:8088/platform/`
- Platform direct API: `http://localhost:18210/api/configs`

The demo mapping exposes Nginx on host port `8088` and Spring Boot directly on host port `18210`. The file manager uses the same API ports and does not need another listening port. For production, expose only the reverse-proxy port and keep `8210` internal when possible. Use unified account login for the console and all management APIs. Set `SHIPYARD_ADMIN_PASSWORD` before first startup, persist the SQLite database on a stable volume, and change the default password before exposing the service. Accounts, login digests, project settings, database connections/keys and runtime bindings are normalized SQLite records. On an upgrade, retain the old JSON files at their configured paths for the first transactional import; after success, JSON is neither read nor written. Back up SQLite securely: credential keys and ciphertext share the same database. API clients must keep the session cookie and send `X-CSRF-Token` on writes; legacy module tokens no longer replace login. Nginx preserves the full browser Host (including port) for login-origin checks.

The VS Code project entry `Vue 3 Linux Container Demo` uses the platform profile `linux-docker` with base URL `http://localhost:18210`.
