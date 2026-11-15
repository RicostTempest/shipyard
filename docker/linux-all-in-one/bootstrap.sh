#!/bin/sh
set -eu

DEPLOY_PATH=/srv/www/vue3-demo
CONFIG_NAME="Vue 3 Linux Container Demo"
CONFIG_CODE="vue3-linux-demo"
PLATFORM_URL=http://127.0.0.1:8210
SEED_DEMO_CONFIG="${QUICK_DEPLOY_SEED_DEMO_CONFIG:-false}"

mkdir -p "$DEPLOY_PATH"
if [ ! -f "$DEPLOY_PATH/config.js" ]; then
    cp /opt/quick-deploy/config.js "$DEPLOY_PATH/config.js"
fi

case "$SEED_DEMO_CONFIG" in
    true|TRUE|1|yes|YES)
        ;;
    *)
        echo "Demo deployment configuration seeding is disabled; existing platform configurations are untouched"
        exit 0
        ;;
esac

attempt=0
until curl --fail --silent "$PLATFORM_URL/api/configs" >/tmp/quick-deploy-configs.json; do
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 60 ]; then
        echo "Java deployment platform did not become ready" >&2
        exit 1
    fi
    sleep 1
done

CONFIG_PAYLOAD='{
  "code": "vue3-linux-demo",
  "name": "Vue 3 Linux Container Demo",
  "filePattern": "^vue3-quick-deploy-demo\\.zip$",
  "command": "",
  "deployPath": "/srv/www/vue3-demo",
  "commandExecutor": "AUTO",
  "workingDirectory": "",
  "deployType": "FRONTEND",
  "frontendPreservePaths": ["config.js"]
}'

if grep -Fq "\"code\":\"$CONFIG_CODE\"" /tmp/quick-deploy-configs.json; then
    echo "Demo deployment configuration already exists and was left unchanged: $CONFIG_CODE"
elif grep -Fq "\"name\":\"$CONFIG_NAME\"" /tmp/quick-deploy-configs.json; then
    echo "A deployment configuration named '$CONFIG_NAME' already exists and was left unchanged"
else
    curl --fail --silent --show-error \
        --request POST \
        --header "Content-Type: application/json" \
        --data "$CONFIG_PAYLOAD" \
        "$PLATFORM_URL/api/configs" >/tmp/quick-deploy-created-config.json
    echo "Created Linux frontend deployment configuration: $CONFIG_CODE"
fi

rm -f /tmp/quick-deploy-configs.json /tmp/quick-deploy-created-config.json
echo "Shipyard container bootstrap completed"
