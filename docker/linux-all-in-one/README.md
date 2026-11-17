# Linux all-in-one deployment test image

This image runs the Spring Boot deployment platform and Nginx in the same Linux container. It is based on the official Nginx Debian image, adds OpenJDK 21 and Supervisor, and copies the Maven-built application JAR. Supervisor owns both long-running processes and a one-shot bootstrap task.

## Services

- Nginx: container port `80`, serves `/srv/www/vue3-demo`.
- Spring Boot: container port `8210`, stores SQLite data under `/app/db` and uploads under `/app/uploads`.
- Nginx `/api/`: reverse proxy to the Spring Boot API.
- Nginx `/platform/`: reverse proxy to the platform management page.
- Nginx allows the configured `500MB` upload size and a `600s` proxy timeout for `/api/` uploads.

The bootstrap task initializes `/srv/www/vue3-demo/config.js`. It does not write deployment configurations unless `QUICK_DEPLOY_SEED_DEMO_CONFIG=true` is explicitly set. When enabled, it creates the demo `FRONTEND` configuration only when neither the same code nor the same name exists; existing configurations are never updated or overwritten. Deployments must include `config.js` in the ZIP; the Java platform preserves the server copy during staging and directory switching.

## Run

```bash
mvn package
docker compose -f compose.linux-test.yml up --build -d
```

`compose.linux-test.yml` explicitly enables one-time demo seeding for the isolated test environment. Production deployments should leave `QUICK_DEPLOY_SEED_DEMO_CONFIG` unset or set it to `false`.

Production must set `QUICK_DEPLOY_DB_PATH` to a stable absolute path on a persistent volume. `QUICK_DEPLOY_DB_REQUIRE_EXISTING` defaults to `true`, so a wrong path or missing volume fails startup instead of creating a new empty SQLite database. Only a confirmed first-time installation may temporarily set it to `false`. Database files are excluded from the application JAR; upgrades only execute schema migrations against the external database.

Endpoints:

- Vue application: `http://localhost:8088`
- Platform through Nginx: `http://localhost:8088/platform/`
- Platform direct API: `http://localhost:18210/api/configs`

The demo mapping exposes Nginx on host port `8088` and Spring Boot directly on host port `18210`. The file manager uses the same API ports and does not need another listening port. For production, expose only the reverse-proxy port and keep `8210` internal when possible. Set `QUICK_DEPLOY_FILE_MANAGER_TOKEN` to protect file-manager requests with `X-File-Manager-Token`.

The VS Code project entry `Vue 3 Linux Container Demo` uses the platform profile `linux-docker` with base URL `http://localhost:18210`.
