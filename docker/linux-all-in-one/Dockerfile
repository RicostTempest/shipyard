FROM nginx:latest

RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        curl \
        openjdk-21-jre-headless \
        supervisor \
    && rm -rf /var/lib/apt/lists/* \
    && rm -f /etc/nginx/conf.d/default.conf /etc/nginx/sites-enabled/default

WORKDIR /app

COPY target/shipyard-server.jar /app/quick-deploy.jar
COPY docker/linux-all-in-one/nginx.conf /etc/nginx/conf.d/quick-deploy.conf
COPY docker/linux-all-in-one/supervisord.conf /etc/supervisor/conf.d/quick-deploy.conf
COPY docker/linux-all-in-one/bootstrap.sh /usr/local/bin/quick-deploy-bootstrap
COPY docker/linux-all-in-one/config.js /opt/quick-deploy/config.js

RUN chmod +x /usr/local/bin/quick-deploy-bootstrap \
    && mkdir -p /app/db /app/uploads /srv/www/vue3-demo /run/nginx /var/log/supervisor

EXPOSE 80 8210

HEALTHCHECK --interval=10s --timeout=5s --start-period=45s --retries=6 \
  CMD curl --fail --silent http://127.0.0.1/healthz >/dev/null \
      && curl --fail --silent http://127.0.0.1:8210/api/configs >/dev/null \
      || exit 1

ENTRYPOINT ["/usr/bin/supervisord", "-n", "-c", "/etc/supervisor/supervisord.conf"]
